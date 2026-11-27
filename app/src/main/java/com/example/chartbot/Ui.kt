package com.example.chartbot

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.TextView

object Ui {
    val BG = Color.parseColor("#F2080E1C")
    val CARD = Color.parseColor("#17233F")
    val CARD_DARK = Color.parseColor("#0E1830")
    val CARD_STROKE = Color.parseColor("#2A3B63")
    val CYAN = Color.parseColor("#22D3EE")
    val BLUE = Color.parseColor("#3B82F6")
    val GREEN = Color.parseColor("#22C55E")
    val RED = Color.parseColor("#F43F5E")
    val AMBER = Color.parseColor("#FBBF24")
    val TEXT = Color.parseColor("#EAF2FF")
    val MUTED = Color.parseColor("#8DA2C0")

    fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    fun rounded(ctx: Context, color: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 1) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(ctx, radiusDp).toFloat()
            if (stroke != 0) setStroke(dp(ctx, strokeDp), stroke)
        }

    fun gradient(ctx: Context, c1: Int, c2: Int, radiusDp: Int) =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(c1, c2)).apply {
            cornerRadius = dp(ctx, radiusDp).toFloat()
        }

    fun text(ctx: Context, s: String, sp: Float, color: Int, bold: Boolean = false) =
        TextView(ctx).apply {
            text = s
            textSize = sp
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    fun button(ctx: Context, label: String, c1: Int, c2: Int, textColor: Int) =
        TextView(ctx).apply {
            text = label
            setTextColor(textColor)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            background = gradient(ctx, c1, c2, 14)
            isClickable = true
        }
}
