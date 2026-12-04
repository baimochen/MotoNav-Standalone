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
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.amap.api.navi.AMapNavi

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
    private lateinit var controlsBar: HorizontalScrollView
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

        buildControls()
        buildSuggestCard()
        setContentView(WatchViewport.wrapContent(this, root, controlsBar))

        hudView.setOnClickListener {
            val t = SystemClock.elapsedRealtime()
            if (LocalHudBus.arriveAt > 0 && t - LocalHudBus.arriveAt < 7000) {
                LocalHudBus.arriveAt = 0L
                hudView.invalidate()
            } else {
                controlsBar.visibility = if (controlsBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }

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
