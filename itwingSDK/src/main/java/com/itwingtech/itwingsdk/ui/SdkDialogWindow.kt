package com.itwingtech.itwingsdk.ui

import android.graphics.Color
import android.view.Window
import android.view.WindowManager
import android.view.Gravity
import androidx.core.graphics.drawable.toDrawable

/** Opaque SDK-card dialog window with ordinary dimming and no glass/blur layer. */
internal object SdkDialogWindow {
    private const val DIM_AMOUNT = 0.28f

    fun apply(
        window: Window?,
        width: Int,
        height: Int = WindowManager.LayoutParams.WRAP_CONTENT,
        statusBarColor: Int? = null,
        navigationBarColor: Int? = null,
    ) {
        if (window == null) return
        window.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        window.decorView.setPadding(0, 0, 0, 0)
        window.setGravity(Gravity.CENTER)
        window.setLayout(width, height)
        window.setDimAmount(DIM_AMOUNT)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        statusBarColor?.let { window.statusBarColor = it }
        navigationBarColor?.let { window.navigationBarColor = it }
        if (statusBarColor != null || navigationBarColor != null) {
            window.decorView.systemUiVisibility =
                window.decorView.systemUiVisibility or
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }
}
