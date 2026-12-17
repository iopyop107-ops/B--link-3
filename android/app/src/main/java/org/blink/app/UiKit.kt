package org.blink.app

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowInsets

/** Applies system-bar insets exactly once while preserving the view's authored padding. */
object UiKit {
    fun applyInsets(activity: Activity, content: View) {
        val baseLeft = content.paddingLeft
        val baseTop = content.paddingTop
        val baseRight = content.paddingRight
        val baseBottom = content.paddingBottom

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.window.setDecorFitsSystemWindows(false)
        }

        content.setOnApplyWindowInsetsListener { view, insets ->
            val bars = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val value = insets.getInsets(WindowInsets.Type.systemBars())
                intArrayOf(value.left, value.top, value.right, value.bottom)
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            view.setPadding(
                baseLeft + bars[0], baseTop + bars[1],
                baseRight + bars[2], baseBottom + bars[3]
            )
            insets
        }
        content.requestApplyInsets()
    }
}
