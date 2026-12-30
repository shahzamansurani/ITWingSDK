package com.itwingtech.itwingsdk.ads

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Window
import android.view.WindowManager
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.google.android.material.button.MaterialButton
import com.itwingtech.itwingsdk.R
import com.itwingtech.itwingsdk.core.AdPlacementConfig
import com.itwingtech.itwingsdk.core.ITWingSDK
import com.itwingtech.itwingsdk.ui.SdkDialogTheme
import com.itwingtech.itwingsdk.ui.SdkDialogWindow
import com.itwingtech.itwingsdk.utils.safeCallback

internal object RewardedIntroDialog {

    private val mainHandler =
        Handler(Looper.getMainLooper())

    fun show(
        activity: Activity,
        placement: AdPlacementConfig,
        primaryColor: Int,
        onSkip: () -> Unit,
        onWatch: () -> Unit,
        onBuyPremium: () -> Unit = {},
    ) {
        runOnMain {

            if (!isActivityUsable(activity)) {
                safeCallback(onSkip)
                return@runOnMain
            }

            var callbackCalled =
                false

            fun callSkipOnce() {
                if (callbackCalled) {
                    return
                }

                callbackCalled =
                    true

                safeCallback(onSkip)
            }

            fun callWatchOnce() {
                if (callbackCalled) {
                    return
                }

                callbackCalled =
                    true

                safeCallback(onWatch)
            }

            fun callBuyPremiumOnce() {
                if (callbackCalled) {
                    return
                }

                callbackCalled = true
                safeCallback(onBuyPremium)
            }

            runCatching {

                val hostWindow = activity.window
                val previousHostStatusBarColor = hostWindow.statusBarColor
                val previousHostNavigationBarColor = hostWindow.navigationBarColor
                val previousHostSystemUiVisibility = hostWindow.decorView.systemUiVisibility

                fun applyRewardedSystemBars() {
                    hostWindow.statusBarColor = Color.rgb(238, 244, 255)
                    hostWindow.navigationBarColor = Color.WHITE
                    hostWindow.decorView.systemUiVisibility =
                        android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                            android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }

                fun restoreHostSystemBars() {
                    hostWindow.statusBarColor = previousHostStatusBarColor
                    hostWindow.navigationBarColor = previousHostNavigationBarColor
                    hostWindow.decorView.systemUiVisibility = previousHostSystemUiVisibility
                }

                val title =
                    (
                        placement.metadata["intro_title"]
                            as? String
                        )?.takeIf {
                        it.isNotBlank()
                    }
                        ?: activity.getString(
                            R.string.rewarded_intro_title
                        )

                val message =
                    (
                            placement.metadata["intro_message"]
                                    as? String
                            )?.takeIf {
                            it.isNotBlank()
                        }
                        ?: activity.getString(
                            R.string.watch_video_ad_to_proceed
                        )

                val dialog =
                    Dialog(activity, R.style.ITWingPaywallDialogTheme).apply {

                        requestWindowFeature(
                            Window.FEATURE_NO_TITLE
                        )

                        setContentView(
                            R.layout.watchad_dialog
                        )

                        findViewById<android.view.View>(R.id.watchad_root)?.let { root ->
                            SdkDialogTheme.apply(root, activity)
                        }

                        val titleColor = sdkColor(
                            "dialog_title_color",
                            fallback = Color.rgb(17, 24, 39),
                        )
                        val descriptionColor = sdkColor(
                            "dialog_description_color",
                            fallback = Color.rgb(102, 112, 133),
                        )
                        val closeColor = sdkColor(
                            "dialog_close_icon_color",
                            fallback = descriptionColor,
                        )
                        listOf(
                            R.id.rewarded_benefit_icon_1,
                            R.id.rewarded_benefit_icon_2,
                            R.id.rewarded_benefit_icon_3,
                        ).forEach { id ->
                            findViewById<TextView>(id)?.setTextColor(primaryColor)
                        }
                        findViewById<TextView>(R.id.dialog_header)?.setTextColor(titleColor)
                        findViewById<TextView>(R.id.dialog_title)?.setTextColor(descriptionColor)
                        findViewById<TextView>(R.id.btn_close)?.setTextColor(closeColor)

                        setCancelable(true)

                        setCanceledOnTouchOutside(true)

                        window?.setBackgroundDrawableResource(
                            android.R.color.transparent
                        )

                        findViewById<TextView?>(
                            R.id.dialog_header
                        )?.apply {
                            text = title
                        }

                        findViewById<TextView?>(
                            R.id.dialog_title
                        )?.apply {
                            text = message
                        }

                        findViewById<TextView?>(
                            R.id.btn_close
                        )?.setOnClickListener {
                            runCatching {
                                dismiss()
                            }

                            callSkipOnce()
                        }

                        findViewById<MaterialButton?>(
                            R.id.btnSkip
                        )?.apply {
                            val configuredLabel = (placement.metadata["intro_negative_text"] as? String)
                                ?.trim()
                                ?.takeIf { it.isNotBlank() }
                            text = if (configuredLabel == null ||
                                configuredLabel.equals("skip", ignoreCase = true) ||
                                configuredLabel.equals("not now", ignoreCase = true)
                            ) {
                                "Buy Premium"
                            } else {
                                configuredLabel
                            }
                            val cancelTextColor = sdkColor("rewarded_cancel_text_color", "dialog_negative_text_color", fallback = descriptionColor)
                            setTextColor(cancelTextColor)
                            strokeColor = ColorStateList.valueOf(Color.TRANSPARENT)
                            rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(cancelTextColor, 28))
                            setOnClickListener {

                                runCatching {
                                    dismiss()
                                }

                                callBuyPremiumOnce()
                            }
                        }

                        findViewById<MaterialButton?>(
                            R.id.btn_watch
                        )?.apply {
                            val acceptColor = sdkColor("rewarded_accept_button_color", "dialog_positive_button_color", fallback = primaryColor)
                            val onPrimary = if (ColorUtils.calculateLuminance(acceptColor) > 0.58) {
                                Color.BLACK
                            } else {
                                Color.WHITE
                            }
                            backgroundTintList = ColorStateList.valueOf(acceptColor)
                            setTextColor(onPrimary)
                            rippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(acceptColor, 44))
                            setOnClickListener {

                                runCatching {
                                    dismiss()
                                }

                                callWatchOnce()
                            }
                        }

                        setOnCancelListener {

                            callSkipOnce()
                        }

                        setOnDismissListener {

                            restoreHostSystemBars()

                            if (!callbackCalled) {
                                callSkipOnce()
                            }
                        }
                    }

                if (!isActivityUsable(activity)) {
                    callSkipOnce()
                    return@runCatching
                }

                runCatching {
                    applyRewardedSystemBars()
                    dialog.show()
                    SdkDialogWindow.apply(
                        dialog.window,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                    )
                    dialog.window?.statusBarColor = Color.rgb(238, 244, 255)
                    dialog.window?.navigationBarColor = Color.WHITE
                    dialog.window?.decorView?.systemUiVisibility =
                        android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                            android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }.onFailure {
                    restoreHostSystemBars()
                    callSkipOnce()
                }

            }.onFailure {

                callSkipOnce()
            }
        }
    }

    private fun runOnMain(
        block: () -> Unit
    ) {
        if (
            Looper.myLooper() ==
            Looper.getMainLooper()
        ) {
            block()
        } else {
            mainHandler.post {
                block()
            }
        }
    }

    private fun isActivityUsable(
        activity: Activity
    ): Boolean {
        return !activity.isFinishing &&
                !activity.isDestroyed
    }

    private fun Activity.dialogWidth(): Int {
        val screenWidth = resources.displayMetrics.widthPixels
        val density = resources.displayMetrics.density
        val maxWidth = (430 * density).toInt()
        val margin = (28 * density).toInt()
        return minOf(maxWidth, screenWidth - margin).coerceAtLeast((300 * density).toInt())
    }

    private fun sdkColor(vararg keys: String, fallback: Int): Int {
        keys.forEach { key ->
            ITWingSDK.getColor(key)
                .takeIf { it.isNotBlank() }
                ?.let { value -> runCatching { Color.parseColor(value) }.getOrNull() }
                ?.let { return it }
        }
        return fallback
    }
}
