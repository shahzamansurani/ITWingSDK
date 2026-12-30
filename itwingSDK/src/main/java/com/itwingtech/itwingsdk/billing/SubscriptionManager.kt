package com.itwingtech.itwingsdk.billing

import android.app.Activity
import android.graphics.Color
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.ProductType
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.QueryProductDetailsParams
import com.itwingtech.itwingsdk.core.ITWingConfig
import com.itwingtech.itwingsdk.analytics.SDKTelemetry
import com.itwingtech.itwingsdk.core.SubscriptionProductConfig
import com.itwingtech.itwingsdk.core.SubscriptionPlanInfo
import com.itwingtech.itwingsdk.core.PaywallConfig
import com.itwingtech.itwingsdk.ads.FullscreenAdState
import com.itwingtech.itwingsdk.data.ConfigRepository
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.time.LocalDate

class SubscriptionManager(
    private val configProvider: () -> ITWingConfig,
    private val repositoryProvider: () -> ConfigRepository?,
    private val onEntitlementChanged: (Boolean) -> Unit = {},
) {
    private var billingClient: BillingClient? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val productDetails = mutableMapOf<String, ProductDetails>()
    private val activePurchases = ConcurrentHashMap<String, Purchase>()
    private val pendingProductSelections = ConcurrentHashMap<String, SubscriptionProductConfig>()
    private val pendingPurchaseCallbacks = ConcurrentHashMap<String, CopyOnWriteArrayList<(BillingResult) -> Unit>>()
    private val readyCallbacks = CopyOnWriteArrayList<() -> Unit>()
    private val dialogInFlight = AtomicBoolean(false)
    private val dailyPaywallScheduled = AtomicBoolean(false)
    @Volatile
    private var lastBillingMessage: String? = null
    @Volatile
    private var connecting = false

    fun connect(activity: Activity, onReady: (() -> Unit)? = null) {
        if (billingClient?.isReady == true) {
            if (onReady != null) {
                queryProducts { onReady.invoke() }
            }
            return
        }
        onReady?.let { readyCallbacks.add(it) }
        if (connecting) return
        connecting = true

        billingClient = BillingClient.newBuilder(activity.applicationContext)
            .enablePendingPurchases(
                PendingPurchasesParams.newBuilder()
                    .enableOneTimeProducts()
                    .enablePrepaidPlans()
                    .build(),
            )
            .enableAutoServiceReconnection()
            .setListener { result, purchases ->
                SDKTelemetry.track(
                    "purchase_updated",
                    mapOf(
                        "response_code" to result.responseCode,
                        "message" to result.debugMessage,
                        "purchase_count" to (purchases?.size ?: 0),
                    ),
                )
                when (result.responseCode) {
                    BillingClient.BillingResponseCode.OK -> {
                        purchases?.forEach { purchase -> verifyPurchase(purchase) }
                    }

                    BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                        SDKTelemetry.track("purchase_already_owned_restore_requested")
                        restorePurchases()
                    }

                    BillingClient.BillingResponseCode.USER_CANCELED -> {
                        lastBillingMessage = "Purchase was canceled by the user."
                        completeAllPendingPurchases(
                            failedResult(
                                BillingClient.BillingResponseCode.USER_CANCELED,
                                lastBillingMessage.orEmpty(),
                            ),
                        )
                    }

                    else -> {
                        lastBillingMessage = result.debugMessage
                        completeAllPendingPurchases(
                            failedResult(
                                result.responseCode,
                                result.debugMessage.ifBlank { "Google Play Billing did not complete the purchase." },
                            ),
                        )
                        purchases?.forEach { purchase -> verifyPurchase(purchase) }
                    }
                }
            }
            .build()

        billingClient?.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                connecting = false
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    SDKTelemetry.track("billing_ready")
                    queryProducts {
                        drainReadyCallbacks()
                    }
                    restorePurchases()
                } else {
                    lastBillingMessage = result.debugMessage
                    SDKTelemetry.track("billing_setup_failed", mapOf("message" to result.debugMessage))
                    drainReadyCallbacks()
                }
            }

            override fun onBillingServiceDisconnected() {
                connecting = false
                lastBillingMessage = "Billing service disconnected"
                SDKTelemetry.track("billing_disconnected")
            }
        })
    }

    fun launchPurchase(activity: Activity, productId: String): BillingResult {
        val product = configProvider().subscriptions.products.firstOrNull {
            it.productId.trim() == productId.trim()
        } ?: return failedResult(
            BillingClient.BillingResponseCode.ITEM_UNAVAILABLE,
            "Product is not configured in ITWing admin: $productId",
        )
        return launchPurchase(activity, product)
    }

    private fun launchPurchase(activity: Activity, adminProduct: SubscriptionProductConfig): BillingResult {
        val productId = adminProduct.productId
        SDKTelemetry.track("purchase_flow_requested", mapOf("product_id" to productId))
        val client = billingClient ?: return failedResult(
            BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
            "Billing client is not connected yet.",
        )
        if (!client.isReady) {
            return failedResult(
                BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
                "Billing service is not ready yet.",
            )
        }

        val requestedProductId = productId.trim()
        if (isCurrentPlan(adminProduct)) {
            restorePurchases()
            return failedResult(
                BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED,
                "This product is already active on your Google Play account.",
            )
        }
        val productType = adminProduct.billingProductType()
        val details = productDetails[productKey(requestedProductId, productType)]
            ?: productDetails[requestedProductId]
            ?: return failedResult(
                BillingClient.BillingResponseCode.ITEM_UNAVAILABLE,
                "Google Play did not return product details for $requestedProductId. Confirm package name, signed Play build, tester account, active product, and Play Console product ID.",
            )

        val offerToken = offerToken(details, adminProduct)
        if (productType == ProductType.SUBS && offerToken.isNullOrBlank()) {
            return failedResult(
                BillingClient.BillingResponseCode.ITEM_UNAVAILABLE,
                "No eligible Google Play subscription offer was returned for: $productId",
            )
        }

        val oldSubscriptionPurchase = if (productType == ProductType.SUBS) {
            activeSubscriptionPurchase(adminProduct)
        } else {
            null
        }
        val productParamsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
        if (!offerToken.isNullOrBlank()) {
            productParamsBuilder.setOfferToken(offerToken)
        }
        if (oldSubscriptionPurchase != null) {
            currentSubscription()?.productId?.takeIf(String::isNotBlank)?.let { oldProductId ->
                productParamsBuilder.setSubscriptionProductReplacementParams(
                    BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.newBuilder()
                        .setOldProductId(oldProductId)
                        .setReplacementMode(adminProduct.replacementMode())
                        .build(),
                )
            }
        }
        val productParams = productParamsBuilder.build()

        val flowBuilder = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
        if (oldSubscriptionPurchase != null) {
            flowBuilder.setSubscriptionUpdateParams(
                BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                    .setOldPurchaseToken(oldSubscriptionPurchase.purchaseToken)
                    .build(),
            )
        }
        pendingProductSelections[requestedProductId] = adminProduct
        repositoryProvider()?.savePendingPlan(adminProduct.productId.trim(), adminProduct.basePlanId, adminProduct.offerId)
        val result = client.launchBillingFlow(activity, flowBuilder.build())
        if (result.responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
            restorePurchases()
        }
        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            repositoryProvider()?.clearPendingPlan()
            lastBillingMessage = billingLaunchFailureMessage(result, adminProduct, details)
            SDKTelemetry.track(
                "purchase_flow_failed",
                mapOf(
                    "product_id" to requestedProductId,
                    "response_code" to result.responseCode,
                    "message" to lastBillingMessage,
                ),
            )
            return BillingResult.newBuilder()
                .setResponseCode(result.responseCode)
                .setDebugMessage(lastBillingMessage.orEmpty())
                .build()
        }
        SDKTelemetry.track(
            "purchase_flow_launched",
            mapOf(
                "product_id" to requestedProductId,
                "product_type" to if (productType == ProductType.INAPP) "inapp" else "subscription",
                "response_code" to result.responseCode,
                "message" to result.debugMessage,
            ),
        )
        return result
    }

    fun launchPurchaseWhenReady(activity: Activity, productId: String, onResult: (BillingResult) -> Unit) {
        val product = configProvider().subscriptions.products.firstOrNull {
            it.productId.trim() == productId.trim()
        }
        if (product == null) {
            onResult(failedResult(BillingClient.BillingResponseCode.ITEM_UNAVAILABLE, "Product is not configured in ITWing admin: $productId"))
            return
        }
        launchConfiguredPurchaseWhenReady(activity, product, onResult)
    }

    private fun launchConfiguredPurchaseWhenReady(
        activity: Activity,
        product: SubscriptionProductConfig,
        onResult: (BillingResult) -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            onResult(failedResult(BillingClient.BillingResponseCode.ERROR, "Activity is not available."))
            return
        }

        val completed = AtomicBoolean(false)
        val launchStarted = AtomicBoolean(false)
        fun complete(result: BillingResult) {
            if (completed.compareAndSet(false, true)) {
                onResult(result)
            }
        }

        mainHandler.postDelayed({
            if (launchStarted.compareAndSet(false, true)) {
                complete(
                    failedResult(
                        BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                        "Google Play Billing did not become ready in time. Check Play Store availability and try again.",
                    ),
                )
            }
        }, 10_000L)

        connect(activity) {
            if (completed.get()) return@connect
            ensureProductDetailsLoaded(product.productId) {
                if (completed.get() || !launchStarted.compareAndSet(false, true)) {
                    return@ensureProductDetailsLoaded
                }
                launchPurchaseAndWaitForCompletion(activity, product, ::complete)
            }
        }
    }

    fun products(): List<SubscriptionProductConfig> = configProvider().subscriptions.products

    fun canChangeSubscriptionPlan(): Boolean {
        val current = currentSubscription()?.takeIf {
            it.active && !it.productType.equals("inapp", ignoreCase = true)
        } ?: return false

        return products().any { candidate ->
            candidate.isGooglePlayStore() &&
                candidate.productId.isNotBlank() &&
                candidate.billingProductType() == ProductType.SUBS &&
                (candidate.productId.trim() != current.productId ||
                    candidate.basePlanId != current.basePlanId ||
                    candidate.offerId != current.offerId)
        }
    }

    fun showPurchaseDialog(activity: Activity, onResult: (BillingResult) -> Unit = {}) {
        if (!dialogInFlight.compareAndSet(false, true)) {
            onResult(
                failedResult(
                    BillingClient.BillingResponseCode.ERROR,
                    "A purchase dialog is already open.",
                ),
            )
            return
        }
        val products = products().filter { it.isGooglePlayStore() && it.productId.isNotBlank() }
        SDKTelemetry.track("purchase_dialog_shown", mapOf("product_count" to products.size))

        if (activity.isFinishing || activity.isDestroyed) {
            dialogInFlight.set(false)
            onResult(
                failedResult(
                    BillingClient.BillingResponseCode.ERROR,
                    "Activity is not available.",
                ),
            )
            return
        }

        if (products.isEmpty()) {
            dialogInFlight.set(false)
            onResult(
                failedResult(
                    BillingClient.BillingResponseCode.ITEM_UNAVAILABLE,
                    "No enabled Google Play subscription or in-app products are configured in ITWing admin.",
                ),
            )
            return
        }

        fun renderDialog() = mainHandler.post {
            if (activity.isFinishing || activity.isDestroyed) {
                dialogInFlight.set(false)
                onResult(
                    failedResult(
                        BillingClient.BillingResponseCode.ERROR,
                        "Activity is not available.",
                    ),
                )
                return@post
            }

            runCatching {
                markDailyPaywallShown(activity)
                PurchaseActivityHost.launch(
                    host = activity,
                    request = PurchaseActivityHost.Request(
                        products = products,
                        primaryColor = purchasePrimaryColor(),
                        detailsProvider = { product ->
                            productDetails[productKey(product.productId.trim(), product.billingProductType())]
                                ?: productDetails[product.productId.trim()]
                        },
                        ownedProductIds = ownedProductIds(),
                        currentSubscription = currentSubscription(),
                        paywall = configProvider().subscriptions.paywall,
                        launcher = { product, result -> launchConfiguredPurchaseWhenReady(activity, product, result) },
                        restore = { callback -> restorePurchases(callback) },
                        onResult = { result ->
                            dialogInFlight.set(false)
                            onResult(result)
                        },
                    ),
                )
            }.onFailure { error ->
                dialogInFlight.set(false)
                onResult(
                    failedResult(
                        BillingClient.BillingResponseCode.ERROR,
                        error.message ?: "Could not open purchase options.",
                    ),
                )
            }
        }

        connect(activity) { restorePurchases { renderDialog() } }
    }

    /** Presents the configured soft paywall once per local calendar day on an eligible host activity. */
    fun maybeShowDailyPaywall(activity: Activity) {
        val paywall = configProvider().subscriptions.paywall
        if (!paywall.enabled || !paywall.dailyAutoShow || isAdFree()) return
        val targetActivity = paywall.dailyShowActivity?.trim().orEmpty()
        if (targetActivity.isNotBlank() &&
            activity.javaClass.name != targetActivity &&
            activity.javaClass.simpleName != targetActivity
        ) return
        if (activity.isFinishing || activity.isDestroyed) return
        if (!activity.hasWindowFocus()) {
            if (dailyPaywallScheduled.compareAndSet(false, true)) {
                mainHandler.postDelayed({
                    dailyPaywallScheduled.set(false)
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        maybeShowDailyPaywall(activity)
                    }
                }, 500L)
            }
            return
        }
        if (products().none { it.isGooglePlayStore() && it.productId.isNotBlank() }) return
        if (dialogInFlight.get() || FullscreenAdState.isActive() || FullscreenAdState.wasRecentlyEnded()) return
        val preferences = activity.getSharedPreferences("itwing_sdk_paywall", Activity.MODE_PRIVATE)
        val today = LocalDate.now().toString()
        if (preferences.getString("last_daily_paywall", null) == today) return
        if (!dailyPaywallScheduled.compareAndSet(false, true)) return
        mainHandler.postDelayed({
            dailyPaywallScheduled.set(false)
            val latestPaywall = configProvider().subscriptions.paywall
            val stillEligible = latestPaywall.enabled &&
                latestPaywall.dailyAutoShow &&
                !isAdFree() &&
                !activity.isFinishing &&
                !activity.isDestroyed &&
                activity.hasWindowFocus() &&
                !dialogInFlight.get() &&
                !FullscreenAdState.isActive() &&
                !FullscreenAdState.wasRecentlyEnded() &&
                products().any { it.isGooglePlayStore() && it.productId.isNotBlank() } &&
                preferences.getString("last_daily_paywall", null) != today
            if (stillEligible) {
                showPurchaseDialog(activity)
                // Consume the day only after the request was accepted. If an ad,
                // lifecycle transition, or billing setup blocks the request, the
                // next foreground event can safely retry it.
                if (dialogInFlight.get()) {
                    preferences.edit().putString("last_daily_paywall", today).apply()
                }
            } else if (!activity.isFinishing && !activity.isDestroyed && !activity.hasWindowFocus()) {
                mainHandler.postDelayed({ maybeShowDailyPaywall(activity) }, 500L)
            } else if (!activity.isFinishing && !activity.isDestroyed && FullscreenAdState.wasRecentlyEnded()) {
                // Ad cleanup is intentionally asynchronous. Retry once the
                // ad-owned window has released instead of silently losing the day.
                mainHandler.postDelayed({ maybeShowDailyPaywall(activity) }, 3_000L)
            }
        }, latestDelaySeconds(paywall) * 1000L)
    }

    private fun latestDelaySeconds(paywall: PaywallConfig): Long =
        paywall.dailyShowDelaySeconds.coerceIn(0, 30).toLong()

    private fun markDailyPaywallShown(activity: Activity) {
        activity.getSharedPreferences("itwing_sdk_paywall", Activity.MODE_PRIVATE)
            .edit()
            .putString("last_daily_paywall", LocalDate.now().toString())
            .apply()
    }

    fun isAdFree(): Boolean = repositoryProvider()?.isAdFreeEntitled() == true

    fun currentSubscription(): SubscriptionPlanInfo? {
        return runCatching {
            val repository = repositoryProvider() ?: return null
            val activeProductId = repository.activeProductId()?.trim().orEmpty()
            val activeBasePlanId = repository.activeBasePlanId()?.trim()
            val activeOfferId = repository.activeOfferId()?.trim()
            val ownedIds = repository.ownedProductIds().map(String::trim).filter(String::isNotBlank).toSet()
            val products = configProvider().subscriptions.products
            val product = configuredActiveProduct(
                products = products,
                activeProductId = activeProductId,
                activeBasePlanId = activeBasePlanId,
                activeOfferId = activeOfferId,
                ownedIds = ownedIds,
            ) ?: return null
            SubscriptionPlanInfo(
                productId = product.productId.trim(),
                basePlanId = product.basePlanId,
                offerId = product.offerId,
                name = product.name.ifBlank { product.productId.trim() },
                productType = product.productType,
                billingPeriod = product.billingPeriod,
                price = product.price,
                currency = product.currency,
                formattedPrice = repository.activeFormattedPrice()
                    ?: formattedPlayPrice(product)
                    ?: formattedConfiguredPrice(product),
                active = repository.isEntitlementActive(),
                removesAds = repository.entitlementRemovesAds(),
                expiresAt = repository.entitlementExpiresAt(),
                creditIdentity = repository.subscriptionIdentity(),
            )
        }.onFailure { error ->
            lastBillingMessage = error.message
            SDKTelemetry.recordNonFatal(error, mapOf("operation" to "current_subscription"))
        }.getOrNull()
    }

    private fun configuredActiveProduct(
        products: List<SubscriptionProductConfig>,
        activeProductId: String,
        activeBasePlanId: String?,
        activeOfferId: String?,
        ownedIds: Set<String>,
    ): SubscriptionProductConfig? {
        val activeMatches = products.filter { it.productId.trim() == activeProductId }
        if (activeMatches.isNotEmpty()) {
            if (!activeBasePlanId.isNullOrBlank()) {
                if (!activeOfferId.isNullOrBlank()) {
                    activeMatches.firstOrNull {
                        it.basePlanId == activeBasePlanId && it.offerId == activeOfferId
                    }?.let { return it }
                }
                activeMatches.firstOrNull { it.basePlanId == activeBasePlanId }?.let { return it }
            }
            if (!activeOfferId.isNullOrBlank()) {
                activeMatches.firstOrNull { it.offerId == activeOfferId }?.let { return it }
            }
            if (activeMatches.size == 1) return activeMatches.first()
        }

        val ownedMatches = products.filter { it.productId.trim() in ownedIds }
        return ownedMatches.singleOrNull()
    }

    fun diagnostics(): Map<String, Any?> = mapOf(
        "connected" to (billingClient?.isReady == true),
        "configured_products" to configProvider().subscriptions.products.size,
        "loaded_products" to productDetails.size,
        "ad_free" to isAdFree(),
        "last_message" to lastBillingMessage,
    )

    fun restorePurchases(onComplete: ((Boolean) -> Unit)? = null) {
        SDKTelemetry.track("purchase_restore_requested")
        val client = billingClient
        if (client == null || !client.isReady) {
            scope.launch(Dispatchers.IO) {
                runCatching { repositoryProvider()?.restoreSubscriptions() }
                launch(Dispatchers.Main.immediate) { onComplete?.invoke(isAdFree()) }
            }
            return
        }

        val restored = mutableListOf<Purchase>()
        activePurchases.clear()
        queryPurchases(client, ProductType.SUBS) { subscriptionsSucceeded, subscriptionPurchases ->
            restored.addAll(subscriptionPurchases)
            queryPurchases(client, ProductType.INAPP) { inAppSucceeded, inAppPurchases ->
                restored.addAll(inAppPurchases)
                if (!subscriptionsSucceeded || !inAppSucceeded) {
                    scope.launch(Dispatchers.IO) {
                        runCatching { repositoryProvider()?.restoreSubscriptions() }
                        launch(Dispatchers.Main.immediate) {
                            SDKTelemetry.track("purchase_restore_completed", mapOf("active" to isAdFree(), "purchase_count" to restored.size))
                            onComplete?.invoke(isAdFree())
                        }
                    }
                    return@queryPurchases
                }

                replacePlayOwnership(restored)
                if (restored.isEmpty()) {
                    SDKTelemetry.track("purchase_restore_completed", mapOf("active" to isAdFree(), "purchase_count" to 0))
                    onComplete?.invoke(isAdFree())
                } else {
                    val remaining = AtomicInteger(restored.size)
                    val finishRestore: () -> Unit = {
                        if (remaining.decrementAndGet() == 0) {
                            mainHandler.post {
                                SDKTelemetry.track("purchase_restore_completed", mapOf("active" to isAdFree(), "purchase_count" to restored.size))
                                onComplete?.invoke(isAdFree())
                            }
                        }
                    }
                    restored.forEach { purchase -> verifyPurchase(purchase, finishRestore) }
                }
            }
        }
    }

    private fun queryProducts(onComplete: (() -> Unit)? = null) {
        val client = billingClient ?: run {
            onComplete?.invoke()
            return
        }
        if (!client.isReady) {
            onComplete?.invoke()
            return
        }
        val products = configProvider().subscriptions.products
            .filter { it.isGooglePlayStore() && it.productId.isNotBlank() }
            .groupBy { it.billingProductType() }

        if (products.isEmpty()) {
            onComplete?.invoke()
            return
        }
        productDetails.clear()
        var pendingQueries = products.size

        fun finishQuery() {
            pendingQueries -= 1
            if (pendingQueries <= 0) {
                onComplete?.invoke()
            }
        }

        products.forEach { (productType, adminProducts) ->
            val requestProducts = adminProducts
                .distinctBy { productKey(it.productId, productType) }
                .map {
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(it.productId.trim())
                        .setProductType(productType)
                        .build()
                }

            if (requestProducts.isEmpty()) {
                finishQuery()
                return@forEach
            }

            client.queryProductDetailsAsync(
                QueryProductDetailsParams.newBuilder().setProductList(requestProducts).build(),
            ) { result, detailsResult ->
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    detailsResult.productDetailsList.forEach {
                        productDetails[productKey(it.productId, productType)] = it
                        productDetails[it.productId] = it
                    }
                } else {
                    lastBillingMessage = result.debugMessage
                }
                logUnfetchedProducts(detailsResult)
                finishQuery()
            }
        }
    }

    private fun ensureProductDetailsLoaded(productId: String, onComplete: () -> Unit) {
        val requestedProductId = productId.trim()
        val adminProduct = configProvider().subscriptions.products.firstOrNull { it.productId.trim() == requestedProductId }
        val productType = adminProduct?.billingProductType()
        if (productType != null && (productDetails[productKey(requestedProductId, productType)] ?: productDetails[requestedProductId]) != null) {
            onComplete()
            return
        }
        queryProducts(onComplete)
    }

    private fun verifyPurchase(purchase: Purchase, onComplete: (() -> Unit)? = null) {
        val productId = purchase.products.firstOrNull() ?: run {
            onComplete?.invoke()
            return
        }
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) {
            lastBillingMessage = "Purchase is not completed yet: ${purchase.purchaseState}"
            SDKTelemetry.track(
                "purchase_pending",
                mapOf("product_id" to productId, "purchase_state" to purchase.purchaseState),
            )
            onComplete?.invoke()
            return
        }
        purchase.products.forEach { activePurchases[it.trim()] = purchase }
        val pendingProduct = pendingProductSelections.remove(productId.trim())
        val repository = repositoryProvider()
        val pendingStoredProduct = repository?.pendingProductId()?.takeIf { it == productId.trim() }
        val pendingStoredBasePlan = repository?.pendingBasePlanId()?.takeIf { pendingStoredProduct != null }
        val pendingStoredOffer = repository?.pendingOfferId()?.takeIf { pendingStoredProduct != null }
        val activeBasePlan = repository?.activeBasePlanId()?.takeIf(String::isNotBlank)
        val adminProduct = pendingProduct
            ?: pendingStoredBasePlan?.let { basePlan ->
                configProvider().subscriptions.products.firstOrNull {
                    it.productId.trim() == productId.trim() &&
                        it.basePlanId == basePlan &&
                        (pendingStoredOffer.isNullOrBlank() || it.offerId == pendingStoredOffer)
                } ?: configProvider().subscriptions.products.firstOrNull {
                    it.productId.trim() == productId.trim() && it.basePlanId == basePlan
                }
            }
            ?: activeBasePlan?.let { basePlan ->
                configProvider().subscriptions.products.firstOrNull {
                    it.productId.trim() == productId.trim() && it.basePlanId == basePlan
                }
            }
            ?: if (repository?.activeProductId()?.trim() == productId.trim() && activeBasePlan.isNullOrBlank()) {
                null
            } else {
                configProvider().subscriptions.products.firstOrNull { it.productId.trim() == productId.trim() }
            }
        val productType = adminProduct?.billingProductType() ?: ProductType.SUBS
        val signatureVerified = GooglePlaySignatureValidator.verify(
            googlePlayLicenseKey(),
            purchase.originalJson,
            purchase.signature,
        )
        if (signatureVerified == false) {
            lastBillingMessage = "Google Play purchase signature verification failed."
            SDKTelemetry.track(
                "purchase_signature_invalid",
                mapOf("product_id" to productId, "product_type" to if (productType == ProductType.INAPP) "inapp" else "subscription"),
            )
            onComplete?.invoke()
            return
        }
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                val verificationRepository = repository
                    ?: error("Subscription verification is unavailable.")
                verificationRepository.verifySubscriptionPurchase(
                    productId = productId,
                    purchaseToken = purchase.purchaseToken,
                    productType = if (productType == ProductType.INAPP) "inapp" else "subscription",
                    basePlanId = adminProduct?.basePlanId,
                    offerId = adminProduct?.offerId,
                    orderId = purchase.orderId,
                    purchaseSignature = purchase.signature,
                    purchaseOriginalJson = purchase.originalJson,
                    formattedPrice = adminProduct?.let { formattedPlayPrice(it) ?: formattedConfiguredPrice(it) },
                )
            }
            result.onSuccess {
                SDKTelemetry.track(
                    "purchase_verified",
                    mapOf(
                        "product_id" to productId,
                        "product_type" to if (productType == ProductType.INAPP) "inapp" else "subscription",
                    ),
                )
                finishPurchaseIfNeeded(purchase, adminProduct)
                recordPlayOwnership(purchase, adminProduct)
                if (adminProduct?.isConsumable() != true) {
                    acknowledgeIfNeeded(purchase)
                }
                repositoryProvider()?.clearPendingPlan()
                completePendingPurchase(
                    productId,
                    BillingResult.newBuilder()
                        .setResponseCode(BillingClient.BillingResponseCode.OK)
                        .setDebugMessage("Purchase completed successfully.")
                        .build(),
                )
                onComplete?.invoke()
            }.onFailure {
                repositoryProvider()?.clearPendingPlan()
                lastBillingMessage = it.message
                SDKTelemetry.track(
                    "purchase_verify_failed",
                    mapOf("product_id" to productId, "message" to (it.message ?: "verification_failed")),
                )
                completePendingPurchase(
                    productId,
                    failedResult(
                        BillingClient.BillingResponseCode.ERROR,
                        it.message ?: "Purchase completed in Google Play, but server verification failed. Please try restore purchase.",
                    ),
                )
                onComplete?.invoke()
            }
        }
    }

    private fun launchPurchaseAndWaitForCompletion(
        activity: Activity,
        product: SubscriptionProductConfig,
        onResult: (BillingResult) -> Unit,
    ) {
        val requestedProductId = product.productId.trim()
        val callback: (BillingResult) -> Unit = { result -> onResult(result) }

        fun attemptLaunch() {
            addPendingPurchaseCallback(requestedProductId, callback)
            val result = launchPurchase(activity, product)
            if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                mainHandler.postDelayed({
                    removePendingPurchaseCallback(requestedProductId, callback)
                    onResult(
                        failedResult(
                            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                            "Google Play purchase was not completed yet. Please try again or restore purchase.",
                        ),
                    )
                }, 180_000L)
                return
            }

            removePendingPurchaseCallback(requestedProductId, callback)
            if (result.shouldRetryAfterProductRefresh()) {
                queryProducts {
                    addPendingPurchaseCallback(requestedProductId, callback)
                    val retryResult = launchPurchase(activity, product)
                    if (retryResult.responseCode == BillingClient.BillingResponseCode.OK) {
                        mainHandler.postDelayed({
                            removePendingPurchaseCallback(requestedProductId, callback)
                            onResult(
                                failedResult(
                                    BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
                                    "Google Play purchase was not completed yet. Please try again or restore purchase.",
                                ),
                            )
                        }, 180_000L)
                    } else {
                        removePendingPurchaseCallback(requestedProductId, callback)
                        onResult(retryResult)
                    }
                }
            } else {
                onResult(result)
            }
        }

        attemptLaunch()
    }

    private fun finishPurchaseIfNeeded(purchase: Purchase, adminProduct: SubscriptionProductConfig?) {
        if (adminProduct?.isConsumable() == true) {
            consumeIfNeeded(purchase)
        }
    }

    private fun acknowledgeIfNeeded(purchase: Purchase) {
        val client = billingClient ?: return
        if (purchase.isAcknowledged) return

        client.acknowledgePurchase(
            AcknowledgePurchaseParams.newBuilder()
                .setPurchaseToken(purchase.purchaseToken)
                .build(),
        ) { result ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                lastBillingMessage = result.debugMessage
                SDKTelemetry.track("purchase_acknowledge_failed", mapOf("message" to result.debugMessage))
            } else {
                SDKTelemetry.track("purchase_acknowledged")
            }
        }
    }

    private fun consumeIfNeeded(purchase: Purchase) {
        val client = billingClient ?: return
        client.consumeAsync(
            ConsumeParams.newBuilder()
                .setPurchaseToken(purchase.purchaseToken)
                .build(),
        ) { result, _ ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                lastBillingMessage = result.debugMessage
                SDKTelemetry.track("purchase_consume_failed", mapOf("message" to result.debugMessage))
            } else {
                SDKTelemetry.track("purchase_consumed")
            }
        }
    }

    private fun offerToken(details: ProductDetails, adminProduct: SubscriptionProductConfig?): String? {
        if (adminProduct?.billingProductType() == ProductType.INAPP) {
            adminProduct.offerId?.takeIf { it.isNotBlank() }?.let { desiredOfferId ->
                oneTimeOfferToken(details, desiredOfferId)?.let { return it }
            }
            return oneTimeOfferToken(details, null)
        }

        val offers = details.subscriptionOfferDetails ?: return null
        val desiredBasePlanId = adminProduct?.basePlanId?.trim().takeUnless { it.isNullOrBlank() }
        val desiredOfferId = adminProduct?.offerId?.trim().takeUnless { it.isNullOrBlank() }

        if (desiredBasePlanId == null && desiredOfferId == null) {
            // Do not guess when Google returned multiple eligible plans.
            return offers.singleOrNull()?.offerToken
        }

        return offers.firstOrNull { offer ->
            (desiredBasePlanId == null || offer.basePlanId.equals(desiredBasePlanId, ignoreCase = true))
                && (desiredOfferId == null || offer.offerId.equals(desiredOfferId, ignoreCase = true))
        }?.offerToken
    }

    private fun isCurrentPlan(product: SubscriptionProductConfig): Boolean {
        val repository = repositoryProvider() ?: return false
        if (!repository.isEntitlementActive()) return false
        if (repository.activeProductId() != product.productId.trim()) return false
        val activeBasePlan = repository.activeBasePlanId()
        return activeBasePlan.isNullOrBlank() || activeBasePlan == product.basePlanId
    }

    private fun activeSubscriptionPurchase(target: SubscriptionProductConfig): Purchase? {
        if (target.billingProductType() != ProductType.SUBS) return null
        val current = currentSubscription()?.takeIf { it.active && it.productType != "inapp" }
            ?: return null
        if (current.productId == target.productId.trim() && current.basePlanId == target.basePlanId) return null
        return activePurchases[current.productId] ?: activePurchases.values.firstOrNull { purchase ->
            purchase.products.any { productId ->
                configProvider().subscriptions.products.any {
                    it.productId.trim() == productId.trim() && it.billingProductType() == ProductType.SUBS
                }
            }
        }
    }

    private fun SubscriptionProductConfig.replacementMode(): Int {
        return when (metadata["replacement_mode"]?.toString()?.trim()?.lowercase()) {
            "charge_full_price", "full_price" -> BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.ReplacementMode.CHARGE_FULL_PRICE
            "without_proration", "no_proration" -> BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.ReplacementMode.WITHOUT_PRORATION
            "deferred" -> BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.ReplacementMode.DEFERRED
            "charge_prorated_price", "prorated_price" -> BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.ReplacementMode.CHARGE_PRORATED_PRICE
            else -> BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams.ReplacementMode.WITH_TIME_PRORATION
        }
    }

    private fun formattedPlayPrice(product: SubscriptionProductConfig): String? {
        val details = productDetails[productKey(product.productId.trim(), product.billingProductType())]
            ?: productDetails[product.productId.trim()]
            ?: return null
        if (product.billingProductType() == ProductType.SUBS) {
            val offer = details.subscriptionOfferDetails.orEmpty().firstOrNull { candidate ->
                (product.basePlanId.isNullOrBlank() || candidate.basePlanId == product.basePlanId) &&
                    (product.offerId.isNullOrBlank() || candidate.offerId == product.offerId)
            } ?: details.subscriptionOfferDetails.orEmpty().firstOrNull { candidate ->
                product.basePlanId.isNullOrBlank() || candidate.basePlanId == product.basePlanId
            }
            return offer?.pricingPhases?.pricingPhaseList?.lastOrNull()?.formattedPrice?.takeIf(String::isNotBlank)
        }
        return runCatching {
            val oneTime = details.javaClass.methods.firstOrNull { it.name == "getOneTimePurchaseOfferDetails" }?.invoke(details)
            oneTime?.javaClass?.methods?.firstOrNull { it.name == "getFormattedPrice" }?.invoke(oneTime) as? String
        }.getOrNull()?.takeIf(String::isNotBlank)
    }

    private fun formattedConfiguredPrice(product: SubscriptionProductConfig): String? {
        val price = product.price ?: return null
        val amount = "%.2f".format(java.util.Locale.US, price)
        return product.currency?.takeIf { it.isNotBlank() }?.let { "$it $amount" } ?: amount
    }

    private fun queryPurchases(client: BillingClient, productType: String, onComplete: (Boolean, List<Purchase>) -> Unit) {
        client.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder().setProductType(productType).build(),
        ) { result, purchases ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                lastBillingMessage = result.debugMessage
                onComplete(false, emptyList())
                return@queryPurchasesAsync
            }
            purchases.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }.forEach { purchase ->
                purchase.products.forEach { activePurchases[it.trim()] = purchase }
            }
            onComplete(true, purchases)
        }
    }

    private fun ownedProductIds(): Set<String> = repositoryProvider()?.ownedProductIds().orEmpty()

    private fun recordPlayOwnership(purchase: Purchase, product: SubscriptionProductConfig? = null) {
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return
        val productIds = purchase.products.map(String::trim).filter(String::isNotBlank)
        val nonConsumableIds = productIds.filterNot { productId ->
            configProvider().subscriptions.products.firstOrNull { it.productId.trim() == productId }?.isConsumable() == true
        }
        if (nonConsumableIds.isEmpty()) return
        product?.let {
            val repository = repositoryProvider()
            val existingProduct = repository?.activeProductId()
            val existingBasePlan = repository?.activeBasePlanId()
            val planChanged = existingProduct != it.productId.trim() || existingBasePlan != it.basePlanId
            repository?.saveActivePlan(it.productId.trim(), it.basePlanId, it.offerId)
            if (repository != null && (planChanged || repository.activeFormattedPrice().isNullOrBlank())) {
                repository.saveActivePlanPrice(formattedPlayPrice(it) ?: formattedConfiguredPrice(it))
            }
        }
        savePlayOwnership(ownedProductIds() + nonConsumableIds)
    }

    private fun replacePlayOwnership(purchases: List<Purchase>) {
        val validProductIds = purchases
            .filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
            .filter { purchase ->
                GooglePlaySignatureValidator.verify(googlePlayLicenseKey(), purchase.originalJson, purchase.signature) != false
            }
            .flatMap { it.products }
            .map(String::trim)
            .filter(String::isNotBlank)
            .filterNot { productId ->
                configProvider().subscriptions.products.firstOrNull { it.productId.trim() == productId }?.isConsumable() == true
            }
            .toSet()
        savePlayOwnership(validProductIds)
    }

    private fun savePlayOwnership(productIds: Set<String>) {
        val wasAdFree = isAdFree()
        val removesAds = configProvider().subscriptions.products.any { product ->
            product.productId.trim() in productIds && product.removesAds
        }
        repositoryProvider()?.savePlayOwnership(productIds, removesAds)
        val isAdFree = isAdFree()
        if (wasAdFree != isAdFree) {
            mainHandler.post { onEntitlementChanged(isAdFree) }
        }
    }

    private fun addPendingPurchaseCallback(productId: String, callback: (BillingResult) -> Unit) {
        val key = productId.trim()
        if (key.isBlank()) return
        pendingPurchaseCallbacks.getOrPut(key) { CopyOnWriteArrayList() }.add(callback)
    }

    private fun removePendingPurchaseCallback(productId: String, callback: (BillingResult) -> Unit) {
        val key = productId.trim()
        val callbacks = pendingPurchaseCallbacks[key] ?: return
        callbacks.remove(callback)
        if (callbacks.isEmpty()) {
            pendingPurchaseCallbacks.remove(key)
            pendingProductSelections.remove(key)
            if (repositoryProvider()?.pendingProductId() == key) {
                repositoryProvider()?.clearPendingPlan()
            }
        }
    }

    private fun completePendingPurchase(productId: String, result: BillingResult) {
        val callbacks = pendingPurchaseCallbacks.remove(productId.trim()).orEmpty()
        if (callbacks.isEmpty()) return
        mainHandler.post {
            callbacks.forEach { callback ->
                runCatching { callback(result) }.onFailure { error ->
                    SDKTelemetry.recordNonFatal(error, mapOf("operation" to "purchase_completion_callback"))
                }
            }
        }
    }

    private fun completeAllPendingPurchases(result: BillingResult) {
        val callbacks = pendingPurchaseCallbacks.values.flatMap { it.toList() }
        pendingPurchaseCallbacks.clear()
        pendingProductSelections.clear()
        repositoryProvider()?.clearPendingPlan()
        if (callbacks.isEmpty()) return
        mainHandler.post {
            callbacks.forEach { callback ->
                runCatching { callback(result) }.onFailure { error ->
                    SDKTelemetry.recordNonFatal(error, mapOf("operation" to "purchase_completion_callback"))
                }
            }
        }
    }

    private fun failedResult(code: Int, message: String): BillingResult {
        lastBillingMessage = message
        SDKTelemetry.track("purchase_flow_failed", mapOf("response_code" to code, "message" to message))
        return BillingResult.newBuilder()
            .setResponseCode(code)
            .setDebugMessage(message)
            .build()
    }

    private fun BillingResult.shouldRetryAfterProductRefresh(): Boolean {
        return responseCode == BillingClient.BillingResponseCode.ERROR ||
            responseCode == BillingClient.BillingResponseCode.ITEM_UNAVAILABLE ||
            responseCode == BillingClient.BillingResponseCode.SERVICE_DISCONNECTED
    }

    private fun productKey(productId: String, productType: String): String = "$productType:$productId"

    private fun SubscriptionProductConfig.isGooglePlayStore(): Boolean {
        val normalizedStore = store.trim().lowercase()
        if (normalizedStore.isBlank()) {
            return true
        }
        return when (store.trim().lowercase()) {
            "google_play", "google-play", "google play", "play", "play_store", "google" -> true
            else -> false
        }
    }

    private fun SubscriptionProductConfig.billingProductType(): String {
        val configured = productType.ifBlank {
            metadata["product_type"]?.toString().orEmpty()
        }.trim().lowercase()

        return when (configured) {
            "inapp", "in_app", "one_time", "one-time", "one_time_product", "iap", "consumable", "non_consumable" -> ProductType.INAPP
            else -> if (billingPeriod == "lifetime") ProductType.INAPP else ProductType.SUBS
        }
    }

    private fun SubscriptionProductConfig.isConsumable(): Boolean {
        return when (val value = metadata["consumable"]) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> value.equals("true", ignoreCase = true) || value == "1" || value.equals("yes", ignoreCase = true)
            else -> false
        }
    }

    private fun oneTimeOfferToken(details: ProductDetails, desiredOfferId: String?): String? {
        return runCatching {
            val method = details.javaClass.methods.firstOrNull { it.name == "getOneTimePurchaseOfferDetailsList" }
                ?: return@runCatching null
            val offers = method.invoke(details) as? Iterable<*> ?: return@runCatching null
            offers.firstNotNullOfOrNull { offer ->
                val offerId = runCatching {
                    offer?.javaClass?.methods?.firstOrNull { it.name == "getOfferId" }?.invoke(offer) as? String
                }.getOrNull()
                val purchaseOptionId = runCatching {
                    offer?.javaClass?.methods?.firstOrNull { it.name == "getPurchaseOptionId" }?.invoke(offer) as? String
                }.getOrNull()
                val matches = desiredOfferId.isNullOrBlank() ||
                    offerId == desiredOfferId ||
                    purchaseOptionId == desiredOfferId
                if (!matches) null else runCatching {
                    offer?.javaClass?.methods?.firstOrNull { it.name == "getOfferToken" }?.invoke(offer) as? String
                }.getOrNull()
            }
        }.getOrNull()
    }

    private fun billingLaunchFailureMessage(
        result: BillingResult,
        adminProduct: SubscriptionProductConfig,
        details: ProductDetails,
    ): String {
        val offers = details.subscriptionOfferDetails.orEmpty()
        val availableBasePlans = offers.mapNotNull { it.basePlanId.takeIf(String::isNotBlank) }.distinct()
        val availableOffers = offers.mapNotNull { it.offerId?.takeIf(String::isNotBlank) }.distinct()
        val googleMessage = result.debugMessage.takeIf { it.isNotBlank() }
        return googleMessage ?: buildString {
            append("Google Play Billing could not launch purchase for ")
            append(adminProduct.productId.trim())
            append(". Response code ")
            append(result.responseCode)
            append(". Admin base plan: ")
            append(adminProduct.basePlanId ?: "-")
            append(", offer: ")
            append(adminProduct.offerId ?: "-")
            append(". Play base plans returned: ")
            append(availableBasePlans.joinToString().ifBlank { "-" })
            append(". Play offers returned: ")
            append(availableOffers.joinToString().ifBlank { "-" })
            append(". Confirm app is installed from Play/internal testing with the same package and signing key.")
        }
    }

    private fun logUnfetchedProducts(detailsResult: Any) {
        runCatching {
            val method = detailsResult.javaClass.methods.firstOrNull { it.name == "getUnfetchedProductList" }
                ?: return
            val unfetched = method.invoke(detailsResult) as? Iterable<*> ?: return
            val messages = unfetched.mapNotNull { item ->
                val productId = item?.javaClass?.methods?.firstOrNull { it.name == "getProductId" }?.invoke(item) as? String
                val statusCode = item?.javaClass?.methods?.firstOrNull { it.name == "getStatusCode" }?.invoke(item)
                val debugMessage = item?.javaClass?.methods?.firstOrNull { it.name == "getDebugMessage" }?.invoke(item) as? String
                productId?.let { "$it: $statusCode ${debugMessage.orEmpty()}".trim() }
            }
            if (messages.isNotEmpty()) {
                lastBillingMessage = "Unfetched Google Play products: ${messages.joinToString("; ")}"
                SDKTelemetry.track("billing_products_unfetched", mapOf("message" to lastBillingMessage.orEmpty()))
            }
        }
    }

    private fun googlePlayLicenseKey(): String? {
        val app = configProvider().app
        return listOf(
            app["google_play_license_key"],
            app["play_license_key"],
            app["googlePlayLicenseKey"],
        ).firstNotNullOfOrNull { value ->
            value?.toString()?.replace("\\s".toRegex(), "")?.takeIf { it.isNotBlank() }
        }
    }

    private fun purchasePrimaryColor(): Int {
        val app = configProvider().app
        val colors = app["colors"] as? Map<*, *>
        val colorValue = listOf(
            colors?.get("primary"),
            colors?.get("primary_color"),
            app["primary_color"],
            app["primaryColor"],
        ).firstNotNullOfOrNull { it?.toString()?.takeIf(String::isNotBlank) }
        return runCatching { Color.parseColor(colorValue ?: "#2563EB") }.getOrDefault(Color.rgb(37, 99, 235))
    }

    private fun drainReadyCallbacks() {
        val callbacks = readyCallbacks.toList()
        readyCallbacks.clear()
        callbacks.forEach { callback ->
            runCatching { callback() }
        }
    }
}
