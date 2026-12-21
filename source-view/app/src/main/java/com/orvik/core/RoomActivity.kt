package com.orvik.core

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/** Первый вход в комнату Орвика. Пока это обзорный экран-заглушка без управления объектами. */
class RoomActivity : Activity() {
    private val bg = OrvikTheme.BG
    private val panel = OrvikTheme.PANEL
    private val textColor = OrvikTheme.TEXT
    private val muted = OrvikTheme.MUTED
    private val accent = OrvikTheme.ACCENT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = OrvikTheme.page(this@RoomActivity)
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Комната Орвика"
            setTextColor(textColor)
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
        }
        top.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val observer = TextView(this).apply {
            text = "НАБЛЮДАТЕЛЬ"
            setTextColor(accent)
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = OrvikTheme.chip(this@RoomActivity, 30)
        }
        top.addView(observer)
        root.addView(top)

        val subtitle = TextView(this).apply {
            text = "Ты находишься в пространстве Орвика"
            setTextColor(muted)
            textSize = 14f
            setPadding(0, dp(7), 0, dp(18))
        }
        root.addView(subtitle)

        val scene = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(22), dp(24), dp(22), dp(24))
            background = OrvikTheme.glass(this@RoomActivity, 26, true)
        }
        val symbol = TextView(this).apply {
            text = "◇"
            setTextColor(accent)
            textSize = 58f
            gravity = Gravity.CENTER
        }
        scene.addView(symbol)
        val sceneTitle = TextView(this).apply {
            text = "Пространство готовится"
            setTextColor(textColor)
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(6))
        }
        scene.addView(sceneTitle)
        val sceneDescription = TextView(this).apply {
            text = "Это первый этап комнаты. Сейчас доступен только просмотр. В следующих обновлениях здесь появятся сама комната, аватар Орвика и объекты окружения."
            setTextColor(muted)
            textSize = 13f
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        scene.addView(sceneDescription)
        val sceneLp = LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(8)
            bottomMargin = dp(16)
        }
        root.addView(scene, sceneLp)

        val status = TextView(this).apply {
            text = "Режим: наблюдатель  •  Взаимодействие отключено"
            setTextColor(muted)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(12))
            background = OrvikTheme.glass(this@RoomActivity, 18)
        }
        root.addView(status)

        val back = TextView(this).apply {
            text = "←  Вернуться"
            setTextColor(textColor)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(15), dp(16), dp(15))
            background = OrvikTheme.accent(this@RoomActivity, 18)
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
        }
        val backLp = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        root.addView(back, backLp)

        setContentView(root)
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()
}
