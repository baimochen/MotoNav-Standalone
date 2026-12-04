package com.example.motonav

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Standalone MotoNav renderer for 410x502 (CD12 MAX) and scaled phone preview.
 * Supports:
 * - 12 minimap styles (Day + Night), vector & raster basemaps, Dragon Radar, Compass, Radar, Pixel, Blueprint
 * - Big Arrow 3-stage navigation mode
 * - Cruise mode, curved-road coloring, traffic overlay, ghost route, speed cams & lights
 * - Perimeter trip-progress ring & turn-countdown ring
 */
class StandaloneHudView(context: Context) : View(context) {

    companion object {
        const val LOGICAL_W = 410f
        const val LOGICAL_H = 502f
        const val CX = LOGICAL_W / 2f
        const val CY = LOGICAL_H / 2f
        const val MAP_PY = 266f

        private const val STAGE_FAR_M = 500
        private const val STAGE_NEAR_M = 100
        private const val MAP_NEAR_M = 150

        private const val ST_VICE = 1
        private const val ST_NEON = 3
        private const val ST_PAPER = 4
        private const val ST_MINIMAL = 5
        private const val ST_BLUEPRINT = 6
        private const val ST_PIXEL = 7
        private const val ST_RADAR = 8
        private const val ST_COMPASS = 9
        private const val ST_SAT = 10
        private const val ST_DRAGON = 11

        private fun rgb565(c: Int): Int {
            val r = ((c shr 11) and 0x1F) * 255 / 31
            val g = ((c shr 5) and 0x3F) * 255 / 63
            val b = (c and 0x1F) * 255 / 31
            return Color.rgb(r, g, b)
        }

        private fun blendColor(a: Int, b: Int, ratio: Float): Int {
            val t = ratio.coerceIn(0f, 1f)
            val r = (Color.red(a) * (1f - t) + Color.red(b) * t).roundToInt()
            val g = (Color.green(a) * (1f - t) + Color.green(b) * t).roundToInt()
            val bl = (Color.blue(a) * (1f - t) + Color.blue(b) * t).roundToInt()
            return Color.rgb(r, g, bl)
        }

        class ThemeColors(
            val block: Int, val road: Int, val park: Int, val water: Int,
            val route: Int, val route2: Int, val hud: Int, val blip: Int,
            val done: Int, val done2: Int
        )

        private fun theme(
            block: Int, road: Int, park: Int, water: Int,
            route: Int, route2: Int, hud: Int, blip: Int,
            done: Int, done2: Int
        ) = ThemeColors(
            rgb565(block), rgb565(road), rgb565(park), rgb565(water),
            rgb565(route), rgb565(route2), rgb565(hud), rgb565(blip),
            rgb565(done), rgb565(done2)
        )

        private val THEMES_DAY = arrayOf(
            theme(0xDEFB, 0x3186, 0x5DEB, 0x4C9B, 0xA21E, 0x58F1, 0xFFFF, 0xFE80, 0x94B3, 0x5AEC), // 0 原版
            theme(0xE6D9, 0x3187, 0x760D, 0x4E3B, 0xF258, 0x78EC, 0x6F5F, 0xF258, 0xA4B4, 0x62CC), // 1 罪恶都市
            theme(0x3A08, 0x9D15, 0x4327, 0x2A8F, 0xA2DF, 0x38EC, 0xFFFF, 0xFE87, 0x738F, 0x18E4), // 2 GTA5
            theme(0x0021, 0x04B6, 0x0103, 0x1847, 0xF815, 0x5007, 0xB7FF, 0xFF20, 0x39EA, 0x10A3), // 3 赛博霓虹
            theme(0xEF18, 0xF5CD, 0xC6B3, 0x9E3A, 0xB0A3, 0x5841, 0xFFFF, 0x298F, 0xA490, 0x6B0A), // 4 复古纸地图
            theme(0x0000, 0x39C7, 0x08A1, 0x0863, 0xFFFF, 0x39E7, 0xFFFF, 0xFFFF, 0x528A, 0x2104), // 5 极简黑白
            theme(0x094B, 0xDF5F, 0x1A50, 0x2B35, 0xFE87, 0x08E8, 0xFFFF, 0xFE87, 0x6C76, 0x116B), // 6 蓝图
            theme(0x8E0E, 0xE7DA, 0x334A, 0x08C4, 0x08C4, 0xE7DA, 0xE7DA, 0x08C4, 0x334A, 0x8E0E), // 7 掌机像素
            theme(0x00C1, 0x0B46, 0x0183, 0x0084, 0x57F0, 0x01C2, 0x97F5, 0xCFF9, 0x1AC6, 0x0101), // 8 雷达
            theme(0x0863, 0x29AA, 0x08C4, 0x08A6, 0xFD80, 0x3940, 0xFF35, 0xFD80, 0x6AC7, 0x18A1), // 9 寻宝罗盘
            theme(0x5B08, 0x8C50, 0x3285, 0x29E8, 0x073F, 0x0188, 0xFFFF, 0xF9E7, 0xA514, 0x3186), // 10 卫星图
            theme(0x36C7, 0x0000, 0x0000, 0x0000, 0xFFF0, 0x0941, 0xFFFF, 0xFDC4, 0x7D69, 0x1283)  // 11 龙珠雷达
        )

        private val THEMES_NIGHT = arrayOf(
            theme(0x18E5, 0x5B0E, 0x19E5, 0x118B, 0xA21E, 0x2848, 0xFFFF, 0xFE80, 0x4A8B, 0x0862),
            theme(0x20C7, 0x6271, 0x1207, 0x0A2B, 0xF258, 0x5047, 0x6F5F, 0xF258, 0x7370, 0x1063),
            theme(0x10C3, 0x5AED, 0x1163, 0x1107, 0xAB3F, 0x30AB, 0xEF5D, 0xFE87, 0x4229, 0x0841),
            theme(0x0021, 0x04B6, 0x0103, 0x1847, 0xF815, 0x5007, 0xB7FF, 0xFF20, 0x39EA, 0x10A3),
            theme(0x0021, 0x04B6, 0x0103, 0x1847, 0xF815, 0x5007, 0xB7FF, 0xFF20, 0x39EA, 0x10A3),
            theme(0x0000, 0x39C7, 0x08A1, 0x0863, 0xFFFF, 0x39E7, 0xFFFF, 0xFFFF, 0x528A, 0x2104),
            theme(0x00C7, 0xAE3D, 0x118B, 0x1A50, 0xFE87, 0x00A5, 0xFFFF, 0xFE87, 0x4B52, 0x08E7),
            theme(0x334A, 0x8E0E, 0x08C4, 0x08C4, 0xE7DA, 0x08C4, 0xE7DA, 0xE7DA, 0x334A, 0x08C4),
            theme(0x00C1, 0x0B46, 0x0183, 0x0084, 0x57F0, 0x01C2, 0x97F5, 0xCFF9, 0x1AC6, 0x0101),
            theme(0x0863, 0x29AA, 0x08C4, 0x08A6, 0xFD80, 0x3940, 0xFF35, 0xFD80, 0x6AC7, 0x18A1),
            theme(0x5B08, 0x8C50, 0x3285, 0x29E8, 0x073F, 0x0188, 0xFFFF, 0xF9E7, 0xA514, 0x3186),
            theme(0x1384, 0x0000, 0x0000, 0x0000, 0xFFF0, 0x0941, 0xFFFF, 0xFDC4, 0x7D69, 0x1283)
        )
    }

    private var viewInit = false
    private var viewHdg = 0f
    private var viewScale = 0.7f
    private var lastFrameMs = 0L

    private var ringActive = false
    private var ringShown = 0f
    private var ringTarget = 0f
    private var ringDir = ""

    private var holdProgress = 0f
    private var holdHolding = false

    fun setHoldState(progress: Float, holding: Boolean) {
        val p = progress.coerceIn(0f, 1f)
        if (p != holdProgress || holding != holdHolding) {
            holdProgress = p
            holdHolding = holding
            invalidate()
        }
    }

    // Cached raster bitmap
    private var cachedRasterRef: LocalHudBus.RasterMap? = null
    private var cachedTheme = -1
    private var cachedNight = false
    private var cachedBitmap: Bitmap? = null
    private var cachedPixels: IntArray? = null

    // Reusable drawing objects
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }
    private val path = Path()
    private val perimPath = Path()
    private val segPath = Path()
    private val perimMeasure = PathMeasure()
    private val matrix = Matrix()
    private val clipPath = Path()
    private val frameRect = RectF(0f, 0f, LOGICAL_W, LOGICAL_H)
    private val obs = ArrayList<RectF>(24)

    private var vignetteShader: Shader? = null

    private fun styleIdx(): Int =
        if (LocalHudBus.nightOn && LocalHudBus.themeIdx == ST_PAPER) ST_NEON else LocalHudBus.themeIdx

    private fun currentTheme(): ThemeColors {
        val idx = LocalHudBus.themeIdx.coerceIn(0, THEMES_DAY.lastIndex)
        return (if (LocalHudBus.nightOn) THEMES_NIGHT else THEMES_DAY)[idx]
    }

    private val busListener: () -> Unit = { postInvalidateOnAnimation() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        LocalHudBus.addListener(busListener)
    }

    override fun onDetachedFromWindow() {
        LocalHudBus.removeListener(busListener)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawColor(Color.BLACK)

        val scale = min(w / LOGICAL_W, h / LOGICAL_H)
        val dx = (w - LOGICAL_W * scale) / 2f
        val dy = (h - LOGICAL_H * scale) / 2f

        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)

        clipPath.reset()
        clipPath.addRoundRect(frameRect, 24f, 24f, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)

        drawLogicalFrame(canvas)
        if (holdProgress > 0.015f) {
            drawHoldMenuRing(canvas)
        }

        canvas.restore()
        canvas.restore()

        // Keep smooth animations running during active map/radar/compass/arrive states
        val st = styleIdx()
        val animated = mapModeActive() && (
            st == ST_RADAR || st == ST_COMPASS || LocalHudBus.demoRunning ||
                LocalHudBus.posKmh > 0 || (SystemClock.elapsedRealtime() - LocalHudBus.arriveAt < 7000)
            )
        if (animated || ringActive) {
            postInvalidateOnAnimation()
        }
    }

    private fun mapModeActive(): Boolean {
        if (!LocalHudBus.mapOn || !LocalHudBus.inNav) return false
        val st = styleIdx()
        val vec = LocalHudBus.vectorMap
        val ras = LocalHudBus.rasterMap
        val vecOK = st != ST_DRAGON && vec != null && vec.frameId == LocalHudBus.posFrame
        val rasOK = st != ST_DRAGON && ras != null && ras.frameId == LocalHudBus.posFrame
        return (st == ST_DRAGON || vecOK || rasOK) && LocalHudBus.posAt > 0L
    }

    private fun drawLogicalFrame(c: Canvas) {
        val t = SystemClock.elapsedRealtime()
        val vdt = if (lastFrameMs > 0) ((t - lastFrameMs) / 1000f).coerceIn(0.008f, 0.2f) else 0.03f
        lastFrameMs = t

        updateRingTarget()
        if (ringActive) {
            val diff = ringTarget - ringShown
            ringShown = if (abs(diff) < 0.002f) ringTarget else ringShown + diff * 0.35f
        }

        // Arrival celebration overlay (7s after destination or 3s after waypoint)
        val arrAge = t - LocalHudBus.arriveAt
        if (LocalHudBus.arriveAt > 0L && arrAge in 0..7000L) {
            drawArriveFx(c, arrAge / 1000f, waypoint = false)
            return
        }
        val wpAge = t - LocalHudBus.arriveWaypointAt
        if (LocalHudBus.arriveWaypointAt > 0L && wpAge in 0..3000L) {
            drawArriveFx(c, wpAge / 1000f, waypoint = true)
            return
        }

        if (!LocalHudBus.inNav) {
            drawWaitingScreen(c)
            return
        }

        if (mapModeActive()) {
            drawMapFrame(c, t, vdt)
            return
        }

        viewInit = false
        if (LocalHudBus.cruiseOn) {
            c.drawColor(Color.BLACK)
            val over = LocalHudBus.hasCam && LocalHudBus.camLimit > 0 && LocalHudBus.speedKmh > LocalHudBus.camLimit
            if (over) drawPerimeterRing(c, 0f, 1f, 6f, Color.parseColor("#FF3B30"))
            drawSpeedBlock(c, over, bigMode = true)
            drawOutlinedText(c, "CRUISE", CX, 315f, 34f, Color.parseColor("#43E1F0"), outlineW = 4f)
            drawNavHints(c, 210f)
            return
        }

        drawBigArrowFrame(c)
    }

    // ================= Waiting / Standby =================

    private fun drawWaitingScreen(c: Canvas) {
        c.drawColor(Color.parseColor("#0B0812"))
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#43E1F0")
        c.drawCircle(CX, 165f, 44f, paint)
        paint.color = Color.parseColor("#0B0812")
        c.drawCircle(CX, 165f, 36f, paint)
        drawOutlinedText(c, "MOTO", CX, 175f, 22f, Color.parseColor("#FF4FB4"), outlineW = 0f)
        drawOutlinedText(c, "MotoNav 单机码表", CX, 255f, 26f, Color.WHITE, outlineW = 0f)
        drawOutlinedText(c, "410×502 · 12种风格就绪", CX, 290f, 15f, Color.parseColor("#A79DB6"), outlineW = 0f)
        drawOutlinedText(c, "点击上方按钮开始导航、巡航或风格演示", CX, 330f, 13f, Color.parseColor("#43E1F0"), outlineW = 0f)
    }

    // ================= Map Frame (12 Themes) =================

    private fun drawMapFrame(c: Canvas, t: Long, vdt: Float) {
        val th = currentTheme()
        val st = styleIdx()
        val dragon = st == ST_DRAGON

        // Pose prediction (forward along velocity + turn rate)
        val dtPos = ((t - LocalHudBus.posAt) / 1000f).coerceIn(0f, 1.5f)
        val spdMs = LocalHudBus.posKmh / 3.6f
        val tr = LocalHudBus.turnRateDegPerSec
        val hPred = ((LocalHudBus.posHdg + tr * dtPos * 0.5f) % 360f + 360f) % 360f
        val hRad = Math.toRadians(((LocalHudBus.posHdg + hPred) * 0.5f).toDouble())
        val cx = LocalHudBus.posX + (spdMs * dtPos * sin(hRad)).toFloat()
        val cy = LocalHudBus.posY + (spdMs * dtPos * cos(hRad)).toFloat()

        if (!viewInit) { viewHdg = hPred; viewInit = true }
        var dh = hPred - viewHdg
        while (dh > 180f) dh -= 360f
        while (dh < -180f) dh += 360f
        viewHdg = ((viewHdg + dh * (1f - exp(-vdt / 0.20f))) % 360f + 360f) % 360f

        val vec = LocalHudBus.vectorMap
        val ras = LocalHudBus.rasterMap
        val vecOK = !dragon && vec != null && vec.frameId == LocalHudBus.posFrame
        val rasOK = !dragon && ras != null && ras.frameId == LocalHudBus.posFrame
        val useRaster = rasOK && (!vecOK || LocalHudBus.rasterAt >= LocalHudBus.vectorAt)

        val targetScale = (0.85f - LocalHudBus.posKmh * 0.0055f).coerceIn(0.38f, if (useRaster) 0.65f else 0.88f)
        viewScale += (targetScale - viewScale) * (1f - exp(-vdt / 1.0f))

        val sc = viewScale
        val hs = (viewHdg * PI / 180.0).toFloat()
        val cs = cos(hs)
        val sn = sin(hs)
        val viewR = (CX + 120f) / sc
        val wk = sc / 0.6f

        c.drawColor(th.block)

        // 1. Basemap
        if (useRaster) {
            drawRasterBasemap(c, ras!!, th, st, cx, cy, sc)
        } else if (!dragon && vecOK) {
            drawVectorBasemap(c, vec!!, th, cx, cy, sc, cs, sn, viewR, wk)
        }

        // 2. Style-specific overlays beneath route
        when (st) {
            ST_DRAGON -> drawDragonGrid(c, LocalHudBus.nightOn)
            ST_BLUEPRINT -> drawBlueprintGrid(c, cx, cy, sc, cs, sn, viewR)
            ST_RADAR -> drawRadarSweep(c, t)
            ST_COMPASS -> drawHexGrid(c)
        }

        // 3. Routes
        val route = LocalHudBus.routeData
        var split = 0f
        if (!dragon && !LocalHudBus.cruiseOn) {
            LocalHudBus.ghostData?.takeIf { it.frameId == LocalHudBus.posFrame }?.let { g ->
                drawPolylineWorld(c, g.xs, g.ys, 0f, (g.xs.size - 1).toFloat(), cx, cy, sc, cs, sn, max(3f, 5f * wk), Color.parseColor("#FF9E2C"), null, 0f)
            }
        }
        if (!LocalHudBus.cruiseOn && route != null && route.frameId == LocalHudBus.posFrame && route.xs.size >= 2) {
            split = computeRouteProgress(route, cx, cy)
            val wOut = max(6.5f, 13f * wk)
            val wIn = max(4.2f, 9f * wk)
            if (split > 0f && LocalHudBus.trailMode == 1) {
                drawPolylineWorld(c, route.xs, route.ys, 0f, split, cx, cy, sc, cs, sn, wIn * 0.8f, th.done, th.done2, wOut * 0.8f)
            }
            drawPolylineWorld(c, route.xs, route.ys, split, (route.xs.size - 1).toFloat(), cx, cy, sc, cs, sn, wIn, th.route, th.route2, wOut)
            if (!dragon && LocalHudBus.curveOn) {
                drawCurvatureRoute(c, route, split, cx, cy, sc, cs, sn, wIn)
            }
            if (!dragon) {
                drawTrafficOverlay(c, route, split, cx, cy, sc, cs, sn, wOut, wIn, th.route2)
            }
        }

        // 4. Obstacles registration for smart label placement
        obs.clear()
        addHudObstacles(dragon)

        // 5. Traffic lights & cameras & destination blip
        if (!dragon && !LocalHudBus.cleanOn && !LocalHudBus.cruiseOn && route != null && route.frameId == LocalHudBus.posFrame) {
            drawRouteLights(c, route, split, cx, cy, sc, cs, sn)
        }
        if (!dragon && !LocalHudBus.cleanOn && LocalHudBus.mapCamFrame == LocalHudBus.posFrame) {
            drawMapCams(c, cx, cy, sc, cs, sn)
        }
        if (!LocalHudBus.cruiseOn && route != null && route.frameId == LocalHudBus.posFrame && route.xs.size >= 2) {
            drawDestBlip(c, route, th, st, t, cx, cy, sc, cs, sn)
        }

        // 6. Player arrow
        drawPlayerArrow(c, CX, MAP_PY)

        // 7. Radar edge vignette (skip for Dragon, Paper, Blueprint, Pixel)
        if (st != ST_DRAGON && st != ST_PAPER && st != ST_BLUEPRINT && st != ST_PIXEL) {
            drawVignette(c)
        }

        // 8. North / Compass rose
        if (st == ST_COMPASS) {
            drawCompassRose(c, viewHdg)
        } else if (!dragon) {
            drawNorthBadge(c, viewHdg)
        }

        // 9. HUD overlays (ring, speed, speed cam, lanes, turn badge, trip line, banners)
        val hideAlerts = LocalHudBus.cleanOn || dragon
        val over = !hideAlerts && LocalHudBus.hasCam && LocalHudBus.camLimit > 0 && LocalHudBus.speedKmh > LocalHudBus.camLimit
        val isNear = LocalHudBus.navDist <= STAGE_NEAR_M
        val tp = if (ringActive) -1f else tripFraction()
        when {
            over -> drawPerimeterRing(c, 0f, 1f, 6.5f, Color.parseColor("#FF3B30"))
            ringActive && LocalHudBus.navDir != "S" -> {
                drawPerimeterRing(c, 0f, 1f, 5f, Color.parseColor("#33FFFFFF"))
                drawPerimeterRing(c, 0f, ringShown, if (isNear) 8f else 6f, if (isNear) Color.parseColor("#FF8C00") else Color.parseColor("#FFD60A"))
            }
            tp >= 0f -> {
                drawPerimeterRing(c, 0f, 1f, 4.5f, Color.parseColor("#44667788"))
                drawPerimeterRing(c, 0f, tp, 4.5f, Color.parseColor("#3DDC84"))
            }
        }

        drawMapSpeedHud(c, th, over, !hideAlerts)
        drawMapLanes(c)
        drawMapBottomHud(c, th, !hideAlerts)
        drawNavHints(c, 138f)
    }

    private fun updateRasterBitmapIfNeeded(ras: LocalHudBus.RasterMap, th: ThemeColors) {
        if (cachedRasterRef === ras && cachedTheme == LocalHudBus.themeIdx && cachedNight == LocalHudBus.nightOn && cachedBitmap != null) {
            return
        }
        val n = ras.w * ras.h
        var px = cachedPixels
        if (px == null || px.size != n) {
            px = IntArray(n)
            cachedPixels = px
        }
        val pal = IntArray(16)
        if (ras.hasPal && ras.pal565 != null) {
            for (i in 0 until 16) {
                val c = rgb565(ras.pal565[i])
                pal[i] = if (LocalHudBus.nightOn) blendColor(c, Color.BLACK, 0.43f) else c
            }
        } else {
            pal.fill(th.block)
            pal[1] = th.road
            pal[2] = th.park
            pal[3] = th.water
            pal[4] = blendColor(th.block, th.road, 0.25f)
            pal[5] = blendColor(th.block, th.road, 0.44f)
            pal[6] = pal[4]
            pal[7] = pal[5]
        }
        val src = ras.pixels
        for (i in 0 until n) {
            px[i] = pal[src[i].toInt() and 0x0F]
        }
        val bmp = cachedBitmap?.takeIf { it.width == ras.w && it.height == ras.h }
            ?: Bitmap.createBitmap(ras.w, ras.h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, ras.w, 0, 0, ras.w, ras.h)
        cachedBitmap = bmp
        cachedRasterRef = ras
        cachedTheme = LocalHudBus.themeIdx
        cachedNight = LocalHudBus.nightOn
    }

    private fun drawRasterBasemap(
        c: Canvas, ras: LocalHudBus.RasterMap, th: ThemeColors, st: Int,
        cx: Float, cy: Float, sc: Float
    ) {
        updateRasterBitmapIfNeeded(ras, th)
        val bmp = cachedBitmap ?: return
        val bx = (cx - ras.x0) / ras.mpp
        val by = (ras.y0 - cy) / ras.mpp
        val imgScale = sc * ras.mpp
        matrix.reset()
        matrix.postTranslate(-bx, -by)
        matrix.postScale(imgScale, imgScale)
        matrix.postRotate(-viewHdg)
        matrix.postTranslate(CX, MAP_PY)
        paint.isFilterBitmap = (st != ST_PIXEL)
        c.drawBitmap(bmp, matrix, paint)
        paint.isFilterBitmap = true
    }

    private fun drawVectorBasemap(
        c: Canvas, vec: LocalHudBus.VectorMap, th: ThemeColors,
        cx: Float, cy: Float, sc: Float, cs: Float, sn: Float, viewR: Float, wk: Float
    ) {
        val lx = cx - vec.ox
        val ly = cy - vec.oy
        val roadW = floatArrayOf(0f, 15f, 12f, 10f, 7f, 5f)
        for (f in vec.feats) {
            if (f.maxX < lx - viewR || f.minX > lx + viewR || f.maxY < ly - viewR || f.minY > ly + viewR) continue
            val np = f.pts.size / 2
            if (np < 2) continue
            path.reset()
            for (k in 0 until np) {
                val dx = f.pts[2 * k] - lx
                val dy = f.pts[2 * k + 1] - ly
                val sx = CX + sc * (dx * cs - dy * sn)
                val sy = MAP_PY - sc * (dx * sn + dy * cs)
                if (k == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
            }
            if (f.poly) {
                path.close()
                paint.style = Paint.Style.FILL
                paint.color = if (f.cls == MapGeo.CLS_WATER) th.water else th.park
                c.drawPath(path, paint)
            } else {
                val cls = f.cls.coerceIn(1, 5)
                strokePaint.color = th.road
                strokePaint.strokeWidth = max(2.5f, roadW[cls] * wk)
                c.drawPath(path, strokePaint)
            }
        }
    }

    private fun drawDragonGrid(c: Canvas, night: Boolean) {
        val minor = rgb565(if (night) 0x1263 else 0x25A5)
        val major = rgb565(if (night) 0x0941 else 0x1383)
        val step = 38f
        paint.style = Paint.Style.STROKE
        for (k in -7..7) {
            paint.color = if (k % 5 == 0) major else minor
            paint.strokeWidth = if (k == 0) 2f else 1.2f
            val x = CX + k * step
            val y = MAP_PY + k * step
            if (x in 0f..LOGICAL_W) c.drawLine(x, 0f, x, LOGICAL_H, paint)
            if (y in 0f..LOGICAL_H) c.drawLine(0f, y, LOGICAL_W, y, paint)
        }
    }

    private fun drawBlueprintGrid(c: Canvas, cx: Float, cy: Float, sc: Float, cs: Float, sn: Float, viewR: Float) {
        val gStep = 50f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.2f
        paint.color = rgb565(if (LocalHudBus.nightOn) 0x1A0F else 0x2AB2)
        var g = floor((cx - viewR) / gStep) * gStep
        while (g <= cx + viewR) {
            val ax = CX + sc * ((g - cx) * cs - (cy - viewR - cy) * sn)
            val ay = MAP_PY - sc * ((g - cx) * sn + (cy - viewR - cy) * cs)
            val bx = CX + sc * ((g - cx) * cs - (cy + viewR - cy) * sn)
            val by = MAP_PY - sc * ((g - cx) * sn + (cy + viewR - cy) * cs)
            c.drawLine(ax, ay, bx, by, paint)
            g += gStep
        }
        g = floor((cy - viewR) / gStep) * gStep
        while (g <= cy + viewR) {
            val ax = CX + sc * ((cx - viewR - cx) * cs - (g - cy) * sn)
            val ay = MAP_PY - sc * ((cx - viewR - cx) * sn + (g - cy) * cs)
            val bx = CX + sc * ((cx + viewR - cx) * cs - (g - cy) * sn)
            val by = MAP_PY - sc * ((cx + viewR - cx) * sn + (g - cy) * cs)
            c.drawLine(ax, ay, bx, by, paint)
            g += gStep
        }
    }

    private fun drawRadarSweep(c: Canvas, t: Long) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f
        paint.color = rgb565(0x0A44)
        for (r in intArrayOf(68, 136, 204)) {
            c.drawCircle(CX, MAP_PY, r.toFloat(), paint)
        }
        val a0 = ((t % 3200L) / 3200f) * (2f * PI.toFloat())
        val base = rgb565(0x00C1)
        val tip = rgb565(0x8FF4)
        for (k in 24 downTo 0) {
            val a = a0 - k * 0.022f
            paint.color = blendColor(base, tip, (25 - k) / 25f)
            paint.strokeWidth = if (k == 0) 2.2f else 1.3f
            c.drawLine(CX, MAP_PY, CX + sin(a) * 320f, MAP_PY - cos(a) * 320f, paint)
        }
    }

    private fun drawHexGrid(c: Canvas) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.1f
        paint.color = Color.argb(90, 62, 76, 128)
        val r = 26f
        val h = r * 1.7320508f
        var col = -1
        while (col * r * 1.5f < LOGICAL_W + r) {
            var row = -1
            while (row * h < LOGICAL_H + h) {
                val hcx = col * r * 1.5f
                val hcy = row * h + if ((col and 1) != 0) h / 2f else 0f
                if (hypot(hcx - CX, hcy - MAP_PY) < 225f) {
                    path.reset()
                    for (k in 0..5) {
                        val a = (k * PI / 3.0).toFloat()
                        val px = hcx + r * cos(a)
                        val py = hcy + r * sin(a)
                        if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    path.close()
                    c.drawPath(path, paint)
                }
                row++
            }
            col++
        }
    }

    private fun drawVignette(c: Canvas) {
        if (vignetteShader == null) {
            vignetteShader = RadialGradient(
                CX, MAP_PY, 245f,
                intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb(175, 0, 0, 0)),
                floatArrayOf(0f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        paint.style = Paint.Style.FILL
        paint.shader = vignetteShader
        c.drawRect(0f, 0f, LOGICAL_W, LOGICAL_H, paint)
        paint.shader = null
    }

    // ================= Route & Traffic =================

    private fun computeRouteProgress(route: LocalHudBus.RouteData, cx: Float, cy: Float): Float {
        var best = Float.MAX_VALUE
        var bestU = 0f
        for (i in 0 until route.xs.size - 1) {
            val ax = route.xs[i]; val ay = route.ys[i]
            val vx = route.xs[i + 1] - ax; val vy = route.ys[i + 1] - ay
            val l2 = vx * vx + vy * vy
            val t = if (l2 > 0f) (((cx - ax) * vx + (cy - ay) * vy) / l2).coerceIn(0f, 1f) else 0f
            val dx = ax + vx * t - cx; val dy = ay + vy * t - cy
            val d2 = dx * dx + dy * dy
            if (d2 < best) { best = d2; bestU = i + t }
        }
        return bestU
    }

    private fun drawPolylineWorld(
        c: Canvas, xs: FloatArray, ys: FloatArray, fromU: Float, toU: Float,
        cx: Float, cy: Float, sc: Float, cs: Float, sn: Float,
        wIn: Float, colIn: Int, colOut: Int?, wOut: Float
    ) {
        if (toU <= fromU || xs.size < 2) return
        val i0 = floor(fromU).toInt().coerceIn(0, xs.size - 2)
        val i1 = min(xs.size - 1, kotlin.math.ceil(toU).toInt())
        path.reset()
        var started = false
        for (i in i0..i1) {
            val u = when (i) {
                i0 -> fromU
                i1 -> toU
                else -> i.toFloat()
            }
            val k = floor(u).toInt().coerceIn(0, xs.size - 2)
            val f = u - k
            val wx = xs[k] + (xs[k + 1] - xs[k]) * f
            val wy = ys[k] + (ys[k + 1] - ys[k]) * f
            val sx = CX + sc * ((wx - cx) * cs - (wy - cy) * sn)
            val sy = MAP_PY - sc * ((wx - cx) * sn + (wy - cy) * cs)
            if (!started) { path.moveTo(sx, sy); started = true } else path.lineTo(sx, sy)
        }
        if (!started) return
        if (colOut != null && wOut > 0f) {
            strokePaint.color = colOut
            strokePaint.strokeWidth = wOut
            c.drawPath(path, strokePaint)
        }
        strokePaint.color = colIn
        strokePaint.strokeWidth = wIn
        c.drawPath(path, strokePaint)
    }

    private fun drawCurvatureRoute(
        c: Canvas, route: LocalHudBus.RouteData, fromU: Float,
        cx: Float, cy: Float, sc: Float, cs: Float, sn: Float, wIn: Float
    ) {
        val i0 = floor(fromU).toInt().coerceIn(0, route.xs.size - 2)
        strokePaint.strokeWidth = wIn * 0.85f
        for (i in i0 until route.xs.size - 1) {
            val deg = max(route.curv[i], route.curv[i + 1])
            strokePaint.color = when {
                deg >= 45f -> Color.parseColor("#FF3B30")
                deg >= 20f -> Color.parseColor("#FFD60A")
                else -> Color.parseColor("#34C759")
            }
            val ax = CX + sc * ((route.xs[i] - cx) * cs - (route.ys[i] - cy) * sn)
            val ay = MAP_PY - sc * ((route.xs[i] - cx) * sn + (route.ys[i] - cy) * cs)
            val bx = CX + sc * ((route.xs[i + 1] - cx) * cs - (route.ys[i + 1] - cy) * sn)
            val by = MAP_PY - sc * ((route.xs[i + 1] - cx) * sn + (route.ys[i + 1] - cy) * cs)
            c.drawLine(ax, ay, bx, by, strokePaint)
        }
    }

    private fun routeUAt(cum: FloatArray, m: Float): Float {
        if (m <= 0f || cum.size < 2) return 0f
        if (m >= cum.last()) return (cum.size - 1).toFloat()
        var lo = 0; var hi = cum.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (cum[mid] <= m) lo = mid else hi = mid
        }
        val seg = cum[hi] - cum[lo]
        return lo + if (seg > 0f) (m - cum[lo]) / seg else 0f
    }

    private fun drawTrafficOverlay(
        c: Canvas, route: LocalHudBus.RouteData, fromU: Float,
        cx: Float, cy: Float, sc: Float, cs: Float, sn: Float,
        wOut: Float, wIn: Float, outline: Int
    ) {
        for (seg in LocalHudBus.trafficSegs) {
            val a = max(routeUAt(route.cum, seg.startM), fromU)
            val b = routeUAt(route.cum, seg.endM)
            if (b <= a) continue
            val col = when {
                seg.status >= 4 -> Color.parseColor("#8B0000")
                seg.status == 3 -> Color.parseColor("#EA1E26")
                else -> Color.parseColor("#FFB400")
            }
            drawPolylineWorld(c, route.xs, route.ys, a, b, cx, cy, sc, cs, sn, wIn, col, outline, wOut)
        }
    }

    // ================= Map Icons & Markers =================

    private fun drawRouteLights(
        c: Canvas, route: LocalHudBus.RouteData, split: Float,
        cx: Float, cy: Float, sc: Float, cs: Float, sn: Float
    ) {
        var first = true
        for (l in route.lights) {
            if (l.u <= split + 0.02f) continue
            val sx = CX + sc * ((l.x - cx) * cs - (l.y - cy) * sn)
            val sy = MAP_PY - sc * ((l.x - cx) * sn + (l.y - cy) * cs)
            if (sx !in 20f..LOGICAL_W - 20f || sy !in 110f..365f) continue
            drawTrafficLightIcon(c, sx, sy - 14f, 26f)
            obs.add(RectF(sx - 9f, sy - 29f, sx + 9f, sy))
            if (first && LocalHudBus.lightDist >= 0) {
                first = false
                val t = "${LocalHudBus.lightDist}m"
                drawOutlinedText(c, t, sx + 30f, sy - 10f, 13f, Color.WHITE, outlineW = 3f)
                obs.add(RectF(sx + 10f, sy - 24f, sx + 52f, sy - 4f))
            } else {
                first = false
            }
        }
    }

    private fun drawTrafficLightIcon(c: Canvas, cx: Float, cy: Float, h: Float) {
        val w = h * 0.46f
        val r = h * 0.13f
        paint.style = Paint.Style.FILL
        paint.color = Color.BLACK
        c.drawRoundRect(cx - w / 2f - 1.5f, cy - h / 2f - 1.5f, cx + w / 2f + 1.5f, cy + h / 2f + 1.5f, w * 0.4f, w * 0.4f, paint)
        paint.color = Color.parseColor("#242428")
        c.drawRoundRect(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f, w * 0.35f, w * 0.35f, paint)
        paint.color = Color.parseColor("#FF3B30"); c.drawCircle(cx, cy - h * 0.28f, r, paint)
        paint.color = Color.parseColor("#FFCC00"); c.drawCircle(cx, cy, r, paint)
        paint.color = Color.parseColor("#34C759"); c.drawCircle(cx, cy + h * 0.28f, r, paint)
    }

    private fun drawMapCams(c: Canvas, cx: Float, cy: Float, sc: Float, cs: Float, sn: Float) {
        for (cam in LocalHudBus.mapCams) {
            val sx = CX + sc * ((cam.x - cx) * cs - (cam.y - cy) * sn)
            val sy = MAP_PY - sc * ((cam.x - cx) * sn + (cam.y - cy) * cs)
            if (sy > MAP_PY + 14f || sx !in 20f..LOGICAL_W - 20f || sy < 95f) continue

            val isSafety = cam.icon >= 16
            // Dot on road
            paint.style = Paint.Style.FILL
            paint.color = Color.BLACK
            c.drawCircle(sx, sy, 6f, paint)
            paint.color = if (isSafety) Color.parseColor("#FFD60A") else Color.parseColor("#3B82F6")
            c.drawCircle(sx, sy, 4f, paint)

            // Badge placed beside road dot avoiding obstacles
            val bx = findFreeSpot(sx + 24f, sy - 6f, sx - 24f, sy - 6f)
            paint.color = Color.argb(180, 255, 255, 255)
            strokePaint.color = Color.argb(180, 255, 255, 255)
            strokePaint.strokeWidth = 1.5f
            c.drawLine(sx, sy, bx, sy - 6f, strokePaint)

            if (cam.spd > 0) {
                paint.color = Color.BLACK; c.drawCircle(bx, sy - 6f, 15f, paint)
                paint.color = Color.parseColor("#EA1E26"); c.drawCircle(bx, sy - 6f, 13.5f, paint)
                paint.color = Color.WHITE; c.drawCircle(bx, sy - 6f, 9.5f, paint)
                drawCenteredText(c, "${cam.spd}", bx, sy - 1.5f, if (cam.spd >= 100) 10f else 12f, Color.BLACK)
            } else {
                paint.color = Color.BLACK; c.drawCircle(bx, sy - 6f, 14f, paint)
                paint.color = if (isSafety) Color.parseColor("#FFB547") else Color.parseColor("#2563EB")
                c.drawCircle(bx, sy - 6f, 12f, paint)
                drawCenteredText(c, if (isSafety) "!" else "C", bx, sy - 1.5f, 13f, if (isSafety) Color.BLACK else Color.WHITE)
            }
            obs.add(RectF(bx - 16f, sy - 22f, bx + 16f, sy + 10f))
        }
    }

    private fun findFreeSpot(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val r1 = RectF(x1 - 16f, y1 - 16f, x1 + 16f, y1 + 16f)
        if (obs.none { RectF.intersects(it, r1) } && x1 < LOGICAL_W - 22f) return x1
        val r2 = RectF(x2 - 16f, y2 - 16f, x2 + 16f, y2 + 16f)
        if (obs.none { RectF.intersects(it, r2) } && x2 > 22f) return x2
        return x1.coerceIn(22f, LOGICAL_W - 22f)
    }

    private fun drawDestBlip(
        c: Canvas, route: LocalHudBus.RouteData, th: ThemeColors, st: Int, t: Long,
        cx: Float, cy: Float, sc: Float, cs: Float, sn: Float
    ) {
        val tx = route.xs.last(); val ty = route.ys.last()
        var px = CX + sc * ((tx - cx) * cs - (ty - cy) * sn)
        var py = MAP_PY - sc * ((tx - cx) * sn + (ty - cy) * cs)
        val ex = px - CX; val ey = py - MAP_PY
        val er = hypot(ex, ey)
        val rMax = if (st == ST_DRAGON) 172f else 182f
        val outside = er > rMax
        if (outside && er > 0f) {
            px = CX + ex / er * rMax
            py = MAP_PY + ey / er * rMax
        }
        py = py.coerceIn(106f, 366f)

        when (st) {
            ST_DRAGON -> drawDragonBall(c, px, py)
            ST_COMPASS -> drawCompassBlip(c, px, py, outside, t)
            else -> {
                paint.style = Paint.Style.FILL
                paint.color = Color.BLACK; c.drawCircle(px, py, if (outside) 9f else 11f, paint)
                paint.color = th.blip; c.drawCircle(px, py, if (outside) 7f else 9f, paint)
                if (!outside) { paint.color = Color.BLACK; c.drawCircle(px, py, 3f, paint) }
            }
        }
        obs.add(RectF(px - 18f, py - 18f, px + 18f, py + 18f))
    }

    private fun drawDragonBall(c: Canvas, x: Float, y: Float) {
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#0D260D"); c.drawCircle(x, y, 20f, paint)
        paint.color = Color.parseColor("#C86400"); c.drawCircle(x, y, 18f, paint)
        paint.color = Color.parseColor("#FF8C00"); c.drawCircle(x, y, 16f, paint)
        paint.color = Color.parseColor("#FFB838"); c.drawCircle(x - 1f, y - 2f, 14f, paint)
        paint.color = Color.parseColor("#FFE89E"); c.drawCircle(x - 6f, y - 8f, 3f, paint)
        paint.color = Color.parseColor("#D81808")
        for (row in 0..1) for (col in 0..1) {
            drawStar5(c, x - 5.5f + col * 11f, y - 4.5f + row * 10f, 4.4f)
        }
    }

    private fun drawStar5(c: Canvas, cx: Float, cy: Float, radius: Float) {
        path.reset()
        for (i in 0 until 10) {
            val a = (-PI / 2.0 + i * PI / 5.0).toFloat()
            val r = if (i % 2 == 0) radius else radius * 0.43f
            val px = cx + cos(a) * r
            val py = cy + sin(a) * r
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        c.drawPath(path, paint)
    }

    private fun drawCompassBlip(c: Canvas, px: Float, py: Float, outside: Boolean, t: Long) {
        if (!outside) {
            val ph = (t % 1400L) / 1400f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            for (k in 0..1) {
                val f = (ph + k * 0.5f) % 1f
                paint.color = Color.argb(((1f - f) * 220).roundToInt(), 255, 180, 0)
                c.drawCircle(px, py, 12f + f * 20f, paint)
            }
        }
        val s = if (outside) 8f else 11f
        path.reset()
        path.moveTo(px, py - s); path.lineTo(px + s, py); path.lineTo(px, py + s); path.lineTo(px - s, py); path.close()
        paint.style = Paint.Style.FILL
        paint.color = Color.BLACK; c.drawCircle(px, py, s + 2f, paint)
        paint.color = Color.parseColor("#FFB400"); c.drawPath(path, paint)
    }

    private fun drawPlayerArrow(c: Canvas, x: Float, y: Float) {
        path.reset()
        path.moveTo(x, y - 14f)
        path.lineTo(x + 11f, y + 11f)
        path.lineTo(x, y + 5f)
        path.lineTo(x - 11f, y + 11f)
        path.close()
        paint.style = Paint.Style.FILL
        paint.color = Color.BLACK
        strokePaint.color = Color.BLACK
        strokePaint.strokeWidth = 4f
        c.drawPath(path, strokePaint)
        paint.color = Color.WHITE
        c.drawPath(path, paint)
    }

    private fun drawNorthBadge(c: Canvas, hdgDeg: Float) {
        val a = Math.toRadians(hdgDeg.toDouble()).toFloat()
        val nx = CX - sin(a) * 184f
        val ny = (MAP_PY - cos(a) * 184f).coerceIn(22f, LOGICAL_H - 22f)
        paint.style = Paint.Style.FILL
        paint.color = Color.BLACK; c.drawCircle(nx, ny, 13f, paint)
        paint.color = Color.parseColor("#2A2A34"); c.drawCircle(nx, ny, 11f, paint)
        drawCenteredText(c, "N", nx, ny + 4.5f, 13f, Color.WHITE)
    }

    private fun drawCompassRose(c: Canvas, hdgDeg: Float) {
        paint.style = Paint.Style.STROKE
        for (k in 0 until 72) {
            val a = ((k * 5f - hdgDeg) * PI / 180.0).toFloat()
            val major = k % 18 == 0
            val r0 = 194f
            val r1 = if (major) 178f else if (k % 2 == 0) 185f else 189f
            paint.color = if (major) Color.parseColor("#FFB400") else Color.parseColor("#7A6844")
            paint.strokeWidth = if (major) 2.2f else 1.2f
            c.drawLine(CX + sin(a) * r0, MAP_PY - cos(a) * r0, CX + sin(a) * r1, MAP_PY - cos(a) * r1, paint)
        }
        val labels = arrayOf("N", "E", "S", "W")
        for (k in 0 until 4) {
            val a = ((k * 90f - hdgDeg) * PI / 180.0).toFloat()
            val x = CX + sin(a) * 164f
            val y = MAP_PY - cos(a) * 164f
            drawOutlinedText(c, labels[k], x, y + 5f, 15f, if (k == 0) Color.parseColor("#FFB400") else Color.parseColor("#B89F6D"), outlineW = 3f)
        }
    }

    // ================= HUD & Big Arrow =================

    private fun addHudObstacles(dragon: Boolean) {
        obs.add(RectF(CX - 16f, MAP_PY - 20f, CX + 16f, MAP_PY + 18f))
        if (LocalHudBus.speedKmh >= 0) {
            val sx = if (LocalHudBus.hasCam && !dragon) CX - 44f else CX
            obs.add(RectF(sx - 64f, 24f, sx + 64f, 92f))
            if (LocalHudBus.hasCam && !dragon) obs.add(RectF(CX + 18f, 24f, CX + 90f, 102f))
        }
        obs.add(RectF(0f, 368f, LOGICAL_W, LOGICAL_H))
    }

    private fun drawMapSpeedHud(c: Canvas, th: ThemeColors, over: Boolean, showCam: Boolean) {
        val spd = LocalHudBus.speedKmh
        if (spd < 0) return
        val hasC = showCam && LocalHudBus.hasCam && LocalHudBus.camLimit > 0
        val sx = if (hasC) CX - 42f else CX
        drawOutlinedText(c, "$spd", sx, 68f, 44f, if (over) Color.parseColor("#FF3B30") else th.hud, outlineW = 6f)
        drawOutlinedText(c, "km/h", sx, 86f, 12f, if (over) Color.parseColor("#FF8080") else th.hud, outlineW = 3f)
        if (hasC) {
            val bx = CX + 54f; val by = 56f
            paint.style = Paint.Style.FILL
            paint.color = Color.BLACK; c.drawCircle(bx, by, 26f, paint)
            paint.color = Color.parseColor("#EA1E26"); c.drawCircle(bx, by, 24f, paint)
            paint.color = Color.WHITE; c.drawCircle(bx, by, 18f, paint)
            val lim = "${LocalHudBus.camLimit}"
            drawCenteredText(c, lim, bx, by + 6.5f, if (lim.length >= 3) 15f else 19f, Color.BLACK)
            drawOutlinedText(c, formatDistShort(LocalHudBus.camDist), bx, by + 37f, 13f, if (over) Color.parseColor("#FF8080") else Color.WHITE, outlineW = 3.5f)
        }
    }

    private fun drawMapLanes(c: Canvas) {
        val lanes = LocalHudBus.lanes
        if (lanes.size < 2 || LocalHudBus.navDir == "S" || LocalHudBus.navDist > MAP_NEAR_M) return
        val count = lanes.size / 2
        val y = if (LocalHudBus.hasCam) 114f else 98f
        val laneW = min(30f, 220f / count)
        val totalW = laneW * count
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(175, 16, 12, 24)
        c.drawRoundRect(CX - totalW / 2f - 10f, y - 4f, CX + totalW / 2f + 10f, y + 32f, 12f, 12f, paint)
        drawLanesAt(c, lanes, CX, y, laneW, 28f)
    }

    private fun drawMapBottomHud(c: Canvas, th: ThemeColors, showTrip: Boolean) {
        if (LocalHudBus.cruiseOn) {
            drawOutlinedText(c, "CRUISE", CX, 444f, 22f, Color.parseColor("#43E1F0"), outlineW = 4f)
            return
        }
        val isS = LocalHudBus.navDir == "S"
        val far = !isS && LocalHudBus.navDist > STAGE_FAR_M
        val nearJ = !isS && LocalHudBus.navDist <= MAP_NEAR_M
        val veryNear = !isS && LocalHudBus.navDist <= STAGE_NEAR_M
        val col = if (veryNear) Color.parseColor("#FF8C00") else Color.WHITE
        val dt = formatDistShort(LocalHudBus.navDist)
        val arrowDir = if (isS || far) "S" else LocalHudBus.navDir

        val hasTrip = showTrip && LocalHudBus.tripOn
        val centerY = if (!nearJ && hasTrip) 402f else 422f
        val arrowSize = if (nearJ) 68f else 54f
        drawTurnArrow(c, arrowDir, LocalHudBus.navAngle, CX - 64f, centerY, arrowSize, col, halo = true)
        drawOutlinedText(c, dt, CX + 34f, centerY + 14f, if (nearJ) 42f else 34f, col, outlineW = 6f)

        val road = NaviBridge.uiNextRoad.ifBlank { NaviBridge.uiCurRoad }
        if (road.isNotBlank() && !nearJ) {
            drawOutlinedText(c, road.take(16), CX, centerY - 38f, 14f, Color.parseColor("#E6E0F0"), outlineW = 3.5f)
        }
        if (hasTrip) {
            drawTripLine(c, th, 466f)
        }
    }

    private fun drawTripLine(c: Canvas, th: ThemeColors, y: Float) {
        val eta = "%02d:%02d".format((LocalHudBus.tripEta / 100) % 24, LocalHudBus.tripEta % 100)
        val dist = formatDistShort(LocalHudBus.tripRemainM)
        val text = buildString {
            append("$eta  ·  $dist")
            if (LocalHudBus.tripLights > 0) append("  ·  红绿灯 ${LocalHudBus.tripLights}")
        }
        textPaint.textSize = 14f
        val tw = textPaint.measureText(text)
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(185, 18, 14, 28)
        c.drawRoundRect(CX - tw / 2f - 14f, y - 16f, CX + tw / 2f + 14f, y + 8f, 12f, 12f, paint)
        drawCenteredText(c, text, CX, y, 14f, th.hud)
    }

    private fun drawBigArrowFrame(c: Canvas) {
        c.drawColor(Color.BLACK)
        val isS = LocalHudBus.navDir == "S"
        val isFar = !isS && LocalHudBus.navDist > STAGE_FAR_M
        val isNear = !isS && LocalHudBus.navDist <= STAGE_NEAR_M
        val lanes = LocalHudBus.lanes
        val hasLanes = lanes.size >= 2
        val over = LocalHudBus.hasCam && LocalHudBus.camLimit > 0 && LocalHudBus.speedKmh > LocalHudBus.camLimit

        val tp = if (ringActive) -1f else tripFraction()
        when {
            over -> drawPerimeterRing(c, 0f, 1f, 6.5f, Color.parseColor("#FF3B30"))
            ringActive && !isS -> {
                drawPerimeterRing(c, 0f, 1f, 5f, Color.parseColor("#33FFFFFF"))
                drawPerimeterRing(c, 0f, ringShown, if (isNear) 8f else 6f, if (isNear) Color.parseColor("#FF8C00") else Color.parseColor("#FFD60A"))
            }
            tp >= 0f -> {
                drawPerimeterRing(c, 0f, 1f, 4.5f, Color.parseColor("#44667788"))
                drawPerimeterRing(c, 0f, tp, 4.5f, Color.parseColor("#3DDC84"))
            }
        }

        drawSpeedBlock(c, over, bigMode = true)

        val arrowCy = if (hasLanes) 198f else 212f
        val arrowSize = if (isFar) 105f else if (hasLanes) 136f else 160f
        if (isFar) {
            // Far stage: straight arrow + gray preview
            drawTurnArrow(c, "S", null, CX - 26f, arrowCy, arrowSize, Color.WHITE, halo = false)
            drawTurnArrow(c, LocalHudBus.navDir, LocalHudBus.navAngle, CX + 44f, arrowCy - 18f, 62f, Color.parseColor("#888896"), halo = false)
        } else {
            val col = if (isNear) Color.parseColor("#FF8C00") else Color.WHITE
            drawTurnArrow(c, LocalHudBus.navDir, LocalHudBus.navAngle, CX, arrowCy, arrowSize, col, halo = false)
        }

        if (hasLanes) {
            drawLanesAt(c, lanes, CX, 286f, min(32f, 240f / (lanes.size / 2)), 30f)
        }

        val distY = if (hasLanes) 365f else 356f
        drawCenteredText(c, formatDistShort(LocalHudBus.navDist), CX, distY, if (hasLanes) 48f else 56f, Color.WHITE)

        val road = NaviBridge.uiNextRoad.ifBlank { NaviBridge.uiCurRoad }
        if (road.isNotBlank()) {
            drawCenteredText(c, road.take(18), CX, 415f, 20f, Color.parseColor("#DCD6E8"))
        }
        if (LocalHudBus.tripOn) {
            drawTripLine(c, currentTheme(), 462f)
        }
        drawNavHints(c, 130f)
    }

    private fun drawSpeedBlock(c: Canvas, over: Boolean, bigMode: Boolean) {
        val spd = LocalHudBus.speedKmh
        if (spd < 0) return
        val hasC = LocalHudBus.hasCam && LocalHudBus.camLimit > 0
        val sx = if (hasC) CX - 42f else CX
        drawCenteredText(c, "$spd", sx, 68f, 44f, if (over) Color.parseColor("#FF3B30") else Color.parseColor("#43E1F0"))
        drawCenteredText(c, "km/h", sx, 86f, 12f, if (over) Color.parseColor("#FF8080") else Color.parseColor("#A79DB6"))
        if (hasC) {
            val bx = CX + 54f; val by = 56f
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#EA1E26"); c.drawCircle(bx, by, 24f, paint)
            paint.color = Color.WHITE; c.drawCircle(bx, by, 18f, paint)
            drawCenteredText(c, "${LocalHudBus.camLimit}", bx, by + 6.5f, 18f, Color.BLACK)
            drawCenteredText(c, formatDistShort(LocalHudBus.camDist), bx, by + 37f, 13f, if (over) Color.parseColor("#FF8080") else Color.WHITE)
        }
    }

    private fun drawNavHints(c: Canvas, bannerY: Float) {
        val t = SystemClock.elapsedRealtime()
        if (LocalHudBus.rerouteAt > 0 && t - LocalHudBus.rerouteAt < 20_000L) {
            val dots = "...".substring(0, 1 + ((t / 400L) % 3).toInt())
            drawBanner(c, "REROUTING$dots", bannerY, Color.parseColor("#FF8C00"))
        } else if (LocalHudBus.fasterAt > 0 && t - LocalHudBus.fasterAt < 30_000L) {
            drawBanner(c, "FASTER ROUTE -${LocalHudBus.fasterMin}min", bannerY, Color.parseColor("#3DDC84"))
        }
        if (LocalHudBus.gpsWeak) {
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#332E3D"); c.drawCircle(44f, 134f, 18f, paint)
            drawCenteredText(c, "GPS", 44f, 138f, 10f, Color.parseColor("#FF8C00"))
            strokePaint.color = Color.parseColor("#FF3B30"); strokePaint.strokeWidth = 2.5f
            c.drawLine(32f, 144f, 56f, 124f, strokePaint)
        }
    }

    private fun drawHoldMenuRing(c: Canvas) {
        val p = holdProgress.coerceIn(0f, 1f)
        val r = 146f
        val bgR = 164f
        val cyRing = CY + 8f
        // Backdrop disc so the large ring stands out over any map/HUD background
        paint.style = Paint.Style.FILL
        paint.color = Color.argb((215 * min(1f, p * 4f)).roundToInt(), 14, 10, 22)
        c.drawCircle(CX, cyRing, bgR, paint)

        // Track ring
        strokePaint.color = Color.argb(80, 255, 255, 255)
        strokePaint.strokeWidth = 15f
        c.drawCircle(CX, cyRing, r, strokePaint)

        // Progress arc from 12 o'clock clockwise
        val arcCol = when {
            !holdHolding -> Color.parseColor("#FFB547")
            p >= 0.8f -> Color.parseColor("#FF4FB4")
            else -> Color.parseColor("#43E1F0")
        }
        // Subtle outer glow around active progress arc
        strokePaint.color = Color.argb(65, Color.red(arcCol), Color.green(arcCol), Color.blue(arcCol))
        strokePaint.strokeWidth = 25f
        val arcRect = RectF(CX - r, cyRing - r, CX + r, cyRing + r)
        c.drawArc(arcRect, -90f, 360f * p, false, strokePaint)

        strokePaint.color = arcCol
        strokePaint.strokeWidth = 15f
        c.drawArc(arcRect, -90f, 360f * p, false, strokePaint)

        // Bright head dot at arc tip so progress is unmistakable around the fingertip
        if (p > 0.01f) {
            val headRad = Math.toRadians((-90f + 360f * p).toDouble())
            val hx = (CX + r * cos(headRad)).toFloat()
            val hy = (cyRing + r * sin(headRad)).toFloat()
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            c.drawCircle(hx, hy, 9.5f, paint)
        }

        val remainSec = ((1f - p) * 3.0f).coerceAtLeast(0f)
        val mainText = if (holdHolding) "%.1fs".format(remainSec) else "已松开"
        drawCenteredText(c, mainText, CX, cyRing + 4f, 32f, Color.WHITE)
        val subText = if (holdHolding) "长按打开菜单" else "回退取消"
        drawCenteredText(c, subText, CX, cyRing + 34f, 14f, Color.parseColor("#C8C0DA"))
    }

    private fun drawBanner(c: Canvas, text: String, y: Float, color: Int) {
        textPaint.textSize = 15f
        val tw = textPaint.measureText(text)
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(190, 16, 12, 24)
        c.drawRoundRect(CX - tw / 2f - 16f, y - 16f, CX + tw / 2f + 16f, y + 10f, 13f, 13f, paint)
        drawCenteredText(c, text, CX, y + 1f, 15f, color)
    }

    private fun drawArriveFx(c: Canvas, sec: Float, waypoint: Boolean) {
        c.drawColor(Color.parseColor("#0A0612"))
        val ringR = (sec * 160f) % 240f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4f
        paint.color = Color.argb(((1f - ringR / 240f) * 200).roundToInt(), 255, 79, 180)
        c.drawCircle(CX, CY - 30f, ringR, paint)
        drawOutlinedText(c, if (waypoint) "WAYPOINT" else "ARRIVED", CX, CY - 20f, 40f, Color.parseColor("#FF4FB4"), outlineW = 5f)
        if (!waypoint && LocalHudBus.arriveMeters > 0) {
            val km = "%.1f km".format(LocalHudBus.arriveMeters / 1000f)
            drawCenteredText(c, "$km · ${LocalHudBus.arriveMin}分钟 · 极速 ${LocalHudBus.arriveMaxKmh} km/h", CX, CY + 36f, 16f, Color.parseColor("#43E1F0"))
        }
        drawCenteredText(c, "轻点屏幕返回", CX, LOGICAL_H - 44f, 13f, Color.parseColor("#A79DB6"))
    }

    // ================= Shared Vector Primitives =================

    private fun updateRingTarget() {
        val hasRing = LocalHudBus.inNav && !LocalHudBus.cruiseOn && LocalHudBus.navDir != "S" && LocalHudBus.navDist <= STAGE_FAR_M
        val target = if (hasRing) ((STAGE_FAR_M - LocalHudBus.navDist).toFloat() / STAGE_FAR_M).coerceIn(0f, 1f) else 0f
        if (LocalHudBus.navDir != ringDir || !ringActive || !hasRing) ringShown = target
        ringTarget = target
        ringActive = hasRing
        ringDir = LocalHudBus.navDir
    }

    private fun tripFraction(): Float {
        if (!LocalHudBus.progressOn || !LocalHudBus.tripOn) return -1f
        val total = (LocalHudBus.tripDoneM + LocalHudBus.tripRemainM).coerceAtLeast(LocalHudBus.tripMaxM)
        if (total <= 0) return -1f
        return (LocalHudBus.tripDoneM.toFloat() / total).coerceIn(0f, 1f)
    }

    /** Draws a continuous progress arc along the rounded-rect perimeter starting from top-center clockwise. */
    private fun drawPerimeterRing(c: Canvas, fromFrac: Float, toFrac: Float, widthPx: Float, color: Int) {
        val f0 = fromFrac.coerceIn(0f, 1f)
        val f1 = toFrac.coerceIn(0f, 1f)
        if (f1 <= f0) return
        val inset = 5f
        val r = 34f
        perimPath.reset()
        // Start from top-center and go clockwise around the 410x502 rounded rect
        perimPath.moveTo(CX, inset)
        perimPath.lineTo(LOGICAL_W - inset - r, inset)
        perimPath.arcTo(LOGICAL_W - inset - 2 * r, inset, LOGICAL_W - inset, inset + 2 * r, -90f, 90f, false)
        perimPath.lineTo(LOGICAL_W - inset, LOGICAL_H - inset - r)
        perimPath.arcTo(LOGICAL_W - inset - 2 * r, LOGICAL_H - inset - 2 * r, LOGICAL_W - inset, LOGICAL_H - inset, 0f, 90f, false)
        perimPath.lineTo(inset + r, LOGICAL_H - inset)
        perimPath.arcTo(inset, LOGICAL_H - inset - 2 * r, inset + 2 * r, LOGICAL_H - inset, 90f, 90f, false)
        perimPath.lineTo(inset, inset + r)
        perimPath.arcTo(inset, inset, inset + 2 * r, inset + 2 * r, 180f, 90f, false)
        perimPath.close()

        perimMeasure.setPath(perimPath, false)
        val total = perimMeasure.length
        segPath.reset()
        perimMeasure.getSegment(total * f0, total * f1, segPath, true)
        strokePaint.color = color
        strokePaint.strokeWidth = widthPx
        c.drawPath(segPath, strokePaint)
    }

    private fun drawTurnArrow(
        c: Canvas, dir: String, angle: Int?,
        cx: Float, cy: Float, size: Float, color: Int, halo: Boolean
    ) {
        val pts = ArrayList<FloatArray>()
        var hx = 0f; var hy = 0f; var hdx = 0f; var hdy = -1f
        var ring = false
        when (dir) {
            "A" -> ring = true
            "U" -> {
                pts += floatArrayOf(0.64f, 0.95f); pts += floatArrayOf(0.64f, 0.42f)
                for (i in 1..10) {
                    val a = PI * i / 10.0
                    pts += floatArrayOf((0.49f + 0.15f * cos(a)).toFloat(), (0.42f - 0.15f * sin(a)).toFloat())
                }
                pts += floatArrayOf(0.34f, 0.58f)
                hx = 0.34f; hy = 0.58f; hdx = 0f; hdy = 1f
            }
            "L", "R", "SL", "SR" -> {
                val def = when (dir) { "L" -> -90; "R" -> 90; "SL" -> -45; else -> 45 }
                val a = Math.toRadians((angle ?: def).toDouble())
                val dx = sin(a).toFloat(); val dy = -cos(a).toFloat()
                val sharp = max(0f, (abs(Math.toDegrees(a)).toFloat() - 90f) / 60f)
                val jx = 0.5f; val jy = 0.55f - 0.3f * sharp
                val len = 0.32f + 0.08f * sharp
                pts += floatArrayOf(jx, jy + 0.43f + 0.1f * sharp); pts += floatArrayOf(jx, jy)
                hx = jx + dx * len; hy = jy + dy * len; hdx = dx; hdy = dy
                pts += floatArrayOf(hx, hy)
            }
            else -> {
                pts += floatArrayOf(0.5f, 0.95f); pts += floatArrayOf(0.5f, 0.3f)
                hx = 0.5f; hy = 0.3f; hdx = 0f; hdy = -1f
            }
        }
        val hl = 0.2f; val hw = 0.19f
        val nx = -hdy; val ny = hdx
        val tip = floatArrayOf(hx + hdx * hl, hy + hdy * hl)
        val b1 = floatArrayOf(hx + nx * hw, hy + ny * hw)
        val b2 = floatArrayOf(hx - nx * hw, hy - ny * hw)

        var x0 = 9f; var y0 = 9f; var x1 = -9f; var y1 = -9f
        val all = if (ring) listOf(floatArrayOf(0.15f, 0.1f), floatArrayOf(0.85f, 0.9f)) else pts + listOf(tip, b1, b2)
        for (p in all) { x0 = min(x0, p[0]); x1 = max(x1, p[0]); y0 = min(y0, p[1]); y1 = max(y1, p[1]) }
        val sw = 0.13f
        val k = 0.86f * size / max(x1 - x0 + sw, y1 - y0 + sw)
        val ox = cx - (x1 + x0) * k / 2f
        val oy = cy - (y1 + y0) * k / 2f
        fun X(v: Float) = ox + v * k
        fun Y(v: Float) = oy + v * k

        val passes = if (halo) 0..1 else 1..1
        for (pass in passes) {
            val col = if (pass == 0) Color.BLACK else color
            val extra = if (pass == 0) 0.08f * k else 0f
            strokePaint.color = col
            strokePaint.strokeWidth = sw * k + extra
            paint.style = Paint.Style.FILL
            paint.color = col
            if (ring) {
                c.drawCircle(X(0.5f), Y(0.5f), 0.3f * k, strokePaint)
                c.drawCircle(X(0.5f), Y(0.5f), 0.11f * k + extra / 2f, paint)
            } else {
                path.reset()
                for (i in pts.indices) {
                    val px = X(pts[i][0]); val py = Y(pts[i][1])
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                c.drawPath(path, strokePaint)
                path.reset()
                path.moveTo(X(tip[0]), Y(tip[1]))
                path.lineTo(X(b1[0]), Y(b1[1]))
                path.lineTo(X(b2[0]), Y(b2[1]))
                path.close()
                c.drawPath(path, paint)
                if (pass == 0 && extra > 0f) {
                    strokePaint.strokeWidth = extra
                    c.drawPath(path, strokePaint)
                }
            }
        }
    }

    private fun drawLanesAt(c: Canvas, lanes: IntArray, cx: Float, y: Float, laneW: Float, h: Float) {
        val count = lanes.size / 2
        val startX = cx - count * laneW / 2f
        for (i in 0 until count) {
            val bg = lanes[2 * i]
            val fr = lanes[2 * i + 1]
            val rec = fr != 255
            val code = if (rec) fr else bg
            val lx = startX + (i + 0.5f) * laneW
            val col = if (rec) Color.parseColor("#43E1F0") else Color.parseColor("#6E687A")
            val dir = when (code) {
                1, 6, 7, 13 -> "L"
                3, 8, 9, 14 -> "R"
                5, 11 -> "U"
                else -> "S"
            }
            drawTurnArrow(c, dir, null, lx, y + h / 2f, min(laneW * 0.85f, h * 0.9f), col, halo = false)
        }
    }

    private fun drawCenteredText(c: Canvas, text: String, x: Float, y: Float, size: Float, color: Int) {
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = size
        textPaint.color = color
        c.drawText(text, x, y, textPaint)
    }

    private fun drawOutlinedText(c: Canvas, text: String, x: Float, y: Float, size: Float, color: Int, outlineW: Float) {
        if (outlineW > 0f) {
            outlinePaint.textAlign = Paint.Align.CENTER
            outlinePaint.textSize = size
            outlinePaint.strokeWidth = outlineW
            outlinePaint.color = Color.BLACK
            c.drawText(text, x, y, outlinePaint)
        }
        drawCenteredText(c, text, x, y, size, color)
    }

    private fun formatDistShort(m: Int): String = when {
        m < 0 -> "--"
        m >= 10_000 -> "${m / 1000}km"
        m >= 1000 -> "%.1fkm".format(m / 1000.0)
        m >= 100 -> "${(m + 5) / 10 * 10}m"
        else -> "${m}m"
    }
}
