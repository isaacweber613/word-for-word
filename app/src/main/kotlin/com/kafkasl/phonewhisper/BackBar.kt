package com.kafkasl.phonewhisper

import android.app.Activity
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The top of every settings page and History (Isaac, 2026-12-01: "a back button everywhere on top"):
 * a back arrow, then the page's name.
 */
object BackBar {
    fun make(a: Activity, title: String, onBack: () -> Unit): LinearLayout {
        fun dp(n: Int) = (n * a.resources.displayMetrics.density).toInt()
        fun attr(id: Int): Int {
            val tv = TypedValue()
            a.theme.resolveAttribute(id, tv, true)
            return tv.resourceId
        }
        val textColor = a.obtainStyledAttributes(intArrayOf(android.R.attr.textColorPrimary)).run {
            getColor(0, 0).also { recycle() }
        }
        return LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(16), dp(24), dp(16))
            addView(ImageButton(a).apply {
                setImageResource(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
                imageTintList = ColorStateList.valueOf(textColor)
                setBackgroundResource(attr(android.R.attr.selectableItemBackgroundBorderless))
                contentDescription = "Back"
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setOnClickListener { onBack() }
            })
            addView(TextView(a).apply {
                text = title
                textSize = 26f
                setTextColor(textColor)
                setPadding(dp(8), 0, 0, 0)
            })
        }
    }
}
