package com.example.motonav

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Normalizes the entire app UI to a 410x502 (340dp x 416dp) viewport.
 * - On a real 410x502 device (CD12 MAX): fills the screen 100% with normalized density.
 * - On a larger debug phone (e.g. 1240x2772): renders the activity inside a centered
 *   410:502 bezel frame (with a toggle outside the frame to switch full-screen if desired).
 */
object WatchViewport {
    const val REF_W_PX = 410f
    const val REF_H_PX = 502f
    const val LOGICAL_W_DP = 340f
    const val LOGICAL_H_DP = 416f

    private const val PREFS = "motonav_viewport"
    private const val KEY_BOXED = "boxed_preview"

    fun isLargeScreen(ctx: Context): Boolean {
        val dm = ctx.resources.displayMetrics
        return dm.widthPixels > 560 || dm.heightPixels > 760
    }

    fun isBoxPreviewEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_BOXED, true)

    fun setBoxPreviewEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_BOXED, enabled).apply()
    }

    fun isBoxed(ctx: Context): Boolean = isLargeScreen(ctx) && isBoxPreviewEnabled(ctx)

    /** Target pixel dimensions of the 410:502 container on the current display. */
    fun boxPixels(ctx: Context): Pair<Int, Int> {
        val dm = ctx.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        if (!isBoxed(ctx)) return sw to sh
        val maxW = (sw * 0.92f).toInt()
        val maxH = (sh * 0.72f).toInt()
        val w = min(maxW, (maxH * REF_W_PX / REF_H_PX).toInt())
        val h = (w * REF_H_PX / REF_W_PX).roundToInt()
        return w to h
    }

    /**
     * Wraps base Context in attachBaseContext() so dp/sp units across XML/View/MapView/Dialog
     * correspond to a consistent 340dp x 416dp (410:502) logical canvas on both CD12 MAX and debug phones.
     */
    fun wrapContext(base: Context): Context {
        val dm = base.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val large = sw > 560 || sh > 760
        val boxed = large && isBoxPreviewEnabled(base)

        val targetWidthPx: Int = if (!large) {
            sw
        } else if (boxed) {
            val maxW = (sw * 0.92f).toInt()
            val maxH = (sh * 0.72f).toInt()
            min(maxW, (maxH * REF_W_PX / REF_H_PX).toInt())
        } else {
            return base
        }

        val targetDensity = targetWidthPx / LOGICAL_W_DP
        val targetDpi = (targetDensity * 160f).roundToInt().coerceIn(120, 640)
        val cfg = Configuration(base.resources.configuration).apply {
            densityDpi = targetDpi
            fontScale = 1.0f
        }
        return base.createConfigurationContext(cfg)
    }

    /**
     * Wraps an Activity root view inside the centered 410:502 preview bezel when running on a large debug phone.
     * On CD12 MAX (410x502) or when full-screen mode is toggled, returns the content directly.
     */
    fun wrapContent(activity: Activity, content: View, extraBottomBar: View? = null): View {
        val boxed = isBoxed(activity)
        val large = isLargeScreen(activity)
        if (!large) {
            if (extraBottomBar == null) return content
            val host = FrameLayout(activity)
            host.addView(content, FrameLayout.LayoutParams(-1, -1))
            host.addView(extraBottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            return host
        }

        val host = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        val d = activity.resources.displayMetrics.density
        fun px(dp: Float) = (dp * d).roundToInt()

        if (boxed) {
            val (bw, bh) = boxPixels(activity)
            val bezel = FrameLayout(activity).apply {
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, px(24f).toFloat())
                    }
                }
            }
            bezel.addView(content, FrameLayout.LayoutParams(-1, -1))

            // Crisp cyan frame border
            val border = View(activity).apply {
                isClickable = false
                isFocusable = false
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    cornerRadius = px(24f).toFloat()
                    setStroke(maxOf(2, px(1.5f)), Color.parseColor("#43E1F0"))
                }
            }
            bezel.addView(border, FrameLayout.LayoutParams(-1, -1))
            host.addView(bezel, FrameLayout.LayoutParams(bw, bh, Gravity.CENTER))

            // Label above the 410x502 bezel
            val header = TextView(activity).apply {
                text = "CD12 MAX 2.38\" (410×502) 比例视口"
                textSize = 11f
                setTextColor(Color.parseColor("#A79DB6"))
                gravity = Gravity.CENTER
            }
            val dm = activity.resources.displayMetrics
            val topY = ((dm.heightPixels - bh) / 2f - px(26f)).roundToInt().coerceAtLeast(px(12f))
            host.addView(header, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = topY })

            // Optional HUD bar outside the bezel + toggle chip
            val bottomWrap = FrameLayout(activity)
            if (extraBottomBar != null) {
                bottomWrap.addView(extraBottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            }
            host.addView(bottomWrap, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                bottomMargin = px(10f)
            })
        } else {
            host.addView(content, FrameLayout.LayoutParams(-1, -1))
            if (extraBottomBar != null) {
                host.addView(extraBottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                    bottomMargin = px(10f)
                })
            }
        }

        // Small floating toggle in top-right corner of the black surround (large debug phones only)
        val toggle = TextView(activity).apply {
            text = if (boxed) "410×502 框" else "全屏"
            textSize = 11f
            setTextColor(Color.parseColor("#FF4FB4"))
            setPadding(px(10f), px(5f), px(10f), px(5f))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1A1424"))
                cornerRadius = px(12f).toFloat()
                setStroke(1, Color.parseColor("#3A2E4C"))
            }
            setOnClickListener {
                setBoxPreviewEnabled(activity, !boxed)
                activity.recreate()
            }
        }
        host.addView(toggle, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = px(34f)
            rightMargin = px(12f)
        })
        return host
    }
}
