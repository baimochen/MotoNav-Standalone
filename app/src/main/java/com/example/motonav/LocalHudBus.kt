package com.example.motonav

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Local standalone state hub replacing the ESP32 Bluetooth link.
 * Parses commands and binary map/route packets produced by NaviBridge and MapFeeder,
 * and exposes decoded vector/raster/route/HUD state to StandaloneHudView.
 */
object LocalHudBus {

    class VectorFeat(
        val cls: Int,
        val poly: Boolean,
        val pts: FloatArray, // interleaved x, y relative to ox, oy (meters)
        val minX: Float,
        val minY: Float,
        val maxX: Float,
        val maxY: Float
    )

    class VectorMap(
        val frameId: Int,
        val ox: Int,
        val oy: Int,
        val feats: List<VectorFeat>
    )

    class RasterMap(
        val frameId: Int,
        val x0: Int,
        val y0: Int,
        val w: Int,
        val h: Int,
        val mpp: Float,       // meters per pixel
        val hasPal: Boolean,
        val pal565: IntArray?,
        val pixels: ByteArray
    )

    class RouteLight(val x: Float, val y: Float, val u: Float)

    class RouteData(
        val frameId: Int,
        val xs: FloatArray,
        val ys: FloatArray,
        val cum: FloatArray,
        val curv: FloatArray,
        val lights: List<RouteLight>
    )

    class GhostData(
        val frameId: Int,
        val xs: FloatArray,
        val ys: FloatArray
    )

    class MapCamPt(val x: Float, val y: Float, val spd: Int, val icon: Int)

    class TrafficSeg(val startM: Float, val endM: Float, val status: Int)

    // ---- HUD & navigation state ----
    @Volatile var inNav = false
    @Volatile var navDir = "S"
    @Volatile var navDist = 0
    @Volatile var navAngle: Int? = null

    @Volatile var speedKmh = -1
    @Volatile var hasCam = false
    @Volatile var camLimit = 0
    @Volatile var camDist = 0

    @Volatile var lanes = IntArray(0) // pairs: bg, rec
    @Volatile var lightDist = -1

    @Volatile var tripOn = false
    @Volatile var tripRemainM = 0
    @Volatile var tripEta = 0 // HHMM
    @Volatile var tripLights = 0
    @Volatile var tripMaxM = 0
    @Volatile var tripDoneM = 0
    private var tripPrevRemain = -1

    // ---- Mode & theme flags ----
    @Volatile var mapOn = true
    @Volatile var themeIdx = 1 // 1 = Vice City (default)
    @Volatile var nightOn = false
    @Volatile var trailMode = 1 // 1 = grey out, 2 = erase
    @Volatile var cleanOn = false
    @Volatile var curveOn = false
    @Volatile var cruiseOn = false
    @Volatile var progressOn = true

    @Volatile var rerouteAt = 0L
    @Volatile var fasterAt = 0L
    @Volatile var fasterMin = 0
    @Volatile var gpsWeak = false

    @Volatile var arriveAt = 0L
    @Volatile var arriveWaypointAt = 0L
    @Volatile var arriveMeters = 0
    @Volatile var arriveMin = 0
    @Volatile var arriveMaxKmh = 0

    // ---- Pose ----
    @Volatile var posFrame = 0
    @Volatile var posX = 0f
    @Volatile var posY = 0f
    @Volatile var posHdg = 0f
    @Volatile var posKmh = 0
    @Volatile var posAt = 0L
    @Volatile var prevPosAt = 0L
    @Volatile var prevPosX = 0f
    @Volatile var prevPosY = 0f
    @Volatile var prevPosHdg = 0f
    @Volatile var turnRateDegPerSec = 0f

    // ---- Map & overlays ----
    @Volatile var vectorMap: VectorMap? = null
    @Volatile var vectorAt = 0L
    @Volatile var rasterMap: RasterMap? = null
    @Volatile var rasterAt = 0L
    @Volatile var routeData: RouteData? = null
    @Volatile var ghostData: GhostData? = null
    @Volatile var mapCams: List<MapCamPt> = emptyList()
    @Volatile var mapCamFrame = 0
    @Volatile var trafficSegs: List<TrafficSeg> = emptyList()

    @Volatile var demoRunning = false

    private val handler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(cb: () -> Unit) { listeners.addIfAbsent(cb) }
    fun removeListener(cb: () -> Unit) { listeners.remove(cb) }
    private fun notifyChanged() {
        for (l in listeners) l()
    }

    private fun now() = SystemClock.elapsedRealtime()

    fun onCommand(raw: String, isEvent: Boolean = false) {
        val m = raw.trim()
        if (m.isEmpty() || m == "P" || m == "#GB?") return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { onCommand(m, isEvent) }
            return
        }

        when {
            m == "C" -> {
                resetNavState()
                notifyChanged()
                return
            }
            m == "#J" -> {
                arriveWaypointAt = now()
                notifyChanged()
                return
            }
            m.startsWith("#O") -> {
                val parts = m.substring(2).split("/")
                if (parts.size == 3) {
                    arriveMeters = parts[0].toIntOrNull() ?: 0
                    arriveMin = parts[1].toIntOrNull() ?: 0
                    arriveMaxKmh = parts[2].toIntOrNull() ?: 0
                }
                return
            }
            m.startsWith("#v,") -> {
                speedKmh = m.substring(3).toIntOrNull() ?: -1
                notifyChanged()
                return
            }
            m.startsWith("#k") -> {
                val parts = m.split(",")
                if (parts.size >= 3) {
                    hasCam = true
                    camLimit = parts[1].toIntOrNull() ?: 0
                    camDist = parts[2].toIntOrNull() ?: 0
                } else {
                    hasCam = false
                    camLimit = 0
                }
                notifyChanged()
                return
            }
            m.startsWith("#j") -> {
                val code = if (m.length > 3 && m[2] == ',') m.substring(3) else ""
                val n = minOf(8, code.length / 2)
                lanes = IntArray(n * 2) { idx ->
                    val ch = code[idx]
                    when (ch) {
                        in '0'..'9' -> ch - '0'
                        in 'a'..'e' -> 10 + (ch - 'a')
                        in 'A'..'E' -> 10 + (ch - 'A')
                        else -> 255
                    }
                }
                notifyChanged()
                return
            }
            m.startsWith("#e,") -> {
                val parts = m.split(",")
                if (parts.size >= 4) {
                    val rm = (parts[1].toIntOrNull() ?: 0).coerceAtLeast(0)
                    tripRemainM = rm
                    tripEta = parts[2].toIntOrNull() ?: 0
                    tripLights = (parts[3].toIntOrNull() ?: 0).coerceAtLeast(0)
                    if (tripPrevRemain >= 0 && rm < tripPrevRemain) {
                        tripDoneM += (tripPrevRemain - rm)
                    }
                    tripPrevRemain = rm
                    if (rm > tripMaxM) tripMaxM = rm
                    tripOn = true
                }
                notifyChanged()
                return
            }
            m.startsWith("#g") -> {
                lightDist = if (m.startsWith("#g,")) (m.substring(3).toIntOrNull() ?: -1) else -1
                notifyChanged()
                return
            }
            m.startsWith("#m,") -> {
                mapOn = (m.substring(3).toIntOrNull() ?: 1) != 0
                notifyChanged()
                return
            }
            m.startsWith("#t,") -> {
                val t = m.substring(3).toIntOrNull()
                if (t != null && MapStylePolicy.isValid(t)) themeIdx = t
                notifyChanged()
                return
            }
            m.startsWith("#n,") -> {
                nightOn = (m.substring(3).toIntOrNull() ?: 0) != 0
                notifyChanged()
                return
            }
            m.startsWith("#r,") -> {
                val r = m.substring(3).toIntOrNull() ?: 1
                trailMode = if (r == 2) 2 else 1
                notifyChanged()
                return
            }
            m.startsWith("#w,") -> {
                cleanOn = (m.substring(3).toIntOrNull() ?: 0) != 0
                notifyChanged()
                return
            }
            m.startsWith("#Q,") -> {
                curveOn = (m.substring(3).toIntOrNull() ?: 0) != 0
                notifyChanged()
                return
            }
            m.startsWith("#z,") -> {
                cruiseOn = (m.substring(3).toIntOrNull() ?: 0) != 0
                if (cruiseOn) inNav = true
                notifyChanged()
                return
            }
            m == "#M1" -> { progressOn = true; notifyChanged(); return }
            m == "#M0" -> { progressOn = false; notifyChanged(); return }
            m == "#o" -> { ghostData = null; notifyChanged(); return }
            m.startsWith("#y,") -> {
                rerouteAt = if ((m.substring(3).toIntOrNull() ?: 0) != 0) now() else 0L
                notifyChanged()
                return
            }
            m.startsWith("#x,") -> {
                gpsWeak = (m.substring(3).toIntOrNull() ?: 0) != 0
                notifyChanged()
                return
            }
            m.startsWith("#h") -> {
                if (m.startsWith("#h,")) {
                    fasterMin = m.substring(3).toIntOrNull() ?: 1
                    fasterAt = now()
                } else {
                    fasterAt = 0L
                }
                notifyChanged()
                return
            }
            m.startsWith("#p,") -> {
                val parts = m.split(",")
                if (parts.size >= 6) {
                    val fid = parts[1].toIntOrNull() ?: 0
                    val x = (parts[2].toIntOrNull() ?: 0) / 10f
                    val y = (parts[3].toIntOrNull() ?: 0) / 10f
                    val hdg = ((parts[4].toIntOrNull() ?: 0) % 360 + 360) % 360f
                    val kmh = parts[5].toIntOrNull() ?: 0
                    val t = now()
                    if (posAt > 0 && fid == posFrame) {
                        val dt = (t - posAt) / 1000f
                        if (dt in 0.1f..3.0f) {
                            var dh = hdg - posHdg
                            while (dh > 180f) dh -= 360f
                            while (dh < -180f) dh += 360f
                            val rate = dh / dt
                            turnRateDegPerSec = (turnRateDegPerSec * 0.4f + rate * 0.6f).coerceIn(-90f, 90f)
                        } else {
                            turnRateDegPerSec = 0f
                        }
                        prevPosAt = posAt
                        prevPosX = posX
                        prevPosY = posY
                        prevPosHdg = posHdg
                    } else {
                        turnRateDegPerSec = 0f
                    }
                    posFrame = fid
                    posX = x
                    posY = y
                    posHdg = hdg
                    posKmh = kmh
                    posAt = t
                    if (cruiseOn) inNav = true
                    notifyChanged()
                }
                return
            }
            m.startsWith("#c") -> {
                val parts = m.split(",")
                if (parts.size < 6) {
                    mapCams = emptyList()
                } else {
                    val fid = parts[1].toIntOrNull() ?: 0
                    val list = ArrayList<MapCamPt>()
                    var i = 2
                    while (i + 3 < parts.size) {
                        val x = parts[i].toFloatOrNull() ?: 0f
                        val y = parts[i + 1].toFloatOrNull() ?: 0f
                        val spd = parts[i + 2].toIntOrNull() ?: 0
                        val icon = parts[i + 3].toIntOrNull() ?: 0
                        list.add(MapCamPt(x, y, spd, icon))
                        i += 4
                    }
                    mapCamFrame = fid
                    mapCams = list
                }
                notifyChanged()
                return
            }
            m.startsWith("#u") -> {
                val parts = m.split(",")
                val list = ArrayList<TrafficSeg>()
                var i = 1
                while (i + 2 < parts.size) {
                    val a = parts[i].toFloatOrNull() ?: 0f
                    val b = parts[i + 1].toFloatOrNull() ?: 0f
                    val st = parts[i + 2].toIntOrNull() ?: 0
                    if (b > a && st >= 2) list.add(TrafficSeg(a, b, st))
                    i += 3
                }
                trafficSegs = list
                notifyChanged()
                return
            }
            m.startsWith("#") -> return
        }

        // Navigation directive: e.g. L,120,-95 or S,800 or A,0
        val parts = m.split(",")
        val dir = parts[0]
        if (dir in listOf("L", "R", "SL", "SR", "U", "S", "A")) {
            inNav = true
            navDir = dir
            navDist = parts.getOrNull(1)?.toIntOrNull() ?: 0
            navAngle = parts.getOrNull(2)?.toIntOrNull()
            if (dir == "A" && navDist == 0) {
                arriveAt = now()
            }
            notifyChanged()
        }
    }

    fun onBulk(type: Int, id: Int, data: ByteArray) {
        when (type) {
            MapFeeder.TYPE_CHUNK -> {
                val parsed = decodeVector(data) ?: return
                handler.post {
                    vectorMap = parsed
                    vectorAt = now()
                    notifyChanged()
                }
            }
            MapFeeder.TYPE_RASTER -> {
                val parsed = decodeRaster(data) ?: return
                handler.post {
                    rasterMap = parsed
                    rasterAt = now()
                    notifyChanged()
                }
            }
            MapFeeder.TYPE_ROUTE -> {
                val parsed = decodeRoute(data) ?: return
                handler.post {
                    routeData = parsed
                    notifyChanged()
                }
            }
            MapFeeder.TYPE_GHOST -> {
                val parsed = decodeGhost(data) ?: return
                handler.post {
                    ghostData = parsed
                    notifyChanged()
                }
            }
        }
    }

    private fun resetNavState() {
        inNav = false
        cruiseOn = false
        tripOn = false
        tripRemainM = 0
        tripMaxM = 0
        tripDoneM = 0
        tripPrevRemain = -1
        lightDist = -1
        mapCams = emptyList()
        ghostData = null
        trafficSegs = emptyList()
        rerouteAt = 0L
        fasterAt = 0L
        gpsWeak = false
        speedKmh = -1
        hasCam = false
        camLimit = 0
        lanes = IntArray(0)
        arriveAt = 0L
        arriveWaypointAt = 0L
    }

    // ---------------- Binary Decoders ----------------

    private fun u8(b: ByteArray, p: Int) = b[p].toInt() and 0xFF
    private fun u16(b: ByteArray, p: Int) = u8(b, p) or (u8(b, p + 1) shl 8)
    private fun i16(b: ByteArray, p: Int) = u16(b, p).toShort().toInt()
    private fun i32(b: ByteArray, p: Int) =
        u8(b, p) or (u8(b, p + 1) shl 8) or (u8(b, p + 2) shl 16) or (b[p + 3].toInt() shl 24)

    private fun decodeVector(b: ByteArray): VectorMap? {
        if (b.size < 12) return null
        val frameId = u16(b, 0)
        val ox = i32(b, 2)
        val oy = i32(b, 6)
        val cnt = u16(b, 10)
        val feats = ArrayList<VectorFeat>(cnt)
        var pos = 12
        for (i in 0 until cnt) {
            if (pos + 3 > b.size) break
            val rawCls = u8(b, pos)
            val np = u16(b, pos + 1)
            pos += 3
            if (pos + np * 4 > b.size) break
            val poly = (rawCls and 0x80) != 0
            val cls = rawCls and 0x7F
            val pts = FloatArray(np * 2)
            var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (k in 0 until np) {
                val x = i16(b, pos).toFloat()
                val y = i16(b, pos + 2).toFloat()
                pts[2 * k] = x
                pts[2 * k + 1] = y
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
                pos += 4
            }
            feats.add(VectorFeat(cls, poly, pts, minX, minY, maxX, maxY))
        }
        return VectorMap(frameId, ox, oy, feats)
    }

    private fun decodeRaster(b: ByteArray): RasterMap? {
        if (b.size < 16) return null
        val frameId = u16(b, 0)
        val x0 = i32(b, 2)
        val y0 = i32(b, 6)
        val w = u16(b, 10)
        val h = u16(b, 12)
        val mppFlag = u16(b, 14)
        val hasPal = (mppFlag and 0x8000) != 0
        val mm = mppFlag and 0x3FFF
        val mpp = mm / 1000f
        var pos = 16
        var pal: IntArray? = null
        if (hasPal) {
            if (pos + 32 > b.size) return null
            pal = IntArray(16) { idx -> u16(b, pos + idx * 2) }
            pos += 32
        }
        val total = w * h
        if (total <= 0 || total > 4_000_000) return null
        val pixels = ByteArray(total)
        var p = 0
        while (pos < b.size && p < total) {
            val v = u8(b, pos++)
            val c = (v and 0x0F).toByte()
            var run = (v ushr 4) + 1
            if ((v ushr 4) == 15) {
                if (pos >= b.size) break
                run = 16 + u8(b, pos++)
            }
            val end = minOf(total, p + run)
            while (p < end) pixels[p++] = c
        }
        return RasterMap(frameId, x0, y0, w, h, mpp, hasPal, pal, pixels)
    }

    private fun decodeRoute(b: ByteArray): RouteData? {
        if (b.size < 12) return null
        val frameId = u16(b, 0)
        var x = i32(b, 2)
        var y = i32(b, 6)
        val n = u16(b, 10)
        if (n <= 0 || 12 + (n - 1) * 4 > b.size) return null
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        xs[0] = x.toFloat(); ys[0] = y.toFloat()
        var pos = 12
        for (i in 1 until n) {
            x += i16(b, pos)
            y += i16(b, pos + 2)
            xs[i] = x.toFloat()
            ys[i] = y.toFloat()
            pos += 4
        }
        val cum = FloatArray(n)
        for (i in 1 until n) {
            val dx = xs[i] - xs[i - 1]
            val dy = ys[i] - ys[i - 1]
            cum[i] = cum[i - 1] + sqrt(dx * dx + dy * dy)
        }
        // Curvature: angle change over +/- 20m window (matches MotoNav.ino)
        val curv = FloatArray(n)
        var j0 = 0
        var j1 = 0
        for (i in 0 until n) {
            while (j0 < i && cum[i] - cum[j0] > 20f) j0++
            while (j1 < n - 1 && cum[j1] - cum[i] < 20f) j1++
            if (i > j0 && j1 > i) {
                val ax = xs[i] - xs[j0]; val ay = ys[i] - ys[j0]
                val bx = xs[j1] - xs[i]; val by = ys[j1] - ys[i]
                var a = abs(atan2(ax * by - ay * bx, ax * bx + ay * by)) * (180f / PI.toFloat())
                if (a > 180f) a = 360f - a
                curv[i] = a
            }
        }
        val lights = ArrayList<RouteLight>()
        if (pos + 2 <= b.size) {
            val lc = u16(b, pos)
            pos += 2
            for (i in 0 until lc) {
                if (pos + 11 > b.size) break
                val lx = i32(b, pos).toFloat()
                val ly = i32(b, pos + 4).toFloat()
                val seg = u16(b, pos + 8)
                val frac = u8(b, pos + 10) / 255f
                lights.add(RouteLight(lx, ly, seg + frac))
                pos += 11
            }
        }
        return RouteData(frameId, xs, ys, cum, curv, lights)
    }

    private fun decodeGhost(b: ByteArray): GhostData? {
        if (b.size < 12) return null
        val frameId = u16(b, 0)
        var x = i32(b, 2)
        var y = i32(b, 6)
        val n = u16(b, 10)
        if (n <= 0 || 12 + (n - 1) * 4 > b.size) return null
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        xs[0] = x.toFloat(); ys[0] = y.toFloat()
        var pos = 12
        for (i in 1 until n) {
            x += i16(b, pos)
            y += i16(b, pos + 2)
            xs[i] = x.toFloat()
            ys[i] = y.toFloat()
            pos += 4
        }
        return GhostData(frameId, xs, ys)
    }

    // ---------------- Built-in Offline Demo Driver ----------------
    private var demoStep = 0
    private val demoTick = object : Runnable {
        override fun run() {
            if (!demoRunning) return
            val route = routeData ?: return
            val n = route.xs.size
            val idx = demoStep % (n - 1)
            val frac = (demoStep % 10) / 10f
            val i0 = (demoStep / 10) % (n - 1)
            val i1 = minOf(n - 1, i0 + 1)
            val x = route.xs[i0] + (route.xs[i1] - route.xs[i0]) * frac
            val y = route.ys[i0] + (route.ys[i1] - route.ys[i0]) * frac
            val dx = route.xs[i1] - route.xs[i0]
            val dy = route.ys[i1] - route.ys[i0]
            val hdg = ((atan2(dx.toDouble(), dy.toDouble()) * 180.0 / PI) + 360.0) % 360.0
            val kmh = 54 + (sin(demoStep * 0.12) * 18).roundToInt()

            onCommand("#p,999,${(x * 10).roundToInt()},${(y * 10).roundToInt()},${hdg.roundToInt()},$kmh")
            onCommand("#v,$kmh")

            val remainM = maxOf(20, (route.cum.last() - route.cum[i0]).roundToInt())
            val nextTurnIdx = when {
                i0 < 15 -> 15
                i0 < 30 -> 30
                i0 < 45 -> 45
                else -> n - 1
            }
            val distToTurn = maxOf(10, (route.cum[nextTurnIdx] - route.cum[i0]).roundToInt())
            val dirMsg = when {
                nextTurnIdx == 15 -> "R,$distToTurn,90"
                nextTurnIdx == 30 -> "L,$distToTurn,-115"
                nextTurnIdx == 45 -> "SR,$distToTurn,45"
                else -> "A,$distToTurn"
            }
            onCommand(dirMsg)
            onCommand("#e,$remainM,1235,3")
            if (distToTurn <= 180) {
                onCommand("#j,0f0011")
                onCommand("#g,${minOf(250, distToTurn)}")
            } else {
                onCommand("#j")
                onCommand("#g")
            }
            if (i0 in 6..14) onCommand("#k,60,${maxOf(30, (14 - i0) * 35)}")
            else onCommand("#k")

            demoStep++
            if (i0 >= n - 2) demoStep = 0
            handler.postDelayed(this, 180)
        }
    }

    fun startDemo() {
        stopDemo()
        demoRunning = true
        demoStep = 0
        val fid = 999
        val feats = ArrayList<VectorFeat>()
        // Park & river polygons
        feats.add(VectorFeat(
            MapGeo.CLS_WATER, true,
            floatArrayOf(-900f, 180f, -150f, 240f, 350f, 320f, 900f, 260f, 900f, 380f, 350f, 440f, -150f, 360f, -900f, 290f),
            -900f, 180f, 900f, 440f
        ))
        feats.add(VectorFeat(
            MapGeo.CLS_PARK, true,
            floatArrayOf(120f, -260f, 420f, -260f, 460f, -40f, 140f, -20f),
            120f, -260f, 460f, -20f
        ))
        feats.add(VectorFeat(
            MapGeo.CLS_PARK, true,
            floatArrayOf(-480f, -100f, -200f, -100f, -180f, 140f, -460f, 140f),
            -480f, -100f, -180f, 140f
        ))
        // City road grid
        for (gx in -800..800 step 200) {
            feats.add(VectorFeat(if (gx == 0) 2 else 4, false, floatArrayOf(gx.toFloat(), -900f, gx.toFloat(), 900f), gx.toFloat(), -900f, gx.toFloat(), 900f))
        }
        for (gy in -800..800 step 200) {
            feats.add(VectorFeat(if (gy == 0 || gy == 400) 2 else 3, false, floatArrayOf(-900f, gy.toFloat(), 900f, gy.toFloat()), -900f, gy.toFloat(), 900f, gy.toFloat()))
        }
        // Diagonal arterial
        feats.add(VectorFeat(1, false, floatArrayOf(-700f, -700f, 0f, 0f, 700f, 500f), -700f, -700f, 700f, 500f))

        vectorMap = VectorMap(fid, 0, 0, feats)
        vectorAt = now()

        // Smooth curved route across the city grid (60 points)
        val pts = ArrayList<Float>()
        for (i in 0..15) { pts.add(0f); pts.add(-400f + i * 26.6f) }
        for (i in 1..15) { pts.add(i * 26.6f); pts.add((sin(i * 0.2) * 35.0).toFloat()) }
        for (i in 1..15) { pts.add(400f - i * 12f); pts.add(i * 26.6f) }
        for (i in 1..15) { pts.add(220f + i * 22f); pts.add(400f + i * 18f) }

        val n = pts.size / 2
        val xs = FloatArray(n) { pts[2 * it] }
        val ys = FloatArray(n) { pts[2 * it + 1] }
        val cum = FloatArray(n)
        for (i in 1 until n) cum[i] = cum[i - 1] + kotlin.math.hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
        val curv = FloatArray(n) { i -> if (i in 13..17 || i in 28..33) 65f else if (i in 43..47) 35f else 5f }
        val lights = listOf(RouteLight(0f, 0f, 15f), RouteLight(400f, 0f, 30f), RouteLight(220f, 400f, 45f))
        routeData = RouteData(fid, xs, ys, cum, curv, lights)
        ghostData = GhostData(fid, floatArrayOf(0f, 0f, 200f, 200f, 220f, 400f), floatArrayOf(-400f, 0f, 0f, 200f, 400f, 400f))
        trafficSegs = listOf(TrafficSeg(280f, 460f, 3), TrafficSeg(750f, 920f, 2))
        mapCamFrame = fid
        mapCams = listOf(MapCamPt(0f, -100f, 60, 2), MapCamPt(260f, 15f, 0, 3), MapCamPt(310f, 220f, 0, 16))
        cruiseOn = false
        mapOn = true
        inNav = true
        handler.post(demoTick)
    }

    fun stopDemo() {
        demoRunning = false
        handler.removeCallbacks(demoTick)
    }
}
