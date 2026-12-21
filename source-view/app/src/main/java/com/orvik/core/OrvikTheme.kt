package com.orvik.core

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/** Shared visual language: dark plum surfaces, violet light and thin glass edges. */
object OrvikTheme {
    const val BG = 0xFF090711.toInt()
    const val PANEL = 0xFF171321.toInt()
    const val TEXT = 0xFFF7F2FF.toInt()
    const val MUTED = 0xFFA99FB8.toInt()
    const val ACCENT = 0xFFC09BFF.toInt()
    const val ACCENT_SOFT = 0xFF8F73C9.toInt()
    const val LINE = 0x55E5D6FF

    fun page(context: Context): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF100B1B.toInt(), BG, 0xFF100D1A.toInt())
        )

    fun glass(context: Context, radiusDp: Int = 22, strong: Boolean = false): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            if (strong) intArrayOf(0xE6292038.toInt(), 0xD91B1628.toInt())
            else intArrayOf(0xB82B223B.toInt(), 0xA6151122.toInt())
        ).apply {
            cornerRadius = radiusDp * density
            setStroke((density).toInt().coerceAtLeast(1), if (strong) 0x88E8D9FF.toInt() else LINE)
        }
    }

    fun accent(context: Context, radiusDp: Int = 18): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xFFD8B8FF.toInt(), 0xFF9E7BE8.toInt(), 0xFF8061CA.toInt())
        ).apply {
            cornerRadius = radiusDp * density
            setStroke((density).toInt().coerceAtLeast(1), 0x77FFFFFF)
        }
    }

    fun chip(context: Context, radiusDp: Int = 16): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            setColor(0x552D2440)
            cornerRadius = radiusDp * density
            setStroke((density).toInt().coerceAtLeast(1), 0x66D9C6FF)
        }
    }
}
