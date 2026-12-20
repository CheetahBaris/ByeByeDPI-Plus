package io.github.romanvht.byedpi.utility

import android.content.Context
import android.os.Build
import android.system.Os
import io.github.romanvht.byedpi.BuildConfig
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.core.ByeDpiProxyUIPreferences
import io.github.romanvht.byedpi.data.EngineStatsBridge
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.PrivateDnsState
import io.github.romanvht.byedpi.services.ServiceManager

object DiagnosticUtils {
    fun buildReport(context: Context): String {
        val preferences = context.getPreferences()
        val mode = preferences.mode()
        val privateDnsState = PrivateDnsUtils.getState(context)
        val cmdEnabled = preferences.getCmdEnable()
        val networkProfiles = NetworkProfileUtils.isEnabled(context)
        val networkLabel = NetworkProfileUtils.getNetworkLabel(context)
        val strategy = if (cmdEnabled) {
            NetworkProfileUtils.getActiveCmdArgs(context)
        } else {
            ByeDpiProxyUIPreferences(preferences).uiargs.drop(1).joinToString(" ")
        }
        val (ip, port) = context.getProxyIpAndPort()
        val activeLists = DomainListUtils.getLists(context)
            .filter { it.isActive }
            .map { it.name }
            .sortedBy { it.lowercase() }
            .joinToString(", ")
            .ifEmpty { context.getString(R.string.diagnostic_none) }

        return buildString {
            appendLine(value(context, R.string.diagnostic_device, deviceName()))
            appendLine(value(
                context,
                R.string.diagnostic_android_version,
                "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
            ))
            appendLine(value(context, R.string.diagnostic_kernel_version, Os.uname().release))
            appendLine(value(context, R.string.diagnostic_app_version, BuildConfig.VERSION_NAME))
            appendLine(value(context, R.string.byedpi_version, "0.17.6-max (97bdf6b) + hev-socks5-tunnel 2.20.0"))
            val tgState = io.github.romanvht.byedpi.tgws.TgWsProxyService.state.value
            val tgAvail = io.github.romanvht.byedpi.tgws.TgWsController.isAvailable()
            val tgErr = tgState.lastError ?: io.github.romanvht.byedpi.tgws.TgWsNativeProxy.lastLoadError
            appendLine(
                "TG Proxy: available=$tgAvail, running=${tgState.isRunning}, port=${tgState.port}" +
                    if (!tgErr.isNullOrBlank()) ", error=$tgErr" else ""
            )
            ServiceManager.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                appendLine(value(context, R.string.diagnostic_last_error, err))
            }

            appendLine()
            appendLine(context.getString(R.string.diagnostic_app_settings))
            appendLine(value(context, R.string.diagnostic_command_line, state(context, cmdEnabled)))
            appendLine(value(context, R.string.host_autolearn_title, state(context, preferences.getBoolean("host_autolearn_enabled", true))))
            appendLine(value(context, R.string.network_profiles_title, "${state(context, networkProfiles)} ($networkLabel)"))
            appendLine(value(context, R.string.diagnostic_strategy, strategy))
            appendLine(value(context, R.string.mode_setting, modeName(context, mode)))
            appendLine(value(context, R.string.private_dns, privateDnsDescription(context, privateDnsState)))
            if (mode == Mode.VPN) {
                if (privateDnsState !is PrivateDnsState.Configured) {
                    val dohEnabled = preferences.getBoolean("doh_enabled", false)
                    val dohProvider = preferences.getStringNotNull("doh_provider", "cloudflare")
                    val dohDesc = if (dohEnabled) {
                        val custom = preferences.getStringNotNull("doh_custom_url", "")
                        val suffix = if (dohProvider == "custom" && custom.isNotBlank()) " ($custom)" else " ($dohProvider)"
                        "${state(context, true)}$suffix"
                    } else {
                        state(context, false)
                    }
                    appendLine(value(context, R.string.doh_enabled_title, dohDesc))
                    if (!dohEnabled) {
                        val dns = preferences.getStringNotNull("dns_ip", "1.1.1.1").ifBlank { context.getString(R.string.dns_system) }
                        appendLine(value(
                            context,
                            R.string.dbs_ip_setting,
                            dns
                        ))
                    }
                }
                appendLine(value(
                    context,
                    R.string.ipv6_setting,
                    state(context, preferences.getBoolean("ipv6_enable", false))
                ))
                appendLine(value(
                    context,
                    R.string.applist_setting,
                    appFilter(context, preferences.getStringNotNull("applist_type", "disable"))
                ))
            }
            appendLine(value(context, R.string.bye_dpi_proxy_ip_setting, ip))
            appendLine(value(context, R.string.byedpi_proxy_port_setting, port))

            // A5.2: ADVICE-сводка движка (последний снимок статистики сервиса).
            appendLine()
            appendLine("ADVICE:")
            appendLine(adviceLine())

            appendLine()
            appendLine(context.getString(R.string.permission_category))
            appendLine(value(
                context,
                R.string.diagnostic_vpn_permission,
                context.getString(
                    if (PermissionUtils.hasVpnPermission(context)) R.string.diagnostic_vpn_allowed
                    else R.string.diagnostic_vpn_denied
                )
            ))
            appendLine(value(
                context,
                R.string.diagnostic_battery_exclusion,
                availability(context, PermissionUtils.isBatteryOptimizationDisabled(context))
            ))
            appendLine(value(
                context,
                R.string.storage_access,
                availability(context, PermissionUtils.hasStorageAccess(context))
            ))

            appendLine()
            appendLine(context.getString(R.string.diagnostic_test_settings))
            appendLine(value(
                context,
                R.string.test_delay,
                "${preferences.getIntStringNotNull("byedpi_proxytest_delay", 1)}${context.getString(R.string.diagnostic_seconds)}"
            ))
            appendLine(value(
                context,
                R.string.test_requests,
                preferences.getIntStringNotNull("byedpi_proxytest_requests", 1).toString()
            ))
            appendLine(value(
                context,
                R.string.test_requests_limit,
                preferences.getIntStringNotNull("byedpi_proxytest_limit", 20).toString()
            ))
            appendLine(value(
                context,
                R.string.test_timeout,
                "${preferences.getLongStringNotNull("byedpi_proxytest_timeout", 5)}${context.getString(R.string.diagnostic_seconds)}"
            ))
            appendLine(value(
                context,
                R.string.test_settings_sni,
                preferences.getStringNotNull("byedpi_proxytest_sni", "google.com")
            ))
            appendLine(value(
                context,
                R.string.test_settings_usercommands,
                yesNo(context, preferences.getBoolean("byedpi_proxytest_usercommands", false))
            ))
            append(value(context, R.string.domain_lists, activeLists))
        }
    }

    /**
     * ADVICE-сводка одной строкой (A5.2): только ненулевые счётчики движка.
     * Источник — последний снимок сервиса (EngineStatsBridge.lastStats).
     */
    private fun adviceLine(): String {
        val advice = EngineStatsBridge.lastStats?.advice ?: return "—"
        val parts = ArrayList<String>()
        if (advice.torst > 0) parts.add("torst=${advice.torst}")
        if (advice.tlsErr > 0) parts.add("tls_err=${advice.tlsErr}")
        if (advice.redirect > 0) parts.add("redirect=${advice.redirect}")
        if (advice.connect > 0) parts.add("connect=${advice.connect}")
        if (advice.ret > 0) parts.add("ret=${advice.ret}")
        return if (parts.isEmpty()) "all counters zero" else parts.joinToString(" ")
    }

    private fun deviceName(): String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase() }
        .joinToString(" ")

    private fun privateDnsDescription(context: Context, state: PrivateDnsState): String = when (state) {
        is PrivateDnsState.Configured -> state.hostname
        PrivateDnsState.Inactive -> context.getString(R.string.private_dns_inactive)
        PrivateDnsState.Unknown -> context.getString(R.string.private_dns_unknown)
        PrivateDnsState.Unsupported -> context.getString(R.string.private_dns_unsupported)
    }

    private fun value(context: Context, label: Int, value: String): String =
        "${context.getString(label)}: $value"

    private fun state(context: Context, enabled: Boolean): String = context.getString(
        if (enabled) R.string.diagnostic_enabled else R.string.diagnostic_disabled
    )

    private fun yesNo(context: Context, value: Boolean): String = context.getString(
        if (value) R.string.diagnostic_yes else R.string.diagnostic_no
    )

    private fun availability(context: Context, available: Boolean): String = context.getString(
        if (available) R.string.diagnostic_available else R.string.diagnostic_unavailable
    )

    private fun modeName(context: Context, mode: Mode): String = when (mode) {
        Mode.VPN -> "VPN"
        Mode.Proxy -> context.getString(R.string.diagnostic_proxy)
    }

    private fun appFilter(context: Context, value: String): String {
        val values = context.resources.getStringArray(R.array.applist_types_entries)
        val names = context.resources.getStringArray(R.array.applist_types)
        return names.getOrElse(values.indexOf(value)) { value }
    }
}
