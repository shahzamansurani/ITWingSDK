package com.itwingtech.itwingsdk.ads

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest
import com.google.android.libraries.ads.mobile.sdk.common.AdValue
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAd
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAdEventCallback
import com.google.android.libraries.ads.mobile.sdk.rewarded.RewardedAdPreloader
import com.itwingtech.itwingsdk.core.AdPlacementConfig
import com.itwingtech.itwingsdk.core.ITWingConfig
import com.itwingtech.itwingsdk.core.ITWingSDK
import com.itwingtech.itwingsdk.utils.NetworkState
import com.itwingtech.itwingsdk.utils.runOnMain
import com.itwingtech.itwingsdk.utils.safeCallback
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class RewardedManager(
    private val configProvider: () -> ITWingConfig,
    private val frequency: FrequencyController,
    private val adMobReadyProvider: () -> Boolean = { true },
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val preloaderKeys = ConcurrentHashMap<String, String>()
    /**
     * Rewarded ads are loaded directly rather than relying only on the next-gen
     * preloader.  The preloader can report NoFill without exposing a usable
     * rewarded instance even when the normal rewarded request can succeed.
     */
    private val directlyLoadedAds = ConcurrentHashMap<String, RewardedAd>()
    private val directLoadInFlight = ConcurrentHashMap<String, Boolean>()
    private val lastLoadAttemptAt = ConcurrentHashMap<String, Long>()
    private val activeShowRequests = ConcurrentHashMap<String, Boolean>()
    private val customRenderer = CustomFullscreenAdRenderer()
    private val minLoadIntervalMs = 20_000L

    fun preloadAll(activity: Activity) {
        val config = configProvider()
        config.ads.placements
            .filter {
                config.ads.globalEnabled &&
                    it.enabled &&
                    it.format == "rewarded" &&
                    it.metadata["preload_on_start"].isTruthy()
            }
            .forEach { preload(activity, it.name) }
    }

    fun preload(activity: Activity, placementName: String) {
        load(activity, placementName, forceRequest = false)
    }

    fun load(activity: Activity, placementName: String, forceRequest: Boolean = false) {
        val config = configProvider()
        if (!config.ads.globalEnabled) return

        if (!NetworkState.isOnline(activity)) return

        val placement = config.ads.placements.firstOrNull {
            it.name == placementName && it.enabled && it.format == "rewarded"
        } ?: return

        // Admin delivery mode is authoritative.  Never request AdMob for an
        // explicitly custom-only placement, even if stale AdMob units are
        // still present in an older cached config.
        if (placement.deliveryMode() == "disabled") return
        if (placement.deliveryMode() == "custom_only") {
            if (customRenderer.canRender(placement)) customRenderer.preload(activity, placement)
            else AdEventTracker.log("ad_custom_unavailable", placement, mapOf("reason" to "custom_only_without_creative"))
            return
        }

        // A custom creative is a fallback by default.  Only render it before
        // AdMob when the placement is explicitly configured as custom-only or
        // there is no usable AdMob unit.  The previous unconditional check
        // made every placement with a custom creative bypass real rewarded ads.
        if (placement.shouldRenderCustomBeforeAdMob() && customRenderer.canRender(placement)) {
            customRenderer.preload(activity, placement)
            return
        }

        if (!runCatching { adMobReadyProvider() }.getOrDefault(false)) {
            AdEventTracker.log("ad_load_deferred", placement, mapOf("reason" to "gma_initialization_in_progress"))
            return
        }

        val unit = placement.adMobUnitOrNull() ?: return
        if (!canStartLoad(placementName, placement, forceRequest)) return
        val request = AdRequest.Builder(unit.adUnitId).build()
        AdEventTracker.log("ad_load_requested", placement, mapOf("provider" to "admob", "request_reason" to "preload"))
        startPreloader(placementName, placement, unit.adUnitId, request)
    }

    fun show(
        activity: Activity,
        placementName: String,
        onReward: () -> Unit,
        onComplete: () -> Unit = {},
        onUnavailableOrSkipped: () -> Unit = {},
        showIntro: Boolean = true,
    ) {
        if (!activity.isUsable()) {
            safeCallback(onUnavailableOrSkipped)
            return
        }
        val config = configProvider()
        if (!NetworkState.isOnline(activity)) {
            AdFailureDialog.show(activity, config.adPrimaryColor(), NetworkState.offlineMessage())
            safeCallback(onUnavailableOrSkipped)
            return
        }

        if (!config.ads.globalEnabled) {
            AdFailureDialog.show(activity, config.adPrimaryColor(), "Rewarded ads are disabled for this app.")
            safeCallback(onUnavailableOrSkipped)
            return
        }

        val placement = config.ads.placements.firstOrNull {
            it.name == placementName && it.enabled && it.format == "rewarded"
        }

        if (placement == null) {
            AdFailureDialog.show(
                activity,
                config.adPrimaryColor(),
                "The rewarded placement '$placementName' is missing or disabled.",
            )
            safeCallback(onUnavailableOrSkipped)
            return
        }

        if (placement.deliveryMode() == "disabled") {
            AdFailureDialog.show(activity, config.adPrimaryColor(), "Rewarded ads are disabled for this placement.")
            safeCallback(onUnavailableOrSkipped)
            return
        }
        if (placement.deliveryMode() == "custom_only" && !customRenderer.canRender(placement)) {
            AdFailureDialog.show(activity, config.adPrimaryColor(), "No custom rewarded ad is configured for this placement.")
            safeCallback(onUnavailableOrSkipped)
            return
        }

        if (!frequency.canShow(placement)) {
            AdEventTracker.log("ad_frequency_capped", placement)
            AdFailureDialog.show(activity, config.adPrimaryColor(), "This ad reached its display limit. Please try again later.")
            safeCallback(onUnavailableOrSkipped)
            return
        }

        val hasAdMobUnit = placement.deliveryMode() != "custom_only" && placement.adMobUnitOrNull() != null
        val hasCustomPrimary = placement.shouldRenderCustomBeforeAdMob() && customRenderer.canRender(placement)
        if (!hasAdMobUnit && !hasCustomPrimary) {
            AdFailureDialog.show(activity, config.adPrimaryColor(), "No valid AdMob unit is configured for this rewarded placement.")
            safeCallback(onUnavailableOrSkipped)
            return
        }
        if (activeShowRequests.putIfAbsent(placementName, true) != null) {
            AdEventTracker.log("ad_suppressed", placement, mapOf("reason" to "show_already_in_progress"))
            safeCallback(onUnavailableOrSkipped)
            return
        }
        val guardedReward = { safeCallback(onReward) }
        val guardedComplete = {
            activeShowRequests.remove(placementName)
            safeCallback(onComplete)
        }
        val guardedUnavailable = {
            activeShowRequests.remove(placementName)
            safeCallback(onUnavailableOrSkipped)
        }

        val showAd = showAd@{
            AdEventTracker.log("ad_show_requested", placement)
            if (placement.shouldRenderCustomBeforeAdMob() && customRenderer.canRender(placement)) {
                val customRewardEarned = AtomicBoolean(false)
                val shown = customRenderer.show(activity, placement, reward = {
                    AdEventTracker.log("ad_reward_earned", placement)
                    customRewardEarned.set(true)
                }, onComplete = {
                    AdEventTracker.log("ad_dismissed", placement)
                    InlineAdSafetyGate.arm("rewarded", placement.name)
                    preloadAfterShowIfEnabled(activity, placementName, placement)
                    if (customRewardEarned.get()) {
                        guardedReward()
                        guardedComplete()
                    } else {
                        guardedUnavailable()
                    }
                })
                if (!shown) {
                    AdEventTracker.log("ad_suppressed", placement, mapOf("reason" to "fullscreen_ad_active"))
                    showFailure(activity, placementName, placement, "Another full-screen ad is already showing.", guardedReward, guardedComplete, guardedUnavailable)
                } else {
                    AdEventTracker.log("ad_show_started", placement)
                    frequency.markShown(placement)
                    AdEventTracker.log("ad_impression", placement)
                }
                    return@showAd
            }

            val ad = pollPreloadedAd(placementName)
            if (ad == null) {
                load(activity, placementName, forceRequest = true)
                waitForAdAndShow(activity, placementName, guardedReward, guardedComplete, guardedUnavailable)
                return@showAd
            }

            presentAd(activity, placementName, placement, ad, guardedReward, guardedComplete, guardedUnavailable)
        }

        if (showIntro) {
            RewardedIntroDialog.show(activity, placement, config.adPrimaryColor(), onSkip = {
                AdEventTracker.log("ad_opt_out", placement)
                guardedUnavailable()
            }, onBuyPremium = {
                guardedUnavailable()
                ITWingSDK.showPurchaseDialog(activity)
            }, onWatch = { showAd() })
        } else {
            showAd()
        }
    }

    fun clearAll() {
        preloaderKeys.values.forEach { RewardedAdPreloader.destroy(it) }
        preloaderKeys.clear()
        directlyLoadedAds.clear()
        directLoadInFlight.clear()
    }

    private fun presentAd(
        activity: Activity,
        placementName: String,
        placement: AdPlacementConfig,
        ad: RewardedAd,
        onReward: () -> Unit,
        onComplete: () -> Unit,
        onUnavailableOrSkipped: () -> Unit,
    ) {
        val completion = FullscreenCompletion(onComplete)
        val rewardEarned = AtomicBoolean(false)
        val fullscreenOwner = FullscreenAdState.tryBegin("rewarded", placement.name)
        if (fullscreenOwner == null) {
            AdEventTracker.log("ad_suppressed", placement, mapOf("reason" to "fullscreen_ad_active"))
            showFailure(activity, placementName, placement, "Another full-screen ad is already showing.", onReward, onComplete, onUnavailableOrSkipped)
            return
        }
        AdEventTracker.log("ad_show_started", placement)
        ad.adEventCallback = object : RewardedAdEventCallback {
            override fun onAdShowedFullScreenContent() {
                frequency.markShown(placement)
                AdEventTracker.log("ad_impression", placement)
            }

            override fun onAdDismissedFullScreenContent() {
                AdEventTracker.log("ad_dismissed", placement)
                InlineAdSafetyGate.arm("rewarded", placement.name)
                preloadAfterShowIfEnabled(activity, placementName, placement)
                FullscreenAdState.end(fullscreenOwner)
                if (rewardEarned.get()) {
                    safeCallback(onReward)
                    completion.complete()
                } else {
                    safeCallback(onUnavailableOrSkipped)
                }
            }

            override fun onAdFailedToShowFullScreenContent(
                fullScreenContentError: FullScreenContentError,
            ) {
                AdEventTracker.log("ad_show_failed", placement, mapOf("message" to fullScreenContentError.message))
                FullscreenAdState.end(fullscreenOwner)
                if (!showCustomFallback(activity, placement, onReward, onComplete)) {
                    showFailure(activity, placementName, placement, fullScreenContentError.message, onReward, onComplete, onUnavailableOrSkipped)
                }
            }

            override fun onAdPaid(adValue: AdValue) {
                AdEventTracker.log(
                    "ad_paid",
                    placement,
                    mapOf(
                        "revenue_micros" to adValue.valueMicros,
                        "currency" to adValue.currencyCode,
                        "precision" to adValue.precisionType,
                        "ad_unit_id" to (placement.units.firstOrNull { it.network == "admob" }?.adUnitId ?: ""),
                    ),
                )
            }
        }

        runOnMain {
            if (!activity.isUsable()) {
                FullscreenAdState.end(fullscreenOwner)
                safeCallback(onUnavailableOrSkipped)
                return@runOnMain
            }
            runCatching {
                ad.show(activity) {
                    AdEventTracker.log("ad_reward_earned", placement)
                    rewardEarned.set(true)
                }
            }.onFailure {
                AdEventTracker.log("ad_show_failed", placement, mapOf("message" to (it.message ?: "show_exception")))
                FullscreenAdState.end(fullscreenOwner)
                showFailure(activity, placementName, placement, it.message ?: "The rewarded ad could not be opened.", onReward, onComplete, onUnavailableOrSkipped)
            }
        }
    }

    private fun startPreloader(
        placementName: String,
        placement: AdPlacementConfig,
        adUnitId: String,
        request: AdRequest,
    ) {
        if (directlyLoadedAds.containsKey(placementName) || directLoadInFlight.putIfAbsent(placementName, true) != null) return

        runCatching {
            // Use the normal rewarded request API for the user-facing path.
            // This avoids the next-gen preloader returning NoFill while a
            // standard rewarded request is still available for the device.
            RewardedAd.load(request, object : com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback<RewardedAd> {
                override fun onAdLoaded(ad: RewardedAd) {
                    // Ignore a late callback after the loading dialog timed
                    // out and the request was explicitly cleared.
                    if (directLoadInFlight.remove(placementName) == null) return
                    directlyLoadedAds[placementName] = ad
                    AdEventTracker.log(
                        "ad_loaded",
                        placement,
                        mapOf("provider" to "admob", "request_path" to "direct_rewarded_load"),
                    )
                }

                override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                    directLoadInFlight.remove(placementName)
                    AdEventTracker.log(
                        "rewarded_load_failed",
                        placement,
                        mapOf(
                            "provider" to "admob",
                            "request_path" to "direct_rewarded_load",
                            "code" to loadAdError.code.toString(),
                            "message" to loadAdError.message,
                        ),
                    )
                }
            })
        }.onFailure {
            directLoadInFlight.remove(placementName)
            AdEventTracker.log(
                "rewarded_load_failed",
                placement,
                mapOf("provider" to "admob", "request_path" to "direct_rewarded_load", "message" to (it.message ?: "load_exception")),
            )
        }
    }

    private fun pollPreloadedAd(placementName: String): RewardedAd? {
        directlyLoadedAds.remove(placementName)?.let { return it }
        val key = preloaderKeys[placementName] ?: return null
        val ad = runCatching { RewardedAdPreloader.pollAd(key) }.getOrNull()
        if (ad != null) {
            preloaderKeys.remove(placementName)
            runCatching { RewardedAdPreloader.destroy(key) }
        }
        return ad
    }

    private fun waitForAdAndShow(
        activity: Activity,
        placementName: String,
        onReward: () -> Unit,
        onComplete: () -> Unit,
        onUnavailableOrSkipped: () -> Unit,
    ) {
        val loadingDialog = AdLoadingDialog(activity)
        val app = configProvider().app
        val timeoutMs = (app["loading_ad_timeout_ms"] as? Number)?.toLong() ?: 7000L
        val lottieUrl = app["loading_lottie_url"] as? String
        var loadRequested = runCatching { adMobReadyProvider() }.getOrDefault(false)
        // Do not spend the ad-load timeout while Google Mobile Ads is still
        // initializing.  Falling back during that window made the custom
        // creative appear on cold starts even though AdMob had not yet had a
        // chance to service the rewarded request.
        var requestStartedAt = if (loadRequested) System.currentTimeMillis() else 0L
        loadingDialog.show(lottieUrl)

        fun poll() {
            if (!activity.isUsable()) {
                loadingDialog.dismiss()
                safeCallback(onUnavailableOrSkipped)
                return
            }
            if (!NetworkState.isOnline(activity)) {
                loadingDialog.dismiss()
                val placement = configProvider().ads.placements.firstOrNull { it.name == placementName }
                if (placement != null) {
                    showFailure(activity, placementName, placement, NetworkState.offlineMessage(), onReward, onComplete, onUnavailableOrSkipped)
                } else {
                    safeCallback(onUnavailableOrSkipped)
                }
                return
            }
            val ad = pollPreloadedAd(placementName)
            if (ad != null) {
                loadingDialog.dismiss()
                val placement = configProvider().ads.placements.firstOrNull {
                    it.name == placementName && it.enabled && it.format == "rewarded"
                }
                if (placement == null) {
                    AdFailureDialog.show(activity, configProvider().adPrimaryColor(), "The rewarded placement is no longer available.")
                    safeCallback(onUnavailableOrSkipped)
                    return
                } else {
                    presentAd(activity, placementName, placement, ad, onReward, onComplete, onUnavailableOrSkipped)
                }
                return
            }

            // If the user tapped before Google Mobile Ads finished startup,
            // retry the real AdMob request as soon as initialization becomes
            // ready instead of waiting out the timeout and silently falling
            // through to the custom creative.
            if (!loadRequested && runCatching { adMobReadyProvider() }.getOrDefault(false)) {
                load(activity, placementName, forceRequest = true)
                loadRequested = true
                requestStartedAt = System.currentTimeMillis()
            }

            if (loadRequested && requestStartedAt > 0L && System.currentTimeMillis() - requestStartedAt >= timeoutMs) {
                loadingDialog.dismiss()
                clearPreloader(placementName)
                val placement = configProvider().ads.placements.firstOrNull { it.name == placementName }
                if (placement != null) {
                    if (!showCustomFallback(activity, placement, onReward, onComplete)) {
                        showFailure(activity, placementName, placement, "The ad did not load within ${timeoutMs / 1000} seconds. Check your connection and try again.", onReward, onComplete, onUnavailableOrSkipped)
                    }
                } else {
                    safeCallback(onUnavailableOrSkipped)
                }
                return
            }

            mainHandler.postDelayed({ poll() }, 150L)
        }

        mainHandler.postDelayed({ poll() }, 150L)
    }

    private fun showCustomFallback(
        activity: Activity,
        placement: AdPlacementConfig,
        onReward: () -> Unit,
        onComplete: () -> Unit,
    ): Boolean {
        val fallback = configProvider().placementWithCustomFallback(placement) ?: return false
        return customRenderer.show(activity, fallback, reward = {
            safeCallback(onReward)
        }, onComplete = {
            frequency.markShown(placement)
            safeCallback(onComplete)
        })
    }

    private fun showFailure(
        activity: Activity,
        placementName: String,
        placement: AdPlacementConfig,
        reason: String,
        onReward: () -> Unit,
        onComplete: () -> Unit,
        onUnavailableOrSkipped: () -> Unit,
    ) {
        AdFailureDialog.show(activity, configProvider().adPrimaryColor(), reason) {
            restartPreloader(activity, placementName)
            waitForAdAndShow(activity, placementName, onReward, onComplete, onUnavailableOrSkipped)
        }
        safeCallback(onUnavailableOrSkipped)
        AdEventTracker.log("ad_retry_offered", placement, mapOf("reason" to reason))
    }

    private fun restartPreloader(activity: Activity, placementName: String) {
        clearPreloader(placementName)
        lastLoadAttemptAt.remove(placementName)
        load(activity, placementName, forceRequest = true)
    }

    private fun clearPreloader(placementName: String) {
        preloaderKeys.remove(placementName)?.let { RewardedAdPreloader.destroy(it) }
        directlyLoadedAds.remove(placementName)
    }

    private fun preloadAfterShowIfEnabled(
        activity: Activity,
        placementName: String,
        placement: AdPlacementConfig,
    ) {
        if (placement.metadata["preload_after_show"].isTruthy()) {
            preload(activity, placementName)
        }
    }

    private fun canStartLoad(placementName: String, placement: AdPlacementConfig, forceRequest: Boolean = false): Boolean {
        if (forceRequest) {
            lastLoadAttemptAt[placementName] = SystemClock.elapsedRealtime()
            return true
        }
        val now = SystemClock.elapsedRealtime()
        val previous = lastLoadAttemptAt[placementName] ?: 0L
        if (now - previous < minLoadIntervalMs) {
            AdEventTracker.log("ad_load_throttled", placement, mapOf("cooldown_ms" to minLoadIntervalMs))
            return false
        }
        lastLoadAttemptAt[placementName] = now
        return true
    }

    private fun Activity.isUsable(): Boolean = !isFinishing && !isDestroyed

    private fun Any?.isTruthy(): Boolean {
        return when (this) {
            is Boolean -> this
            is String -> equals("true", ignoreCase = true) || this == "1"
            is Number -> toInt() != 0
            else -> false
        }
    }
}
