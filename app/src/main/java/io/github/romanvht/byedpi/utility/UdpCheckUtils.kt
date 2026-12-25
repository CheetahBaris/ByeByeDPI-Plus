package io.github.romanvht.byedpi.utility

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext

class UdpCheckUtils(
    private val proxyIp: String,
    private val proxyPort: Int,
) {
    companion object {
        private const val TAG = "UdpCheckUtils"

        private const val STUN_HEADER_SIZE = 20
        private const val STUN_BINDING_REQUEST = 0x0001
        private const val STUN_BINDING_SUCCESS = 0x0101
        private val STUN_MAGIC_COOKIE = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)

        const val QUIC_INITIAL_PACKET_SIZE = 1200
        private const val QUIC_VERSION_1 = 0x00000001
        private const val QUIC_VERSION_2 = 0x6B3343CF
        private val QUIC_V1_INITIAL_SALT = byteArrayOf(
            0x38, 0x76, 0x2C, 0xF7.toByte(), 0xF5.toByte(), 0x59, 0x34, 0xB3.toByte(),
            0x4D, 0x17, 0x9A.toByte(), 0xE6.toByte(), 0xA4.toByte(), 0xC8.toByte(), 0x0C, 0xAD.toByte(),
            0xCC.toByte(), 0xBB.toByte(), 0x7F, 0x0A,
        )

        private const val SOCKS5_VERSION = 0x05
        private const val SOCKS5_AUTH_NONE = 0x00
        private const val SOCKS5_CMD_UDP_ASSOCIATE = 0x03
        private const val SOCKS5_ATYP_IPV4 = 0x01
        private const val SOCKS5_ATYP_DOMAIN = 0x03
        private const val SOCKS5_ATYP_IPV6 = 0x04

        private val secureRandom = SecureRandom()

        fun buildStunBindingRequest(txId: ByteArray): ByteArray {
            require(txId.size == 12) { "STUN transaction ID must be 12 bytes, got ${txId.size}" }
            val packet = ByteArray(STUN_HEADER_SIZE)
            packet[0] = ((STUN_BINDING_REQUEST ushr 8) and 0xFF).toByte()
            packet[1] = (STUN_BINDING_REQUEST and 0xFF).toByte()
            packet[2] = 0
            packet[3] = 0
            System.arraycopy(STUN_MAGIC_COOKIE, 0, packet, 4, 4)
            System.arraycopy(txId, 0, packet, 8, 12)
            return packet
        }

        fun isValidStunResponse(data: ByteArray, length: Int, expectedTxId: ByteArray): Boolean {
            if (expectedTxId.size != 12) return false
            if (length < STUN_HEADER_SIZE || length > data.size) return false
            // Top two bits of a STUN message must be zero (RFC 5389 Section 6)
            if ((data[0].toInt() and 0xC0) != 0) return false
            val msgType = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
            if (msgType != STUN_BINDING_SUCCESS) return false
            val msgLen = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
            if ((msgLen and 0x03) != 0 || STUN_HEADER_SIZE + msgLen > length) return false
            for (i in 0 until 4) {
                if (data[4 + i] != STUN_MAGIC_COOKIE[i]) return false
            }
            for (i in 0 until 12) {
                if (data[8 + i] != expectedTxId[i]) return false
            }
            return true
        }

        @JvmOverloads
        fun buildQuicInitialProbe(dcid: ByteArray, sni: String = "www.google.com"): ByteArray {
            require(dcid.size in 1..20) { "QUIC DCID length must be in 1..20, got ${dcid.size}" }
            return try {
                buildEncryptedQuicV1Initial(dcid, sni)
            } catch (_: Exception) {
                buildFallbackQuicV1Initial(dcid)
            }
        }

        fun isQuicServerResponse(data: ByteArray, length: Int): Boolean {
            if (length < 7 || length > data.size) return false
            val first = data[0].toInt() and 0xFF
            // Must be a QUIC Long Header packet (Header Form bit == 1)
            if ((first and 0x80) == 0) return false

            val version = readInt32Be(data, 1)
            val dcidLen = data[5].toInt() and 0xFF
            if (dcidLen > 20 || 6 + dcidLen >= length) return false
            val scidLen = data[6 + dcidLen].toInt() and 0xFF
            if (scidLen > 20) return false
            val headerEnd = 7 + dcidLen + scidLen
            if (headerEnd > length) return false

            // Version Negotiation (RFC 9000 Section 17.2.1): version == 0, followed by >=1 4-byte versions
            if (version == 0) {
                val versionsBytes = length - headerEnd
                return versionsBytes >= 4 && (versionsBytes % 4 == 0)
            }

            // All other QUIC Long Header packets have Fixed Bit == 1
            if ((first and 0x40) == 0) return false
            val packetType = (first ushr 4) and 0x03

            return when {
                version == QUIC_VERSION_1 -> packetType == 0 || packetType == 2 || packetType == 3
                version == QUIC_VERSION_2 -> packetType == 0 || packetType == 1 || packetType == 3
                (version and 0xFFFFFF00.toInt()) == 0xFF000000.toInt() ->
                    packetType == 0 || packetType == 2 || packetType == 3
                else -> false
            }
        }

        fun wrapSocks5Udp(dstIp: ByteArray, dstPort: Int, payload: ByteArray): ByteArray {
            require(dstIp.size == 4 || dstIp.size == 16) {
                "Destination IP must be 4 (IPv4) or 16 (IPv6) bytes, got ${dstIp.size}"
            }
            require(dstPort in 0..65535) { "Invalid UDP port: $dstPort" }

            val atyp = if (dstIp.size == 4) SOCKS5_ATYP_IPV4 else SOCKS5_ATYP_IPV6
            val headerSize = 4 + dstIp.size + 2
            val out = ByteArray(headerSize + payload.size)
            out[0] = 0
            out[1] = 0
            out[2] = 0
            out[3] = atyp.toByte()
            System.arraycopy(dstIp, 0, out, 4, dstIp.size)
            out[4 + dstIp.size] = ((dstPort ushr 8) and 0xFF).toByte()
            out[5 + dstIp.size] = (dstPort and 0xFF).toByte()
            System.arraycopy(payload, 0, out, headerSize, payload.size)
            return out
        }

        fun unwrapSocks5Udp(packet: ByteArray, length: Int): ByteArray? {
            if (length < 4 || length > packet.size) return null
            if (packet[0] != 0.toByte() || packet[1] != 0.toByte()) return null
            // Fragmented SOCKS5 UDP datagrams (FRAG != 0) are unsupported
            if (packet[2] != 0.toByte()) return null

            val headerLen = when (packet[3].toInt() and 0xFF) {
                SOCKS5_ATYP_IPV4 -> 4 + 4 + 2
                SOCKS5_ATYP_IPV6 -> 4 + 16 + 2
                SOCKS5_ATYP_DOMAIN -> {
                    if (length < 5) return null
                    val domainLen = packet[4].toInt() and 0xFF
                    4 + 1 + domainLen + 2
                }
                else -> return null
            }
            if (length < headerLen) return null
            return packet.copyOfRange(headerLen, length)
        }

        private fun buildFallbackQuicV1Initial(dcid: ByteArray): ByteArray {
            val out = ByteArray(QUIC_INITIAL_PACKET_SIZE)
            var pos = 0
            out[pos++] = 0xC3.toByte()
            out[pos++] = 0x00
            out[pos++] = 0x00
            out[pos++] = 0x00
            out[pos++] = 0x01
            out[pos++] = dcid.size.toByte()
            System.arraycopy(dcid, 0, out, pos, dcid.size)
            pos += dcid.size
            out[pos++] = 0x00 // SCID len
            out[pos++] = 0x00 // Token len
            val remaining = QUIC_INITIAL_PACKET_SIZE - (pos + 2)
            out[pos++] = (((remaining ushr 8) and 0x3F) or 0x40).toByte()
            out[pos] = (remaining and 0xFF).toByte()
            return out
        }

        private fun buildEncryptedQuicV1Initial(dcid: ByteArray, sni: String): ByteArray {
            val initialSecret = hkdfExtract(QUIC_V1_INITIAL_SALT, dcid)
            val clientSecret = hkdfExpandLabel(initialSecret, "client in", 32)
            val key = hkdfExpandLabel(clientSecret, "quic key", 16)
            val iv = hkdfExpandLabel(clientSecret, "quic iv", 12)
            val hp = hkdfExpandLabel(clientSecret, "quic hp", 16)

            val headerPrefixLen = 1 + 4 + 1 + dcid.size + 1 + 1 + 2 // up to PN
            val pnLen = 4
            val aadLen = headerPrefixLen + pnLen
            val tagLen = 16
            val plaintextLen = QUIC_INITIAL_PACKET_SIZE - aadLen - tagLen
            require(plaintextLen >= 256)

            val aad = ByteArray(aadLen)
            var pos = 0
            aad[pos++] = 0xC3.toByte() // Long header, Fixed=1, Type=Initial(00), PN len=4
            aad[pos++] = 0x00
            aad[pos++] = 0x00
            aad[pos++] = 0x00
            aad[pos++] = 0x01 // QUIC v1
            aad[pos++] = dcid.size.toByte()
            System.arraycopy(dcid, 0, aad, pos, dcid.size)
            pos += dcid.size
            aad[pos++] = 0x00 // SCID len = 0
            aad[pos++] = 0x00 // Token len = 0
            val payloadLength = pnLen + plaintextLen + tagLen
            aad[pos++] = (((payloadLength ushr 8) and 0x3F) or 0x40).toByte()
            aad[pos++] = (payloadLength and 0xFF).toByte()
            // 4-byte packet number = 0 (bytes pos..pos+3 remain 0)

            val clientHello = buildMinimalTls13ClientHello(dcid, sni)
            val plaintext = ByteArray(plaintextLen)
            var p = 0
            plaintext[p++] = 0x06 // CRYPTO frame
            plaintext[p++] = 0x00 // offset = 0
            plaintext[p++] = (((clientHello.size ushr 8) and 0x3F) or 0x40).toByte()
            plaintext[p++] = (clientHello.size and 0xFF).toByte()
            require(p + clientHello.size <= plaintextLen)
            System.arraycopy(clientHello, 0, plaintext, p, clientHello.size)
            // Remaining bytes in plaintext are 0x00 (PADDING frames)

            val gcm = Cipher.getInstance("AES/GCM/NoPadding")
            gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            gcm.updateAAD(aad)
            val ciphertextAndTag = gcm.doFinal(plaintext)

            val out = ByteArray(QUIC_INITIAL_PACKET_SIZE)
            System.arraycopy(aad, 0, out, 0, aad.size)
            System.arraycopy(ciphertextAndTag, 0, out, aad.size, ciphertextAndTag.size)

            // Apply RFC 9001 Section 5.4 header protection using sample = first 16 bytes of ciphertext
            val ecb = Cipher.getInstance("AES/ECB/NoPadding")
            ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hp, "AES"))
            val mask = ecb.doFinal(ciphertextAndTag, 0, 16)
            out[0] = (out[0].toInt() xor (mask[0].toInt() and 0x0F)).toByte()
            for (i in 0 until pnLen) {
                out[headerPrefixLen + i] = (out[headerPrefixLen + i].toInt() xor mask[1 + i].toInt()).toByte()
            }
            return out
        }

        private fun buildMinimalTls13ClientHello(seed: ByteArray, sni: String): ByteArray {
            val host = sni.trim().takeIf { it.isNotEmpty() && !it.any { ch -> ch == ':' } } ?: "www.google.com"
            val hostBytes = host.toByteArray(Charsets.US_ASCII)

            val exts = ByteArrayOutputStream()
            // 1. server_name (0x0000)
            val sniBody = ByteArrayOutputStream().apply {
                val listLen = 3 + hostBytes.size
                write16(listLen)
                write(0x00) // host_name
                write16(hostBytes.size)
                write(hostBytes)
            }.toByteArray()
            writeTlsExt(exts, 0x0000, sniBody)

            // 2. supported_groups (0x000a): x25519 (0x001d)
            writeTlsExt(exts, 0x000A, byteArrayOf(0x00, 0x02, 0x00, 0x1D))

            // 3. signature_algorithms (0x000d)
            writeTlsExt(
                exts,
                0x000D,
                byteArrayOf(
                    0x00, 0x08,
                    0x04, 0x03, // ecdsa_secp256r1_sha256
                    0x08, 0x04, // rsa_pss_rsae_sha256
                    0x04, 0x01, // rsa_pkcs1_sha256
                    0x05, 0x03, // ecdsa_secp384r1_sha384
                ),
            )

            // 4. ALPN (0x0010): "h3"
            writeTlsExt(exts, 0x0010, byteArrayOf(0x00, 0x03, 0x02, 'h'.code.toByte(), '3'.code.toByte()))

            // 5. supported_versions (0x002b): TLS 1.3 (0x0304)
            writeTlsExt(exts, 0x002B, byteArrayOf(0x02, 0x03, 0x04))

            // 6. key_share (0x0033): X25519 basepoint (valid Curve25519 public key)
            val keyShare = ByteArrayOutputStream().apply {
                write16(2 + 2 + 32)
                write16(0x001D)
                write16(32)
                val pub = ByteArray(32)
                pub[0] = 0x09
                write(pub)
            }.toByteArray()
            writeTlsExt(exts, 0x0033, keyShare)

            // 7. quic_transport_parameters (0x0039)
            val tp = byteArrayOf(
                0x04, 0x02, 0x7F, 0xFF.toByte(), // initial_max_data = 16383
                0x05, 0x02, 0x7F, 0xFF.toByte(), // initial_max_stream_data_bidi_local
                0x06, 0x02, 0x7F, 0xFF.toByte(), // initial_max_stream_data_bidi_remote
                0x07, 0x02, 0x7F, 0xFF.toByte(), // initial_max_stream_data_uni
                0x08, 0x01, 0x04,                // initial_max_streams_bidi = 4
                0x09, 0x01, 0x04,                // initial_max_streams_uni = 4
                0x0F, 0x00,                      // initial_source_connection_id (empty SCID)
            )
            writeTlsExt(exts, 0x0039, tp)

            val extBytes = exts.toByteArray()
            val body = ByteArrayOutputStream().apply {
                write(0x03)
                write(0x03) // legacy_version = TLS 1.2
                // 32-byte deterministic client random derived from seed
                val random = ByteArray(32)
                for (i in 0 until 32) {
                    random[i] = (seed[i % seed.size].toInt() xor ((i * 31 + 17) and 0xFF)).toByte()
                }
                write(random)
                write(0x00) // legacy_session_id len = 0
                // cipher_suites
                write16(6)
                write(byteArrayOf(0x13, 0x01, 0x13, 0x02, 0x13, 0x03))
                // legacy_compression_methods
                write(0x01)
                write(0x00)
                // extensions
                write16(extBytes.size)
                write(extBytes)
            }.toByteArray()

            return ByteArrayOutputStream().apply {
                write(0x01) // ClientHello
                write((body.size ushr 16) and 0xFF)
                write((body.size ushr 8) and 0xFF)
                write(body.size and 0xFF)
                write(body)
            }.toByteArray()
        }

        private fun writeTlsExt(out: ByteArrayOutputStream, type: Int, body: ByteArray) {
            out.write16(type)
            out.write16(body.size)
            out.write(body)
        }

        private fun ByteArrayOutputStream.write16(value: Int) {
            write((value ushr 8) and 0xFF)
            write(value and 0xFF)
        }

        private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(salt, "HmacSHA256"))
            return mac.doFinal(ikm)
        }

        private fun hkdfExpandLabel(secret: ByteArray, label: String, length: Int): ByteArray {
            val fullLabel = "tls13 $label".toByteArray(Charsets.US_ASCII)
            val info = ByteArrayOutputStream().apply {
                write16(length)
                write(fullLabel.size)
                write(fullLabel)
                write(0) // empty context
                write(1) // HKDF counter = 1 (valid for length <= 32)
            }.toByteArray()
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret, "HmacSHA256"))
            return mac.doFinal(info).copyOf(length)
        }

        private fun readInt32Be(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
    }

    suspend fun probeStun(
        host: String = "stun.l.google.com",
        port: Int = 19302,
        timeoutMs: Int = 2500,
    ): Boolean {
        val txId = ByteArray(12).also { secureRandom.nextBytes(it) }
        val payload = buildStunBindingRequest(txId)
        return probeUdpViaSocks5(host, port, payload, timeoutMs) { data, length ->
            isValidStunResponse(data, length, txId)
        }
    }

    suspend fun probeQuic(
        host: String = "www.google.com",
        port: Int = 443,
        timeoutMs: Int = 2500,
    ): Boolean {
        val dcid = ByteArray(8).also { secureRandom.nextBytes(it) }
        val payload = buildQuicInitialProbe(dcid, host)
        return probeUdpViaSocks5(host, port, payload, timeoutMs) { data, length ->
            isQuicServerResponse(data, length)
        }
    }

    private suspend fun probeUdpViaSocks5(
        targetHost: String,
        targetPort: Int,
        payload: ByteArray,
        timeoutMs: Int,
        isValidResponse: (ByteArray, Int) -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val effectiveTimeout = timeoutMs.coerceAtLeast(300)

        val targetAddr = try {
            resolveTargetAddress(targetHost)
        } catch (e: Exception) {
            Log.w(TAG, "DNS resolve failed for $targetHost: ${e.message}")
            return@withContext false
        } ?: return@withContext false

        var controlSocket: Socket? = null
        var udpSocket: DatagramSocket? = null
        try {
            coroutineContext.ensureActive()

            val tcp = Socket()
            controlSocket = tcp
            tcp.soTimeout = effectiveTimeout
            tcp.connect(InetSocketAddress(proxyIp, proxyPort), effectiveTimeout)

            val input = tcp.getInputStream()
            val output = tcp.getOutputStream()

            // 1. SOCKS5 greeting (NO AUTH)
            output.write(byteArrayOf(SOCKS5_VERSION.toByte(), 0x01, SOCKS5_AUTH_NONE.toByte()))
            output.flush()
            val authReply = readExact(input, 2)
            if ((authReply[0].toInt() and 0xFF) != SOCKS5_VERSION ||
                (authReply[1].toInt() and 0xFF) != SOCKS5_AUTH_NONE
            ) {
                Log.w(TAG, "SOCKS5 auth negotiation failed")
                return@withContext false
            }

            // 2. SOCKS5 UDP ASSOCIATE request (0.0.0.0:0 or [::]:0)
            val isIpv6Proxy = proxyIp.contains(':')
            val assocRequest = if (isIpv6Proxy) {
                ByteArray(22).apply {
                    this[0] = SOCKS5_VERSION.toByte()
                    this[1] = SOCKS5_CMD_UDP_ASSOCIATE.toByte()
                    this[2] = 0x00
                    this[3] = SOCKS5_ATYP_IPV6.toByte()
                }
            } else {
                byteArrayOf(
                    SOCKS5_VERSION.toByte(),
                    SOCKS5_CMD_UDP_ASSOCIATE.toByte(),
                    0x00,
                    SOCKS5_ATYP_IPV4.toByte(),
                    0x00, 0x00, 0x00, 0x00,
                    0x00, 0x00,
                )
            }
            output.write(assocRequest)
            output.flush()

            // 3. Parse UDP ASSOCIATE reply -> relay IP:port
            val replyHeader = readExact(input, 4)
            if ((replyHeader[0].toInt() and 0xFF) != SOCKS5_VERSION ||
                (replyHeader[1].toInt() and 0xFF) != 0x00
            ) {
                Log.w(TAG, "SOCKS5 UDP ASSOCIATE rejected: rep=${replyHeader[1].toInt() and 0xFF}")
                return@withContext false
            }

            val relayAddr = when (replyHeader[3].toInt() and 0xFF) {
                SOCKS5_ATYP_IPV4 -> InetAddress.getByAddress(readExact(input, 4))
                SOCKS5_ATYP_IPV6 -> InetAddress.getByAddress(readExact(input, 16))
                SOCKS5_ATYP_DOMAIN -> {
                    val lenByte = readExact(input, 1)[0].toInt() and 0xFF
                    val domain = String(readExact(input, lenByte), Charsets.US_ASCII)
                    InetAddress.getByName(domain)
                }
                else -> return@withContext false
            }
            val portBytes = readExact(input, 2)
            val relayPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
            if (relayPort !in 1..65535) return@withContext false

            val effectiveRelayAddr = if (relayAddr.isAnyLocalAddress) {
                InetAddress.getByName(proxyIp.removeSurrounding("[", "]"))
            } else {
                relayAddr
            }

            // 4. Send SOCKS5-encapsulated UDP datagram while keeping TCP control socket open
            val udp = DatagramSocket()
            udpSocket = udp
            val wrapped = wrapSocks5Udp(targetAddr.address, targetPort, payload)
            udp.send(DatagramPacket(wrapped, wrapped.size, effectiveRelayAddr, relayPort))

            // 5. Wait for valid response until deadline.
            // Дедлайн ставим ПОСЛЕ DNS + TCP + SOCKS5-handshake (у каждой фазы свой таймаут):
            // иначе на медленном LTE resolve и handshake съедают весь бюджет, цикл приёма
            // не получает времени — и выходит ложный вердикт «QUIC заблокирован».
            val deadlineNs = System.nanoTime() + effectiveTimeout.toLong() * 1_000_000L
            val recvBuf = ByteArray(4096)
            var matched = false
            while (true) {
                coroutineContext.ensureActive()
                val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                if (remainingMs <= 0) break

                udp.soTimeout = remainingMs
                val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    udp.receive(recvPacket)
                } catch (_: SocketTimeoutException) {
                    break
                }

                val unwrapped = unwrapSocks5Udp(recvPacket.data, recvPacket.length) ?: continue
                if (isValidResponse(unwrapped, unwrapped.size)) {
                    matched = true
                    break
                }
            }
            matched
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "UDP SOCKS5 probe to $targetHost:$targetPort failed: ${e.message}")
            false
        } finally {
            try {
                udpSocket?.close()
            } catch (_: Exception) {
            }
            try {
                controlSocket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveTargetAddress(host: String): InetAddress? {
        val all = InetAddress.getAllByName(host)
        if (all.isEmpty()) return null
        val isIpv6Proxy = proxyIp.contains(':')
        return if (isIpv6Proxy) {
            all.firstOrNull { it is Inet6Address } ?: all.firstOrNull()
        } else {
            all.firstOrNull { it is Inet4Address } ?: all.firstOrNull()
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) throw EOFException("Unexpected EOF while reading SOCKS5 reply")
            offset += n
        }
        return buf
    }
}
