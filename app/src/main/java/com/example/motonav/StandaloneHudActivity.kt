package com.example.motonav

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.amap.api.navi.AMapNavi
import kotlin.math.hypot

/**
 * Standalone full-screen HUD activity replacing the ESP32 round display.
 * Supports:
 * - mode = "navi": live GPS or simulated Amap navigation
 * - mode = "cruise": aimless cruise mode
 * - mode = "demo": offline built-in 12-style simulator (works without Amap key)
 */
class StandaloneHudActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val MODE_NAVI = "navi"
        const val MODE_CRUISE = "cruise"
        const val MODE_DEMO = "demo"

        fun launch(context: Context, mode: String, emulate: Boolean = false, dest: String = "") {
            context.startActivity(
                Intent(context, StandaloneHudActivity::class.java)
                    .putExtra(EXTRA_MODE, mode)
                    .putExtra("emu", emulate)
                    .putExtra("dest", dest)
            )
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var hudView: StandaloneHudView
    private var controlsBar: HorizontalScrollView? = null
    private var styleBtn: TextView? = null
    private var modeBtn: TextView? = null
    private var nightBtn: TextView? = null
    private var pauseBtn: TextView? = null
    private var emuSpeedBtn: TextView? = null
    private var muteBtn: TextView? = null
    private lateinit var suggestCard: LinearLayout
    private lateinit var suggestText: TextView

    private var mode = MODE_NAVI
    private var emulate = false
    private var destName = ""
    private var paused = false
    private var muted = false
    private val emuSpeeds = intArrayOf(40, 60, 100, 150)
    private var emuIdx = 1
    private var navi: AMapNavi? = null
    private var exited = false
    private var lastBack = 0L

    // 3-second long-press circular progress state
    private var holding = false
    private var rollingBack = false
    private var holdProgress = 0f
    private var holdStartMs = 0L
    private var rollbackStartMs = 0L
    private var rollbackFrom = 0f
    private var downX = 0f
    private var downY = 0f
    private var navMenuDialog: AlertDialog? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(WatchViewport.wrapContext(newBase))
    }

    private fun dp(v: Int) = NavStyle.dpi(this, v)

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.navigationBarColor = Color.BLACK
        window.statusBarColor = Color.BLACK

        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }

        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_NAVI
        emulate = intent.getBooleanExtra("emu", false)
        destName = intent.getStringExtra("dest") ?: ""
        muted = getSharedPreferences("motonav", Context.MODE_PRIVATE).getBoolean("nav_muted", false)

        MapFeeder.load(this)
        Brightness.load(this)
        if (!NavService.running && mode != MODE_DEMO) NavService.start(this)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        hudView = StandaloneHudView(this)
        root.addView(hudView, FrameLayout.LayoutParams(-1, -1))

        if (mode == MODE_DEMO) buildControls()
        buildSuggestCard()
        setContentView(WatchViewport.wrapContent(this, root, controlsBar))

        setupHoldGesture()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val t = SystemClock.elapsedRealtime()
                if (t - lastBack < 2000) exitHud()
                else {
                    lastBack = t
                    Toast.makeText(this@StandaloneHudActivity, "再按一次返回退出码表", Toast.LENGTH_SHORT).show()
                }
            }
        })

        when (mode) {
            MODE_DEMO -> LocalHudBus.startDemo()
            MODE_CRUISE -> {
                val err = NaviBridge.startCruise(this)
                if (err != null) {
                    Toast.makeText(this, "巡航启动失败：$err", Toast.LENGTH_LONG).show()
                }
            }
            else -> startNavi()
        }

        refreshUi()
        handler.post(pollTick)
    }

    private fun startNavi() {
        try {
            val n = AMapNavi.getInstance(applicationContext)
            navi = n
            NaviVoice.load(this)
            NaviVoice.muted = muted
            NaviVoice.applyTo(n)
            ShareGuide.naviType = if (emulate) 2 else 1
            Refl.call(n, "setMultipleRouteNaviMode", ShareGuide.route?.isTravel != true)
            if (emulate) n.setEmulatorNaviSpeed(emuSpeeds[emuIdx])
            n.startNavi(if (emulate) 2 else 1)
        } catch (e: Exception) {
            Toast.makeText(this, "导航启动失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private val holdAnimTick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (holding) {
                val p = ((now - holdStartMs) / 3000f).coerceIn(0f, 1f)
                holdProgress = p
                hudView.setHoldState(p, holding = true)
                if (p >= 1f) {
                    holding = false
                    rollingBack = false
                    holdProgress = 0f
                    hudView.setHoldState(0f, holding = false)
                    try { hudView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) } catch (_: Throwable) {}
                    showNavMenu()
                    return
                }
                hudView.postOnAnimation(this)
            } else if (rollingBack) {
                val p = (rollbackFrom - (now - rollbackStartMs) * 0.0016f).coerceAtLeast(0f)
                holdProgress = p
                hudView.setHoldState(p, holding = false)
                if (p > 0f) {
                    hudView.postOnAnimation(this)
                } else {
                    rollingBack = false
                    holdProgress = 0f
                }
            }
        }
    }

    private fun startRollback(now: Long) {
        holding = false
        if (holdProgress <= 0.02f) {
            rollingBack = false
            holdProgress = 0f
            hudView.setHoldState(0f, holding = false)
            return
        }
        rollingBack = true
        rollbackFrom = holdProgress
        rollbackStartMs = now
        hudView.removeCallbacks(holdAnimTick)
        hudView.postOnAnimation(holdAnimTick)
    }

    private fun setupHoldGesture() {
        val slop = dp(28).toFloat()
        hudView.setOnTouchListener { _, ev ->
            val now = SystemClock.elapsedRealtime()
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (LocalHudBus.arriveAt > 0 && now - LocalHudBus.arriveAt < 7000) {
                        LocalHudBus.arriveAt = 0L
                        hudView.invalidate()
                        return@setOnTouchListener true
                    }
                    downX = ev.x
                    downY = ev.y
                    rollingBack = false
                    holding = true
                    holdStartMs = now - (holdProgress * 3000L).toLong()
                    hudView.removeCallbacks(holdAnimTick)
                    hudView.postOnAnimation(holdAnimTick)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (holding && hypot(ev.x - downX, ev.y - downY) > slop) {
                        startRollback(now)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (holding) startRollback(now)
                    true
                }
                else -> false
            }
        }
    }

    private fun showNavMenu() {
        if (isFinishing || navMenuDialog?.isShowing == true) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NavStyle.CARD_SOLID)
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }

        fun menuBtn(label: String, color: Int = NavStyle.TEXT, bgColor: Int = NavStyle.CARD2, onClick: (TextView) -> Unit): TextView {
            val tv = TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(color)
                typeface = NavStyle.BOLD
                gravity = Gravity.CENTER
                background = NavStyle.round(this@StandaloneHudActivity, bgColor, 12f, NavStyle.STROKE)
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }
            tv.setOnClickListener { onClick(tv) }
            box.addView(tv, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            return tv
        }

        lateinit var dlg: AlertDialog

        menuBtn("地图风格：${MapFeeder.themeName()}", NavStyle.CYAN) {
            dlg.dismiss()
            showStylePicker()
        }

        menuBtn("显示模式：${if (MapFeeder.enabled) "小地图" else "大箭头"}") { tv ->
            MapFeeder.setEnabled(!MapFeeder.enabled)
            tv.text = "显示模式：${if (MapFeeder.enabled) "小地图" else "大箭头"}"
            refreshUi()
        }

        fun nightLabel() = when (MapFeeder.nightMode) {
            MapFeeder.NIGHT_ON -> "夜间（固定）"
            MapFeeder.NIGHT_OFF -> "白天（固定）"
            else -> "自动（当前${if (MapFeeder.nightNow) "夜间" else "白天"}）"
        }
        menuBtn("昼夜配色：${nightLabel()}") { tv ->
            val next = when (MapFeeder.nightMode) {
                MapFeeder.NIGHT_AUTO -> MapFeeder.NIGHT_OFF
                MapFeeder.NIGHT_OFF -> MapFeeder.NIGHT_ON
                else -> MapFeeder.NIGHT_AUTO
            }
            MapFeeder.setNightMode(next)
            tv.text = "昼夜配色：${nightLabel()}"
            refreshUi()
        }

        menuBtn("弯道上色：${if (MapFeeder.curve) "开启" else "关闭"}", NavStyle.AMBER) { tv ->
            MapFeeder.setCurve(!MapFeeder.curve)
            tv.text = "弯道上色：${if (MapFeeder.curve) "开启" else "关闭"}"
        }

        menuBtn("清爽模式：${if (MapFeeder.clean) "开启" else "关闭"}") { tv ->
            MapFeeder.setClean(!MapFeeder.clean)
            tv.text = "清爽模式：${if (MapFeeder.clean) "开启" else "关闭"}"
        }

        if (mode == MODE_NAVI) {
            menuBtn("语音播报：${if (muted) "已静音" else "播报中"}") { tv ->
                toggleMute()
                tv.text = "语音播报：${if (muted) "已静音" else "播报中"}"
            }
            if (emulate) {
                menuBtn("模拟导航：${if (paused) "已暂停（点击继续）" else "运行中（点击暂停）"}", NavStyle.AMBER) { tv ->
                    togglePause()
                    tv.text = "模拟导航：${if (paused) "已暂停（点击继续）" else "运行中（点击暂停）"}"
                }
                menuBtn("模拟车速：${emuSpeeds[emuIdx]} km/h（点击切换）", NavStyle.CYAN) { tv ->
                    cycleEmuSpeed()
                    tv.text = "模拟车速：${emuSpeeds[emuIdx]} km/h（点击切换）"
                }
            }
            menuBtn("切换高德原版地图") {
                dlg.dismiss()
                startActivity(Intent(this, NavActivity::class.java).putExtra("emu", emulate).putExtra("dest", destName))
                finish()
            }
        } else if (mode == MODE_DEMO) {
            menuBtn("演示切换：${if (LocalHudBus.cruiseOn) "巡航" else "导航"}", NavStyle.CYAN) { tv ->
                LocalHudBus.onCommand(if (LocalHudBus.cruiseOn) "#z,0" else "#z,1")
                tv.text = "演示切换：${if (LocalHudBus.cruiseOn) "巡航" else "导航"}"
            }
        }

        val exitLabel = when (mode) {
            MODE_CRUISE -> "结束巡航"
            MODE_DEMO -> "退出演示"
            else -> "结束导航"
        }
        menuBtn(exitLabel, Color.WHITE, Color.parseColor("#99303A")) {
            dlg.dismiss()
            exitHud()
        }

        menuBtn("返回导航画面", NavStyle.SUB) {
            dlg.dismiss()
        }

        val scroll = ScrollView(this).apply { addView(box) }
        dlg = AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("导航菜单")
            .setView(scroll)
            .create()
        navMenuDialog = dlg
        dlg.show()
        val (bw, _) = WatchViewport.boxPixels(this)
        if (WatchViewport.isBoxed(this)) {
            dlg.window?.setLayout((bw * 0.92f).toInt(), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun buildControls() {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        fun chip(label: String, textColor: Int = Color.WHITE, bg: String = "#CC1A1424", onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(textColor)
                typeface = NavStyle.BOLD
                gravity = Gravity.CENTER
                setPadding(dp(11), dp(7), dp(11), dp(7))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bg))
                    cornerRadius = NavStyle.dp(this@StandaloneHudActivity, 14f)
                    setStroke(dp(1), NavStyle.STROKE)
                }
                setOnClickListener { onClick() }
                row.addView(this, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
            }
        }

        if (mode == MODE_DEMO) {
            styleBtn = chip("风格") { showStylePicker() }
            modeBtn = chip("小地图", NavStyle.CYAN) {
                MapFeeder.setEnabled(!MapFeeder.enabled)
                refreshUi()
            }
            nightBtn = chip("日/夜") {
                val next = if (MapFeeder.nightNow) MapFeeder.NIGHT_OFF else MapFeeder.NIGHT_ON
                MapFeeder.setNightMode(next)
                refreshUi()
            }
            chip("弯道", NavStyle.AMBER) {
                MapFeeder.setCurve(!MapFeeder.curve)
                Toast.makeText(this, if (MapFeeder.curve) "弯道上色：开" else "弯道上色：关", Toast.LENGTH_SHORT).show()
            }
            chip("清爽") {
                MapFeeder.setClean(!MapFeeder.clean)
                Toast.makeText(this, if (MapFeeder.clean) "清爽模式：开" else "清爽模式：关", Toast.LENGTH_SHORT).show()
            }
            chip("巡航/导航", NavStyle.CYAN) {
                LocalHudBus.onCommand(if (LocalHudBus.cruiseOn) "#z,0" else "#z,1")
                refreshUi()
            }
        }
        if (mode == MODE_NAVI) {
            muteBtn = chip("播报") { toggleMute() }
            if (emulate) {
                pauseBtn = chip("暂停", NavStyle.AMBER) { togglePause() }
                emuSpeedBtn = chip("${emuSpeeds[emuIdx]}km", NavStyle.CYAN) { cycleEmuSpeed() }
            }
            chip("高德原图") {
                startActivity(Intent(this, NavActivity::class.java).putExtra("emu", emulate).putExtra("dest", destName))
                finish()
            }
        }
        val exitChip = chip("退出", NavStyle.RED) {
            Toast.makeText(this, "长按退出码表", Toast.LENGTH_SHORT).show()
        }
        exitChip.setOnLongClickListener { exitHud(); true }

        controlsBar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }

    private fun buildSuggestCard() {
        suggestCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = NavStyle.round(this@StandaloneHudActivity, NavStyle.CARD_SOLID, 16f, NavStyle.GREEN, 2f)
            setPadding(dp(14), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }
        suggestText = TextView(this).apply {
            textSize = 14f; setTextColor(NavStyle.TEXT); typeface = NavStyle.MEDIUM
        }
        suggestCard.addView(suggestText, LinearLayout.LayoutParams(0, -2, 1f))
        suggestCard.addView(TextView(this).apply {
            text = "换这条"; textSize = 13f; typeface = NavStyle.BOLD; setTextColor(Color.WHITE)
            background = NavStyle.round(this@StandaloneHudActivity, NavStyle.GREEN, 12f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                if (!NaviBridge.acceptSuggest()) {
                    Toast.makeText(this@StandaloneHudActivity, "没能切换路线", Toast.LENGTH_SHORT).show()
                }
            }
        })
        suggestCard.addView(TextView(this).apply {
            text = "不用"; textSize = 13f; setTextColor(NavStyle.SUB)
            setPadding(dp(10), dp(6), dp(6), dp(6))
            setOnClickListener { NaviBridge.clearSuggest() }
        })
        root.addView(
            suggestCard,
            FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                leftMargin = dp(10); rightMargin = dp(10); bottomMargin = dp(58)
            }
        )
    }

    private fun showStylePicker() {
        val ids = MapFeeder.THEME_ORDER
        val labels = ids.map { "${MapFeeder.themeName(it)} — ${MapFeeder.themeDesc(it).take(16)}" }.toTypedArray()
        val curIdx = ids.indexOf(MapFeeder.theme).coerceAtLeast(0)
        AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
            .setTitle("选择导航风格（12 种）")
            .setSingleChoiceItems(labels, curIdx) { dlg, which ->
                MapFeeder.setTheme(ids[which])
                refreshUi()
                dlg.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun togglePause() {
        paused = !paused
        Refl.call(navi, if (paused) "pauseNavi" else "resumeNavi")
        pauseBtn?.text = if (paused) "继续" else "暂停"
        pauseBtn?.setTextColor(if (paused) NavStyle.GREEN else NavStyle.AMBER)
    }

    private fun cycleEmuSpeed() {
        emuIdx = (emuIdx + 1) % emuSpeeds.size
        try { navi?.setEmulatorNaviSpeed(emuSpeeds[emuIdx]) } catch (_: Exception) {}
        emuSpeedBtn?.text = "${emuSpeeds[emuIdx]}km"
    }

    private fun toggleMute() {
        muted = !muted
        getSharedPreferences("motonav", Context.MODE_PRIVATE).edit().putBoolean("nav_muted", muted).apply()
        NaviVoice.muted = muted
        NaviVoice.applyTo(navi)
        refreshUi()
    }

    private fun refreshUi() {
        styleBtn?.text = MapFeeder.themeName()
        modeBtn?.text = if (MapFeeder.enabled) "小地图" else "大箭头"
        modeBtn?.setTextColor(if (MapFeeder.enabled) NavStyle.CYAN else NavStyle.AMBER)
        nightBtn?.text = if (MapFeeder.nightNow) "夜间" else "白天"
        muteBtn?.text = if (muted) "静音" else "播报"
    }

    private val pollTick = object : Runnable {
        override fun run() {
            val min = NaviBridge.uiSuggestMin
            if (mode == MODE_NAVI && min > 0) {
                suggestCard.visibility = View.VISIBLE
                suggestText.text = "更快路线 · 省约 ${min} 分钟"
            } else {
                suggestCard.visibility = View.GONE
            }
            handler.postDelayed(this, 300)
        }
    }

    private fun exitHud() {
        if (exited) return
        exited = true
        when (mode) {
            MODE_DEMO -> LocalHudBus.stopDemo()
            MODE_CRUISE -> NaviBridge.stopCruise()
            else -> NaviBridge.exitNavi()
        }
        finish()
    }

    override fun onDestroy() {
        navMenuDialog?.dismiss()
        hudView.removeCallbacks(holdAnimTick)
        handler.removeCallbacksAndMessages(null)
        if (!exited) {
            when (mode) {
                MODE_DEMO -> LocalHudBus.stopDemo()
                MODE_CRUISE -> NaviBridge.stopCruise()
            }
        }
        super.onDestroy()
    }
}
