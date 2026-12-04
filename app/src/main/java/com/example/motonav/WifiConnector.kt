package com.example.motonav

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.SupplicantState
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.RequiresApi

/**
 * 预设 Wi-Fi 状态检测与连接助手：
 * - 读取当前 Wi-Fi 开关与实际关联的 SSID（兼容 Android 8~16）；
 * - 保存预设 Wi-Fi 名称、密码及「启动应用自动连接 / 手动连接」模式；
 * - Android 9 及以下直接写入配置并切换；Android 10+ 通过系统 NetworkSuggestion / 保存网络面板连接（保留完整上网能力）。
 */
object WifiConnector {

    private const val PREF = "wifi_preset"
    private const val K_SSID = "ssid"
    private const val K_PASS = "pass"
    private const val K_AUTO = "auto_connect"
    private const val K_SAVED_SIG = "saved_sig"

    var presetSsid: String = ""
        private set
    var presetPassword: String = ""
        private set
    var autoConnectOnLaunch: Boolean = false
        private set

    @Volatile var connecting: Boolean = false
        private set
    @Volatile var statusNote: String = ""
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var cachedAtMs: Long = 0L
    private var cachedStatus: WifiStatus? = null
    private var pollToken: Int = 0
    @Volatile private var monitorRegistered = false
    @Volatile private var cbWifiNetPresent = false
    @Volatile private var cbSsid: String = ""

    data class WifiStatus(
        val wifiEnabled: Boolean,
        val connected: Boolean,
        val currentSsid: String,
        val unknownSsid: Boolean,
        val presetSsid: String,
        val matchesPreset: Boolean
    )

    fun load(ctx: Context) {
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        presetSsid = sp.getString(K_SSID, "")?.trim().orEmpty()
        presetPassword = sp.getString(K_PASS, "").orEmpty()
        autoConnectOnLaunch = sp.getBoolean(K_AUTO, false)
        ensureMonitor(ctx.applicationContext)
    }

    private fun ensureMonitor(appCtx: Context) {
        if (monitorRegistered || Build.VERSION.SDK_INT < 31) return
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onAvailable(network: Network) {
                    cbWifiNetPresent = true
                    invalidateCache()
                }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    cbWifiNetPresent = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    val ti = caps.transportInfo as? WifiInfo
                    val raw = (ti?.ssid ?: "").trim().removeSurrounding("\"")
                    if (raw.isNotBlank() && !raw.equals("<unknown ssid>", ignoreCase = true) && raw != "0x") {
                        cbSsid = raw
                    }
                    invalidateCache()
                }
                override fun onLost(network: Network) {
                    cbWifiNetPresent = false
                    cbSsid = ""
                    invalidateCache()
                }
            }
            cm.registerNetworkCallback(req, cb)
            monitorRegistered = true
        } catch (_: Throwable) {}
    }

    fun saveConfig(ctx: Context, ssid: String, password: String, autoConnect: Boolean) {
        val cleanSsid = ssid.trim()
        presetSsid = cleanSsid
        presetPassword = password
        autoConnectOnLaunch = autoConnect
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_SSID, cleanSsid)
            .putString(K_PASS, password)
            .putBoolean(K_AUTO, autoConnect)
            .remove(K_SAVED_SIG)
            .apply()
        statusNote = ""
        invalidateCache()
    }

    fun setAutoConnect(ctx: Context, autoConnect: Boolean) {
        autoConnectOnLaunch = autoConnect
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(K_AUTO, autoConnect)
            .apply()
    }

    fun invalidateCache() {
        cachedAtMs = 0L
        cachedStatus = null
    }

    fun status(ctx: Context, force: Boolean = false): WifiStatus {
        val now = SystemClock.elapsedRealtime()
        val prev = cachedStatus
        if (!force && prev != null && now - cachedAtMs < 900L && prev.presetSsid == presetSsid) {
            return prev
        }
        val appCtx = ctx.applicationContext
        val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val wifiEnabled = try { wm?.isWifiEnabled == true } catch (_: Throwable) { false }

        var hasWifiNet = cbWifiNetPresent
        var netWifiInfo: WifiInfo? = null
        if (cm != null) {
            try {
                @Suppress("DEPRECATION")
                for (net in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        hasWifiNet = true
                        if (Build.VERSION.SDK_INT >= 31) {
                            val ti = caps.transportInfo as? WifiInfo
                            if (ti != null) {
                                netWifiInfo = ti
                                break
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}
        }

        @Suppress("DEPRECATION")
        val legacyInfo: WifiInfo? = try { wm?.connectionInfo } catch (_: Throwable) { null }
        val info = netWifiInfo ?: legacyInfo

        val associated = wifiEnabled && (hasWifiNet ||
            (info != null && info.supplicantState == SupplicantState.COMPLETED && info.networkId != -1))

        var currentSsid = ""
        var unknownSsid = false
        if (associated) {
            val fromCb = cbSsid
            val raw = ((info?.ssid) ?: "").trim().removeSurrounding("\"")
            val validRaw = raw.isNotBlank() && !raw.equals("<unknown ssid>", ignoreCase = true) && raw != "0x"
            when {
                fromCb.isNotBlank() -> currentSsid = fromCb
                validRaw -> currentSsid = raw
                else -> unknownSsid = true
            }
        }

        val matches = associated && !unknownSsid && presetSsid.isNotEmpty() && currentSsid == presetSsid
        if (matches && connecting) {
            connecting = false
            statusNote = "已连接到预设 Wi-Fi：$presetSsid"
        }

        val fresh = WifiStatus(
            wifiEnabled = wifiEnabled,
            connected = associated,
            currentSsid = currentSsid,
            unknownSsid = unknownSsid,
            presetSsid = presetSsid,
            matchesPreset = matches
        )
        cachedStatus = fresh
        cachedAtMs = now
        return fresh
    }

    /**
     * 尝试连接预设 Wi-Fi。
     * @param manual true 表示用户主动点击按钮（必要时允许弹出系统 Wi-Fi / 保存网络浮层）；false 表示启动自动连接（静默尝试，不主动弹窗打断用户）。
     */
    fun connectPreset(activity: Activity, manual: Boolean, onUpdate: () -> Unit = {}) {
        load(activity)
        val ssid = presetSsid
        if (ssid.isBlank()) {
            statusNote = "未设置预设 Wi-Fi"
            connecting = false
            onUpdate()
            return
        }

        val st = status(activity, force = true)
        if (st.matchesPreset) {
            connecting = false
            statusNote = "已连接到「$ssid」"
            onUpdate()
            return
        }

        val appCtx = activity.applicationContext
        val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) {
            statusNote = "当前设备不支持 Wi-Fi 管理"
            onUpdate()
            return
        }

        if (!st.wifiEnabled) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                val turnedOn = try { wm.setWifiEnabled(true) } catch (_: Throwable) { false }
                if (!turnedOn) {
                    statusNote = "无法开启 Wi-Fi，请在系统设置中打开"
                    if (manual) openWifiPanel(activity)
                    onUpdate()
                    return
                }
                connecting = true
                statusNote = "正在开启 Wi-Fi 并连接「$ssid」…"
                onUpdate()
                handler.postDelayed({ connectLegacy(activity, wm, ssid, presetPassword, onUpdate) }, 900L)
                return
            } else {
                connecting = false
                statusNote = if (manual) "请先在弹窗中打开 Wi-Fi，再点击连接" else "Wi-Fi 未开启，启动自动连接已跳过"
                if (manual) openWifiPanel(activity)
                onUpdate()
                return
            }
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            connectLegacy(activity, wm, ssid, presetPassword, onUpdate)
        } else {
            connectModern(activity, wm, st, ssid, presetPassword, manual, onUpdate)
        }
    }

    @Suppress("DEPRECATION")
    private fun connectLegacy(
        ctx: Context,
        wm: WifiManager,
        ssid: String,
        password: String,
        onUpdate: () -> Unit
    ) {
        connecting = true
        statusNote = "正在连接「$ssid」…"
        onUpdate()
        try {
            val quotedSsid = "\"${escapeSsid(ssid)}\""
            val existing = try { wm.configuredNetworks.orEmpty().firstOrNull { it.SSID == quotedSsid } } catch (_: Throwable) { null }
            if (existing != null && existing.networkId != -1) {
                try { wm.removeNetwork(existing.networkId) } catch (_: Throwable) {}
            }
            val conf = WifiConfiguration().apply {
                SSID = quotedSsid
                status = WifiConfiguration.Status.ENABLED
                if (password.isEmpty()) {
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                } else {
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                    preSharedKey = "\"$password\""
                }
            }
            val netId = wm.addNetwork(conf)
            if (netId == -1) {
                connecting = false
                statusNote = "添加 Wi-Fi 配置失败，请检查密码格式或系统权限"
                onUpdate()
                return
            }
            wm.disconnect()
            val ok = wm.enableNetwork(netId, true)
            wm.reconnect()
            if (!ok) {
                connecting = false
                statusNote = "系统拒绝切换到「$ssid」"
                onUpdate()
                return
            }
            startWatchConnect(ctx, ssid, timeoutMs = 8000L, onTimeout = {
                statusNote = "连接「$ssid」超时，请确认热点已开启且密码正确"
                onUpdate()
            }, onUpdate = onUpdate)
        } catch (e: Throwable) {
            connecting = false
            statusNote = "连接出错：${e.message}"
            onUpdate()
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun connectModern(
        activity: Activity,
        wm: WifiManager,
        st: WifiStatus,
        ssid: String,
        password: String,
        manual: Boolean,
        onUpdate: () -> Unit
    ) {
        connecting = true
        statusNote = if (st.connected) "正尝试从「${st.currentSsid.ifEmpty { "当前网络" }}」切换到「$ssid」…" else "正在尝试连接「$ssid」…"
        onUpdate()

        val suggestion = buildSuggestion(ssid, password)
        if (suggestion == null) {
            connecting = false
            statusNote = "密码长度需为 8~63 位（无密码请留空）"
            onUpdate()
            return
        }

        val sp = activity.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val sig = "$ssid\n$password"
        val alreadySaved = sp.getString(K_SAVED_SIG, "") == sig

        // 若手动点击且当前正连着别的 Wi-Fi，先用系统「保存网络」面板一次性写入系统列表（避免与 Suggestion 授权弹窗重叠）
        if (manual && Build.VERSION.SDK_INT >= 30 && st.connected && !alreadySaved) {
            sp.edit().putString(K_SAVED_SIG, sig).apply()
            if (openAddWifiSheet(activity, suggestion)) {
                connecting = false
                statusNote = "请在系统弹窗点「保存」后切换「$ssid」"
                onUpdate()
                return
            }
        }

        // 通过系统 NetworkSuggestion 发起连接（支持自动接入且保有互联网访问权限）
        val sugCode = try {
            wm.removeNetworkSuggestions(emptyList())
            wm.addNetworkSuggestions(listOf(suggestion))
        } catch (_: Throwable) {
            -1
        }

        val waitMs = if (manual) 3200L else 4000L
        startWatchConnect(activity, ssid, timeoutMs = waitMs, onTimeout = {
            val latest = status(activity, force = true)
            if (latest.matchesPreset) {
                statusNote = "已连接到「$ssid」"
                onUpdate()
                return@startWatchConnect
            }
            if (!manual) {
                statusNote = if (latest.connected) {
                    "当前连着别的 Wi-Fi，可点下方按钮切换到「$ssid」"
                } else {
                    "已请求系统连接「$ssid」（sug=$sugCode），未成功请点下方手动连接"
                }
                onUpdate()
                return@startWatchConnect
            }
            if (Build.VERSION.SDK_INT >= 30 && !alreadySaved) {
                sp.edit().putString(K_SAVED_SIG, sig).apply()
                val launchedSave = openAddWifiSheet(activity, suggestion)
                statusNote = if (launchedSave) {
                    "请在系统弹窗确认保存「$ssid」并接入"
                } else {
                    openWifiPanel(activity)
                    "已在系统 Wi-Fi 面板打开列表，请选择「$ssid」"
                }
            } else {
                openWifiPanel(activity)
                statusNote = if (latest.connected) {
                    "请在系统 Wi-Fi 面板中点选切换到「$ssid」"
                } else {
                    "请在系统 Wi-Fi 面板中点选「$ssid」"
                }
            }
            onUpdate()
        }, onUpdate = onUpdate)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun buildSuggestion(ssid: String, password: String): WifiNetworkSuggestion? {
        return try {
            val b = WifiNetworkSuggestion.Builder().setSsid(ssid)
            if (password.isNotEmpty()) {
                if (password.length !in 8..63) return null
                b.setWpa2Passphrase(password)
            }
            if (Build.VERSION.SDK_INT >= 30) {
                b.setIsUserInteractionRequired(false)
            }
            b.build()
        } catch (_: Throwable) {
            null
        }
    }

    private fun startWatchConnect(
        ctx: Context,
        targetSsid: String,
        timeoutMs: Long,
        onTimeout: () -> Unit,
        onUpdate: () -> Unit
    ) {
        val token = ++pollToken
        val start = SystemClock.elapsedRealtime()
        val tick = object : Runnable {
            override fun run() {
                if (token != pollToken) return
                val st = status(ctx, force = true)
                if (st.matchesPreset) {
                    connecting = false
                    statusNote = "已连接到「$targetSsid」"
                    onUpdate()
                    return
                }
                if (SystemClock.elapsedRealtime() - start >= timeoutMs) {
                    connecting = false
                    onTimeout()
                    return
                }
                handler.postDelayed(this, 450L)
            }
        }
        handler.postDelayed(tick, 450L)
    }

    private fun openAddWifiSheet(activity: Activity, suggestion: Any): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val sug = suggestion as? WifiNetworkSuggestion ?: return false
        return try {
            val bundle = android.os.Bundle().apply {
                putParcelableArrayList(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(sug))
            }
            val intent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS).putExtras(bundle)
            activity.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun openWifiPanel(activity: Activity) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activity.startActivity(Intent(Settings.Panel.ACTION_WIFI))
                return
            }
        } catch (_: Throwable) {}
        try {
            activity.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (_: Throwable) {}
    }

    private fun escapeSsid(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
}
