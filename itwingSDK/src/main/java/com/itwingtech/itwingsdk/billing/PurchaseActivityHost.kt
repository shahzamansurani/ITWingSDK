package com.itwingtech.itwingsdk.billing

import android.app.Activity
import android.content.Intent
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ProductDetails
import com.itwingtech.itwingsdk.core.PaywallConfig
import com.itwingtech.itwingsdk.core.SubscriptionPlanInfo
import com.itwingtech.itwingsdk.core.SubscriptionProductConfig

/** Transfers one in-memory billing request into the dedicated full-screen paywall Activity. */
internal object PurchaseActivityHost {
    data class Request(
        val products: List<SubscriptionProductConfig>,
        val primaryColor: Int,
        val detailsProvider: (SubscriptionProductConfig) -> ProductDetails?,
        val ownedProductIds: Set<String>,
        val currentSubscription: SubscriptionPlanInfo?,
        val paywall: PaywallConfig,
        val launcher: (SubscriptionProductConfig, (BillingResult) -> Unit) -> Unit,
        val restore: (((Boolean) -> Unit) -> Unit)?,
        val onResult: (BillingResult) -> Unit,
    )

    @Volatile
    private var pending: Request? = null

    fun launch(host: Activity, request: Request) {
        pending = request
        host.startActivity(Intent(host, ITWingPurchaseActivity::class.java))
    }

    fun consume(): Request? = pending.also { pending = null }
}
