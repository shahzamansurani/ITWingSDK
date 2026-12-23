package com.itwingtech.itwingsdk.billing

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import com.itwingtech.itwingsdk.R

/** Dedicated full-screen paywall host. It never shares the host app's bottom navigation window. */
internal class ITWingPurchaseActivity : Activity() {
    private var request: PurchaseActivityHost.Request? = null
    private var resultDelivered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // This is a real full-screen Activity (not a floating Dialog), while keeping
        // the system bars in the safe layout area so the hero and close affordance
        // never collide with the status/navigation bars.
        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = getColor(R.color.itwing_sdk_surface)
        window.navigationBarColor = getColor(R.color.itwing_sdk_surface)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        }

        val current = PurchaseActivityHost.consume()
        if (current == null) {
            finish()
            return
        }
        request = current
        PurchaseDialog.show(
            activity = this,
            products = current.products,
            primaryColor = current.primaryColor,
            detailsProvider = current.detailsProvider,
            ownedProductIds = current.ownedProductIds,
            currentSubscription = current.currentSubscription,
            paywall = current.paywall,
            launcher = current.launcher,
            restore = current.restore,
            onResult = { result ->
                if (!resultDelivered) {
                    resultDelivered = true
                    current.onResult(result)
                }
                finish()
            },
        )
    }

    override fun onBackPressed() {
        if (!resultDelivered) {
            resultDelivered = true
            request?.onResult(
                BillingResult.newBuilder()
                    .setResponseCode(BillingClient.BillingResponseCode.USER_CANCELED)
                    .setDebugMessage("Purchase options were closed by the user.")
                    .build(),
            )
        }
        finish()
    }

    override fun onDestroy() {
        if (!resultDelivered && !isChangingConfigurations) {
            resultDelivered = true
            request?.onResult(
                BillingResult.newBuilder()
                    .setResponseCode(BillingClient.BillingResponseCode.USER_CANCELED)
                    .setDebugMessage("Purchase options were closed by the user.")
                    .build(),
            )
        }
        super.onDestroy()
    }
}
