<div align="center">

<img src=".github/images/byebyedpi-plus-icon.png" alt="ByeByeDPI+" width="144" />

# ByeByeDPI+

**Independent open-source fork of ByeDPIAndroid for local, rootless DPI bypass on Android — with built-in Telegram WS proxy, resilient DoH, and Material 3 customization**

<br/>

**[ 🇷🇺 Русский ](https://github.com/FershAni/ByeByeDPI-Plus)** &nbsp;|&nbsp; **🇬🇧 English**

<br/>

[![Release](https://img.shields.io/badge/release-v0.1.0-0F7E68?style=flat-square)](https://github.com/FershAni/ByeByeDPI-Plus/releases)
[![License: GPL v3](https://img.shields.io/badge/license-GPL--3.0-0C4C6A?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-5.0%2B%20(API%2021)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/FershAni/ByeByeDPI-Plus/releases)
[![Telegram Channel](https://img.shields.io/badge/Channel-%40byebyedpi__plus__news-26A5E4?style=flat-square&logo=telegram&logoColor=white)](https://t.me/byebyedpi_plus_news)
[![Telegram Group](https://img.shields.io/badge/Group-%40byebyedpi__plus-229ED9?style=flat-square&logo=telegram&logoColor=white)](https://t.me/byebyedpi_plus)
[![CloudTips](https://img.shields.io/badge/Support-CloudTips-10B981?style=flat-square)](https://pay.cloudtips.ru/p/dbcd455b)

</div>

---

It runs a local `ciadpi` engine behind an on-device VPN service (`hev-socks5-tunnel`). Regular internet traffic stays direct without passing through third-party VPN servers or losing bandwidth.

> 📣 **Telegram News & Releases Channel:** [t.me/byebyedpi_plus_news](https://t.me/byebyedpi_plus_news)  
> 💬 **Telegram Community & Strategies Group:** [t.me/byebyedpi_plus](https://t.me/byebyedpi_plus)  
> ☕ **Support development (optional):** [CloudTips](https://pay.cloudtips.ru/p/dbcd455b)

---

## Key Features

- **Enhanced C Engine (`ciadpi 0.17.6-max`)**
  - Parallel strategy racing (Happy Eyeballs) with persistent per-domain learning (*Host Autolearn*).
  - Full-speed YouTube without `wscale=0` caps and handshake-scoped timers (`-T1.5:16384 -W0.8:2:16384`) to avoid mid-stream stalls on seek or pause.
  - Complete QUIC UDP:443 blocking (`-Kq --drop-quic` + `-Ku -V443 --rst`) for fast TCP fallback and 0-byte `FIN` failover for SNI-proxy compatibility.
  - Built-in `.bin` payload blobs and on-demand Flowseal domain list updates.
- **Built-in Telegram Proxy (MTProto WS)**
  - Local MTProto-to-WebSocket bridge on `127.0.0.1:1443` (with automatic free-port fallback) powered by the `libtgwsproxy` Rust engine (`tg-ws-proxy-android`).
  - Automatic Cloudflare WebSocket domain routing (port 80/443), 1-tap connect in Telegram (`tg://proxy`), dedicated settings, and live logs viewer.
  - Built-in watchdog for automatic recovery across Wi-Fi ↔ 4G/5G handoffs and stalled sockets, with adaptive background polling for low battery usage.
- **Resilient DoH & Smart AI Split-DNS**
  - Encrypted DNS-over-HTTPS through the local proxy with `AAAA` / `HTTPS` / `SVCB` filtering and automatic multi-provider failover (`Cloudflare`, `Google`, `Quad9`, `AdGuard`).
  - Selective Smart-DNS routing for AI domains only (ChatGPT web, Gemini Android app, Google AI Studio, Claude) without affecting YouTube speed, plus an optional custom DoH/DoT field.
- **Automatic Bypass for Local Banking & Marketplace Apps**
  - Excludes Russian banking, marketplace, and public-service apps from the local VPN automatically so they run directly without VPN warnings.
- **Smart Strategy Synthesizer & Per-Network Profiles**
  - 3-phase Smart Picker (~30 s) testing YouTube (including 16 KB throttle detection), Discord/general TCP, and QUIC/STUN UDP to synthesize an optimal strategy.
  - Separate Wi-Fi and Mobile network strategy profiles with automatic switching, plus a Live Stats screen.
- **Flexible Material 3 Appearance Customization**
  - Light, Dark, and System theme modes + **AMOLED Pure Black** (`#000000`) dark mode.
  - **Material You** (Android 12+) and **7 built-in color palettes** (`Indigo`, `Emerald`, `Azure`, `Amber`, `Ruby`, `Violet`, `Graphite`).
  - **3 power button shapes** (`Circle`, `Squircle`, `Capsule`), **3 card styles** (`Outlined`, `Tonal`, `Elevated`), status chips toggle, and halo pulse toggle.
  - Accessible directly from the main toolbar — customize appearance **without stopping VPN**.

---

## Installation & Verification

Download an APK from [Releases](https://github.com/FershAni/ByeByeDPI-Plus/releases), [t.me/byebyedpi_plus_news](https://t.me/byebyedpi_plus_news), or [t.me/byebyedpi_plus](https://t.me/byebyedpi_plus):

| File | Target Devices |
| --- | --- |
| `ByeByeDPI-Plus-0.1.0-arm64-v8a.apk` | Most modern Android phones (**recommended**) |
| `ByeByeDPI-Plus-0.1.0-armeabi-v7a.apk` | Older 32-bit ARM devices |
| `ByeByeDPI-Plus-0.1.0-universal.apk` | Universal package for all ABIs (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) |

- Minimum Android version: **5.0 (API 21)**.
- Application ID: `io.github.fershani.byebyedpi.plus` (installs side-by-side with upstream ByeDPI / ByeByeDPI).
- Official builds can be verified using `SHA256SUMS.txt` attached to each release and the release signing certificate fingerprint (see [SECURITY.md](SECURITY.md)):
  ```text
  SHA-256: b65847862be6077eb9c83544704448bf971fd67f75d340fb8ca7d53b33b43ed1
  ```

---

## Privacy & Transparency

- **Zero telemetry, analytics, tracking, or ads.** The app does not collect or transmit personal data.
- **Local-only processing.** Android `VpnService` is used solely to route packets locally through on-device `ciadpi` and `hev-socks5-tunnel`.
- **Full corresponding source included.** Includes the C engine (`app/src/main/cpp/byedpi`), TUN tunnel (`app/src/main/jni/hev-socks5-tunnel`), and Rust Telegram proxy library (`third-party/tg-ws-proxy-android`).
- See [SECURITY.md](SECURITY.md) for network disclosure details and vulnerability reporting.

---

## Building from Source

Requirements: **JDK 21**, **Android SDK (API 36)**, **NDK `27.2.12479018`**, **CMake `3.22.1`**.

```bash
./gradlew :app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease
```

To rebuild the native Rust library `libtgwsproxy.so` from source in [`third-party/tg-ws-proxy-android`](third-party/tg-ws-proxy-android), you additionally need `Rust` (1.70+), Android targets (`aarch64-linux-android`, `armv7-linux-androideabi`), and `cargo-ndk`.

---

## Licenses & Upstream Sources

This project is licensed under the **[GNU General Public License v3.0](LICENSE)** (GPL-3.0).  
In accordance with GNU GPL v3 Section 5(a), notice is hereby given that this repository is a modified fork of `ByeDPIAndroid` / `ByeByeDPI`, modified and extended by `FershAni` in 2026.

See **[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)** for the full attribution and license registry. Core upstream projects:

| Component | Authors / Repository | License |
| --- | --- | --- |
| **ByeDPIAndroid** | [`dovecoteescapee/ByeDPIAndroid`](https://github.com/dovecoteescapee/ByeDPIAndroid) | GPL-3.0 |
| **ByeByeDPI** | [`romanvht/ByeByeDPI`](https://github.com/romanvht/ByeByeDPI) | GPL-3.0 |
| **ByeByeDPI-x-tg** | [`EwenLoy/ByeByeDPI-x-tg`](https://github.com/EwenLoy/ByeByeDPI-x-tg) | GPL-3.0 |
| **tg-ws-proxy-android (`libtgwsproxy`)** | [`amurcanov/tg-ws-proxy-android`](https://github.com/amurcanov/tg-ws-proxy-android) | [GPL-3.0](third-party/tg-ws-proxy-android/LICENSE) |
| **tg-ws-proxy** | [`Flowseal/tg-ws-proxy`](https://github.com/Flowseal/tg-ws-proxy) | [MIT](third-party/licenses/Flowseal-tg-ws-proxy-MIT.txt) |
| **zapret-discord-youtube** & **zapret** *(lists & `.bin`)* | [`Flowseal/zapret-discord-youtube`](https://github.com/Flowseal/zapret-discord-youtube), [`bol-van/zapret`](https://github.com/bol-van/zapret) | [MIT](third-party/licenses/zapret-discord-youtube-MIT.txt) |
| **byedpi / ciadpi** | [`hufrea/byedpi`](https://github.com/hufrea/byedpi) | [MIT](app/src/main/cpp/byedpi/LICENSE) |
| **hev-socks5-tunnel** | [`heiher/hev-socks5-tunnel`](https://github.com/heiher/hev-socks5-tunnel) | [MIT](app/src/main/jni/hev-socks5-tunnel/LICENSE) |
| **lwIP** | [Swedish Institute of Computer Science](https://savannah.nongnu.org/projects/lwip/) | [BSD-3-Clause](app/src/main/jni/hev-socks5-tunnel/third-part/lwip/LICENSE) |

---

## Acknowledgments

Special thanks to the developers and community projects whose open-source work and ideas made **ByeByeDPI+** possible:

- **[`dovecoteescapee`](https://github.com/dovecoteescapee)** & **[`romanvht`](https://github.com/romanvht)** — authors of `ByeDPIAndroid` and `ByeByeDPI`, the Android foundation of this fork.
- **[`hufrea`](https://github.com/hufrea)** & **[`heiher`](https://github.com/heiher)** — authors of `byedpi` (`ciadpi`) and `hev-socks5-tunnel`.
- **[`EwenLoy`](https://github.com/EwenLoy)**, **[`Flowseal`](https://github.com/Flowseal)**, and **[`amurcanov`](https://github.com/amurcanov)** — for the local MTProto WS Telegram proxy ecosystem and up-to-date bypass lists.
- **[`R1Xern` (`joycecurcirt539-dot`)](https://github.com/joycecurcirt539-dot)** — author of **[Mirrly-TG-Proxy](https://github.com/joycecurcirt539-dot/Mirrly-TG-Proxy)**, for inspiration and ideas on native Telegram WS proxying and project presentation.
- **The [@byebyedpi_plus](https://t.me/byebyedpi_plus) community** — for testing, feedback, and bug reports.

---

## Disclaimer

- **ByeByeDPI+** is an independent community fork. It is not affiliated with, sponsored by, or endorsed by the authors of `ByeDPI` / `ByeDPIAndroid` / `ByeByeDPI`, Telegram, Google, Cloudflare, or any other third-party service mentioned. All trademarks belong to their respective owners.
- This software is provided **"AS IS"**, without warranty of any kind, express or implied, in accordance with Sections 15 and 16 of the GNU General Public License v3.0.
- This project is intended for network diagnostics, connection resilience research, and privacy. Users are solely responsible for ensuring compliance with local laws and third-party terms of service.
