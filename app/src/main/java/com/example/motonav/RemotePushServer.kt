package com.example.motonav

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Lightweight LAN HTTP receiver + mDNS broadcaster for pushing destinations
 * from an iPhone (via Apple Shortcuts over personal hotspot/Wi-Fi) to this standalone device.
 */
object RemotePushServer {
    private const val PREFS = "motonav"
    private const val K_ENABLED = "remote_push_enabled"
    private const val K_PORT = "remote_push_port"
    private const val K_TOKEN = "remote_push_token"
    private const val K_AUTO_NAV = "remote_push_autonav"
    private const val K_APPLE_WGS = "remote_push_apple_wgs"
    private const val CH_PUSH = "motonav_remote_push"
    private const val NOTIFY_PUSH_ID = 202

    @Volatile var enabled = true
        private set
    @Volatile var port = 8765
        private set
    @Volatile var token = ""
        private set
    @Volatile var autoNav = false
        private set
    @Volatile var appleWgs84 = false
        private set

    @Volatile var running = false
        private set
    @Volatile var statusText = "未启动"
        private set
    @Volatile var lastPushText = ""
        private set
    @Volatile var mdnsActive = false
        private set

    private var appCtx: Context? = null
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val worker = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null

    fun load(context: Context) {
        val c = context.applicationContext
        appCtx = c
        val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        enabled = sp.getBoolean(K_ENABLED, true)
        port = sp.getInt(K_PORT, 8765).coerceIn(1024, 65535)
        token = sp.getString(K_TOKEN, "").orEmpty().trim()
        autoNav = sp.getBoolean(K_AUTO_NAV, false)
        appleWgs84 = sp.getBoolean(K_APPLE_WGS, false)
    }

    fun saveConfig(
        context: Context, on: Boolean, newPort: Int, newToken: String,
        autoStart: Boolean, appleIsWgs84: Boolean = appleWgs84
    ) {
        val c = context.applicationContext
        val p = newPort.coerceIn(1024, 65535)
        val tk = newToken.trim()
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(K_ENABLED, on)
            .putInt(K_PORT, p)
            .putString(K_TOKEN, tk)
            .putBoolean(K_AUTO_NAV, autoStart)
            .putBoolean(K_APPLE_WGS, appleIsWgs84)
            .apply()
        enabled = on
        port = p
        token = tk
        autoNav = autoStart
        appleWgs84 = appleIsWgs84
        restart(c)
    }

    fun setEnabled(context: Context, on: Boolean) {
        saveConfig(context, on, port, token, autoNav, appleWgs84)
    }

    fun setAutoNav(context: Context, autoStart: Boolean) {
        saveConfig(context, enabled, port, token, autoStart, appleWgs84)
    }

    fun setAppleWgs84(context: Context, wgs: Boolean) {
        saveConfig(context, enabled, port, token, autoNav, wgs)
    }

    @Synchronized
    fun start(context: Context) {
        load(context)
        if (!enabled) {
            stop()
            statusText = "已关闭"
            return
        }
        if (running && serverSocket != null) return
        stop()
        val c = context.applicationContext
        appCtx = c
        try {
            val ss = ServerSocket(port, 8, InetAddress.getByName("0.0.0.0"))
            serverSocket = ss
            running = true
            statusText = "监听中 :$port"
            registerMdns(c, port)
            val t = Thread({
                while (running && !ss.isClosed) {
                    try {
                        val sock = ss.accept()
                        worker.execute { handleClient(sock) }
                    } catch (_: Throwable) {
                        if (!running) break
                    }
                }
            }, "MotoNav-HttpPush")
            t.isDaemon = true
            acceptThread = t
            t.start()
        } catch (e: Throwable) {
            running = false
            statusText = "启动失败：${e.message}"
        }
    }

    @Synchronized
    fun stop() {
        running = false
        unregisterMdns()
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        acceptThread = null
        if (!enabled) statusText = "已关闭" else if (statusText.startsWith("监听")) statusText = "已停止"
    }

    fun restart(context: Context) {
        stop()
        start(context)
    }

    fun localIpv4(): String {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            var fallback = ""
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if ("wlan" in name || "ap" in name || "eth" in name) return ip
                        if (fallback.isEmpty()) fallback = ip
                    }
                }
            }
            fallback
        } catch (_: Throwable) {
            ""
        }
    }

    fun endpointUrl(): String {
        val ip = localIpv4().ifEmpty { "motonav.local" }
        return "http://$ip:$port/nav"
    }

    fun mdnsUrl(): String = "http://motonav.local:$port/nav"

    // ---------------- mDNS (NsdManager) ----------------

    private fun registerMdns(ctx: Context, p: Int) {
        try {
            val mgr = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val info = NsdServiceInfo().apply {
                serviceName = "motonav"
                serviceType = "_http._tcp."
                port = p
            }
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) { mdnsActive = true }
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { mdnsActive = false }
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) { mdnsActive = false }
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { mdnsActive = false }
            }
            nsdListener = l
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (_: Throwable) {
            mdnsActive = false
        }
    }

    private fun unregisterMdns() {
        val mgr = nsdManager
        val l = nsdListener
        nsdListener = null
        mdnsActive = false
        if (mgr != null && l != null) {
            try { mgr.unregisterService(l) } catch (_: Throwable) {}
        }
    }

    // ---------------- HTTP Server ----------------

    private fun handleClient(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 5000
            val inp = BufferedInputStream(s.getInputStream())
            val reqLine = readLineAscii(inp) ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) {
                writeJson(s, 400, """{"ok":false,"error":"bad request"}""")
                return
            }
            val method = parts[0].uppercase()
            val rawTarget = parts[1]
            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

            val headers = HashMap<String, String>()
            while (true) {
                val line = readLineAscii(inp) ?: break
                if (line.isEmpty()) break
                val c = line.indexOf(':')
                if (c > 0) headers[line.substring(0, c).trim().lowercase()] = line.substring(c + 1).trim()
            }

            val contentLen = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 32768)
            val bodyBytes = if (contentLen > 0) readExact(inp, contentLen) else ByteArray(0)
            val body = bodyBytes.toString(Charsets.UTF_8).trim()

            if (path == "/ping" || path == "/status") {
                val ip = localIpv4()
                val json = JSONObject()
                    .put("ok", true)
                    .put("app", "MotoNav-Standalone")
                    .put("version", APP_VERSION)
                    .put("ip", ip)
                    .put("port", port)
                    .put("mdns", "motonav.local")
                    .put("authRequired", token.isNotEmpty())
                writeJson(s, 200, json.toString())
                return
            }

            if (path != "/nav" && path != "/") {
                writeJson(s, 404, """{"ok":false,"error":"unknown path"}""")
                return
            }

            if (method !in listOf("GET", "POST")) {
                writeJson(s, 405, """{"ok":false,"error":"method not allowed"}""")
                return
            }

            val req = parseIncoming(queryStr, headers["content-type"].orEmpty(), body)
            val expectedToken = token
            if (expectedToken.isNotEmpty()) {
                val got = headers["x-token"] ?: req.token
                if (got != expectedToken) {
                    writeJson(s, 401, """{"ok":false,"error":"invalid token"}""")
                    return
                }
            }

            if (req.shareText == null && req.lat == null && req.keyword.isNullOrBlank()) {
                writeJson(s, 400, """{"ok":false,"error":"missing destination (send text, url, query, or lat/lng)"}""")
                return
            }

            dispatchToApp(req)
            val resp = JSONObject()
                .put("ok", true)
                .put("mode", if (req.shareText != null) "share" else if (req.lat != null) "coords" else "keyword")
                .put("target", req.name ?: req.keyword ?: req.shareText ?: "")
            writeJson(s, 200, resp.toString())
        }
    }

    private fun readLineAscii(inp: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = inp.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 8192) break
        }
        return buf.toString("UTF-8")
    }

    private fun readExact(inp: BufferedInputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = inp.read(out, off, len - off)
            if (r <= 0) break
            off += r
        }
        return if (off == len) out else out.copyOf(off)
    }

    private fun writeJson(s: Socket, code: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val status = when (code) {
            200 -> "200 OK"
            400 -> "400 Bad Request"
            401 -> "401 Unauthorized"
            404 -> "404 Not Found"
            405 -> "405 Method Not Allowed"
            else -> "$code Error"
        }
        val hdr = "HTTP/1.1 $status\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        s.getOutputStream().apply {
            write(hdr.toByteArray(Charsets.US_ASCII))
            write(bytes)
            flush()
        }
    }

    // ---------------- Payload Parsing ----------------

    private class PushReq(
        val shareText: String? = null,
        val name: String? = null,
        val addr: String? = null,
        val lat: Double? = null,
        val lng: Double? = null,
        val keyword: String? = null,
        val token: String = "",
        val autoNavOverride: Boolean? = null
    )

    private fun parseIncoming(queryStr: String, contentType: String, body: String): PushReq {
        val params = HashMap<String, String>()
        parseQueryInto(queryStr, params)
        if ("x-www-form-urlencoded" in contentType.lowercase() && body.isNotEmpty()) {
            parseQueryInto(body, params)
        }

        if (body.startsWith("{")) {
            try {
                val j = JSONObject(body)
                val tk = j.optString("token", params["token"] ?: "")
                val autoOverride = if (j.has("autoNav")) j.optBoolean("autoNav") else null
                val rawText = j.optString("text", j.optString("url", "")).trim()
                if (rawText.isNotEmpty()) {
                    return interpretText(rawText, tk, autoOverride)
                }
                if (j.has("lat") && j.has("lng")) {
                    val lat = j.optDouble("lat", Double.NaN)
                    val lng = j.optDouble("lng", Double.NaN)
                    val coord = j.optString("coord", "gcj02").lowercase()
                    if (!lat.isNaN() && !lng.isNaN() && abs(lat) <= 90 && abs(lng) <= 180) {
                        val gcj = if (coord == "wgs84" || coord == "wgs") MapGeo.wgsToGcj(lat, lng) else doubleArrayOf(lat, lng)
                        return PushReq(
                            name = j.optString("name", "投送目的地").ifBlank { "投送目的地" },
                            addr = j.optString("addr", ""),
                            lat = gcj[0],
                            lng = gcj[1],
                            token = tk,
                            autoNavOverride = autoOverride
                        )
                    }
                }
                val kw = j.optString("query", j.optString("keyword", j.optString("address", j.optString("name", "")))).trim()
                if (kw.isNotEmpty()) {
                    return PushReq(keyword = kw, name = kw, token = tk, autoNavOverride = autoOverride)
                }
            } catch (_: Throwable) {}
        }

        val tk = params["token"].orEmpty()
        val autoOverride = params["autoNav"]?.let { it == "1" || it.equals("true", ignoreCase = true) }

        val urlOrText = params["text"] ?: params["url"]
        if (!urlOrText.isNullOrBlank()) return interpretText(urlOrText, tk, autoOverride)

        val pLat = params["lat"]?.toDoubleOrNull()
        val pLng = params["lng"]?.toDoubleOrNull()
        if (pLat != null && pLng != null && abs(pLat) <= 90 && abs(pLng) <= 180) {
            val coord = params["coord"]?.lowercase().orEmpty()
            val gcj = if (coord == "wgs84" || coord == "wgs") MapGeo.wgsToGcj(pLat, pLng) else doubleArrayOf(pLat, pLng)
            val nm = params["name"]?.takeIf { it.isNotBlank() } ?: "投送目的地"
            return PushReq(name = nm, addr = params["addr"].orEmpty(), lat = gcj[0], lng = gcj[1], token = tk, autoNavOverride = autoOverride)
        }

        val pKw = params["q"] ?: params["query"] ?: params["keyword"] ?: params["address"] ?: params["name"]
        if (!pKw.isNullOrBlank()) return PushReq(keyword = pKw.trim(), name = pKw.trim(), token = tk, autoNavOverride = autoOverride)

        if (body.isNotBlank()) return interpretText(body, tk, autoOverride)
        return PushReq(token = tk, autoNavOverride = autoOverride)
    }

    private fun interpretText(raw: String, tk: String, autoOverride: Boolean?): PushReq {
        val text = raw.trim()
        // 1. Amap share link
        if (AmapShare.findUrl(text) != null) {
            return PushReq(shareText = text, name = "高德分享路线", token = tk, autoNavOverride = autoOverride)
        }
        // 2. Apple Maps URL:
        //    - https://maps.apple.com/place?address=...&coordinate=41.265189,80.243512&name=...
        //    - https://maps.apple.com/?ll=39.9087,116.3975&q=...
        if ("maps.apple.com" in text.lowercase()) {
            val llMatch = Regex("""(?:coordinate|ll|sll)=([-+]?\d+(?:\.\d+)?),([-+]?\d+(?:\.\d+)?)""").find(text)
            if (llMatch != null) {
                val rawLat = llMatch.groupValues[1].toDoubleOrNull()
                val rawLng = llMatch.groupValues[2].toDoubleOrNull()
                if (rawLat != null && rawLng != null) {
                    val coords = if (appleWgs84) MapGeo.wgsToGcj(rawLat, rawLng) else doubleArrayOf(rawLat, rawLng)
                    val nameMatch = Regex("""[?&]name=([^&\s]+)""").find(text)
                        ?: Regex("""[?&]q=([^&\s]+)""").find(text)
                    val addrMatch = Regex("""[?&]address=([^&\s]+)""").find(text)
                    val decodedAddr = addrMatch?.let { decodeUrl(it.groupValues[1]) }?.trim().orEmpty()
                    val decodedName = nameMatch?.let { decodeUrl(it.groupValues[1]) }?.trim()
                        ?.ifBlank { null } ?: decodedAddr.ifBlank { "苹果地图位置" }
                    return PushReq(name = decodedName, addr = decodedAddr, lat = coords[0], lng = coords[1], token = tk, autoNavOverride = autoOverride)
                }
            }
        }
        // 3. Coordinate pair "lat,lng" (default GCJ-02, or prefix wgs:lat,lng)
        val coordMatch = Regex("""^(wgs[:\s]+)?([-+]?\d{1,2}\.\d+)[,\s]+([-+]?\d{1,3}\.\d+)(?:\s+(.+))?$""", RegexOption.IGNORE_CASE).find(text)
        if (coordMatch != null) {
            val isWgs = coordMatch.groupValues[1].isNotEmpty()
            val lat = coordMatch.groupValues[2].toDoubleOrNull()
            val lng = coordMatch.groupValues[3].toDoubleOrNull()
            val label = coordMatch.groupValues[4].trim().ifBlank { "投送位置" }
            if (lat != null && lng != null && abs(lat) <= 90 && abs(lng) <= 180) {
                val gcj = if (isWgs) MapGeo.wgsToGcj(lat, lng) else doubleArrayOf(lat, lng)
                return PushReq(name = label, lat = gcj[0], lng = gcj[1], token = tk, autoNavOverride = autoOverride)
            }
        }
        // 4. Plain destination keyword/address
        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        return PushReq(keyword = firstLine, name = firstLine, token = tk, autoNavOverride = autoOverride)
    }

    private fun parseQueryInto(q: String, out: MutableMap<String, String>) {
        if (q.isBlank()) return
        for (pair in q.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = decodeUrl(pair.substring(0, eq))
            val v = decodeUrl(pair.substring(eq + 1))
            out[k] = v
        }
    }

    private fun decodeUrl(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Throwable) {
        s
    }

    // ---------------- Dispatch to RoutePlanActivity ----------------

    private fun dispatchToApp(req: PushReq) {
        val c = appCtx ?: return
        val shouldAutoNav = req.autoNavOverride ?: autoNav
        val intent = Intent(c, RoutePlanActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(RoutePlanActivity.EXTRA_FROM_HOME, true)
            putExtra(RoutePlanActivity.EXTRA_AUTO_NAV, shouldAutoNav)
            when {
                req.shareText != null -> putExtra(RoutePlanActivity.EXTRA_SHARE, req.shareText)
                req.lat != null && req.lng != null -> {
                    putExtra(RoutePlanActivity.EXTRA_NAME, req.name ?: "投送目的地")
                    putExtra(RoutePlanActivity.EXTRA_ADDR, req.addr ?: "")
                    putExtra(RoutePlanActivity.EXTRA_LAT, req.lat)
                    putExtra(RoutePlanActivity.EXTRA_LNG, req.lng)
                }
                !req.keyword.isNullOrBlank() -> {
                    putExtra(RoutePlanActivity.EXTRA_QUERY, req.keyword)
                    putExtra(RoutePlanActivity.EXTRA_AUTO_PICK, true)
                }
            }
        }
        lastPushText = "${clock()} 收到：${req.name ?: req.keyword ?: "高德分享"}"
        mainHandler.post {
            showPushNotification(c, intent, req.name ?: req.keyword ?: "收到投送目的地")
            try {
                c.startActivity(intent)
            } catch (_: Throwable) {
                // Background Activity Launch restrictions on newer Android will fall back to notification tap
            }
        }
    }

    private fun showPushNotification(c: Context, intent: Intent, title: String) {
        try {
            val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(CH_PUSH, "远程投送目的地", NotificationManager.IMPORTANCE_HIGH)
                nm.createNotificationChannel(ch)
            }
            val pi = PendingIntent.getActivity(
                c, NOTIFY_PUSH_ID, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(c, CH_PUSH)
                .setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle("收到手机投送：$title")
                .setContentText("点击立即打开路线规划")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIFY_PUSH_ID, n)
        } catch (_: Throwable) {}
    }

    private fun clock() = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())

    fun shortcutGuideText(): String = buildString {
        append("1. iPhone 打开「个人热点」，让 CD12 MAX 连上热点。\n\n")
        append("2. 在 iPhone「快捷指令」新建指令：\n")
        append("   • 勾选「在共享表单中显示」（支持接收「文本」「URL」「位置」）。\n")
        append("   • 添加操作「获取 URL 的内容」：\n")
        append("     URL：${endpointUrl()}\n")
        append("     （或试 mDNS：${mdnsUrl()}）\n")
        append("     方法：POST\n")
        if (token.isNotEmpty()) append("     请求头：X-Token = $token\n")
        append("     请求体（选「文件」或「文本」直接放「快捷指令输入」，或选 JSON）：\n")
        append("     {\"text\":\"快捷指令输入\"}\n\n")
        append("3. 支持的内容格式：\n")
        append("   • 高德分享链接/文本\n")
        append("   • 苹果地图分享链接（自动转高德坐标）\n")
        append("   • 直接地名关键词（如：北京南站）\n")
        append("   • 经纬度 JSON：{\"name\":\"地点\",\"lat\":39.9,\"lng\":116.4,\"coord\":\"wgs84\"}\n\n")
        append("4. 探测地址：GET http://<IP>:$port/ping 返回设备状态 JSON。")
    }
}
