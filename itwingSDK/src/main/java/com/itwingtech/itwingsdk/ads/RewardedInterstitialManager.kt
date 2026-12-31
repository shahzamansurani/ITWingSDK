package com.itwingtech.itwingsdk.ads

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.google.android.libraries.ads.mobile.sdk.common.AdRequest
import com.google.android.libraries.ads.mobile.sdk.common.AdValue
import com.google.android.libraries.ads.mobile.sdk.common.FullScreenContentError
import com.google.android.libraries.ads.mobile.sdk.common.LoadAdError
import com.google.android.libraries.ads.mobile.sdk.rewardedinterstitial.RewardedInterstitialAd
import com.google.android.libraries.ads.mobile.sdk.rewardedinterstitial.RewardedInterstitialAdEventCallback
import com.itwingtech.itwingsdk.core.AdPlacementConfig
import com.itwingtech.itwingsdk.core.ITWingConfig
import com.itwingtech.itwingsdk.core.ITWingSDK
import com.itwingtech.itwingsdk.utils.NetworkState
import com.itwingtech.itwingsdk.utils.runOnMain
import com.itwingtech.itwingsdk.utils.safeCallback
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class RewardedInterstitialManager(
    private val configProvider: () -> ITWingConfig,
    private val frequency: FrequencyController,
    private val adMobReadyProvider: () -> Boolean = { true },
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val directlyLoadedAds = ConcurrentHashMap<String, RewardedInterstitialAd>()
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
                    it.format == "rewarded_interstitial" &&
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
            it.name == placementName && it.enabled && it.format == "rewarded_interstitial"
        } ?: return

        // Admin delivery mode is authoritative, including when a cached
        // config still contains an old AdMob unit.
        if (placement.deliveryMode() == "disabled") return
        if (placement.deliveryMode() == "custom_only") {
            if (customRenderer.canRender(placement)) customRenderer.preload(activity, placement)
            else AdEventTracker.log("ad_custom_unavailable", placement, mapOf("reason" to "custom_only_without_creative"))
            return
        }

        // Keep custom campaigns as a fallback unless admin explicitly selects
        // custom-only (or no AdMob unit exists).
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
    ) {
        if (!activity.isUsable()) {
            return
        }
        val config = configProvider()
        if (!NetworkState.isOnline(activity)) {
            AdFailureDialog.show(activity, config.adPrimaryColor(), NetworkState.offlineMessage())
            return
        }

        if (!config.ads.globalEnabled) {
            AdFailureDialog.show(activity, config.adPrimaryColor(), "Rewarded interstitial ads are disabled for this app.")
            return
        }

        val placement = config.ads.placements.firstOrNull {
            it.name == placementName && it.enabled && it.format == "rewarded_interstitial"
        }

        if (placement == null) {
            AdFailureDialog.show(
                activity,
                config.adPrimaryColor(),
                "The rewarded interstitial placement '$placementName' is missing or disabled.",
            )
            return
        }

        if (placement.deliveryMode() == "disabled") {
            AdFailureDialog.show(activity, config.adPrimaryColor(), "Rewarded interstitial ads are disabled for this placement.")
            return
        }
        if (placement.deliveryMode() == "custom_only" && !customRenderer.canRender(placement)) {
            AdFailureDialog.show(activity, config.adPrimaryColor(), "No custom rewarded interstitial ad is configured for this placement.")
            return
        }

        if (!frequency.canShow(placement)) {
            AdEventTracker.log("ad_frequency_capped", placement)
            AdFailureDialog.show(activity, config.adPrimaryColor(), "This ad reached its display interval or frequency limit. Please try again later.")
            return
        }

        val hasAdMobUnit = placement.deliveryMode() != "custom_only" && placement.adMobUnitOrNull() != null
        val hasCustomPrimary = placement.shouldRenderCustomBeforeAdMob() && customRenderer.canRender(placement)
        if (!hasAdMobUnit && !hasCustomPrimary) {
            AdFailureDialog.show(activity, config.adPrimaryColor(), "No valid AdMob unit is configured for this rewarded interstitial placement.")
            return
        }
        if (activeShowRequests.putIfAbsent(placementName, true) != null) {
            AdEventTracker.log("ad_suppressed", placement, mapOf("reason" to "show_already_in_progress"))
            return
        }
        val guardedReward = { safeCallback(onReward) }
        val guardedComplete = {
            activeShowRequests.remove(placementName)
            safeCallback(onComplete)
        }
        val guardedCancel = {
            activeShowRequests.remove(placementName)
        }

        if (placement.shouldRenderCustomBeforeAdMob() && customRenderer.canRender(placement)) {
            RewardedIntroDialog.show(activity, placement, config.adPrimaryColor(), onSkip = {
                AdEventTracker.log("ad_opt_out", placement)
                guardedCancel()
            }, onBuyPremium = {
                guardedCancel()
                ITWingSDK.showPurchaseDialog(activity)
            }, onWatch = {
                AdEventTracker.log("ad_show_requested", placement)
                val customRewardEarned = AtomicBoolean(false)
                val shown = customRenderer.show(activity, placement, reward = {
                    AdEventTracker.log("ad_reward_earned", placement)
                    customRewardEarned.set(true)
                }, onComplete = {
                    AdEventTracker.log("ad_dismissed", placement)
                    InlineAdSafetyGate.arm("rewarded_interstitial", placement.name)
                    preloadAfterShowIfEnabled(activity, placementName, placement)
                    if (customRewardEarned.get()) {
                        guardedReward()
                        guardedComplete()
                    } else {
                        guardedCancel()
                    }
                })
                if (!shown) {
                    AdEventTracker.log("ad_suppressed", placement, mapOf("reason" to "fullscreen_ad_active"))
                    showFailure(activity, placementName, placement, "Another full-screen ad is already showing.", guardedReward, guardedComplete)
                    guardedCancel()
                } else {
                    AdEventTracker.log("ad_show_started", placement)
                    frequency.markShown(placement)
                    AdEventTracker.log("ad_impression", placement)
                }
            })
            return
        }

        RewardedIntroDialog.show(activity, placement, config.adPrimaryColor(), onSkip = {
            AdEventTracker.log("ad_opt_out", placement)
            guardedCancel()
        }, onBuyPremium = {
            guardedCancel()
            ITWingSDK.showPurchaseDialog(activity)
        }, onWatch = {
            AdEventTracker.log("ad_show_requested", placement)
            val ad = pollPreloadedAd(placementName)
            if (ad == null) {
                load(activity, placementName, forceRequest = true)
                waitForAdAndShow(activity, placementName, guardedReward, guardedComplete)
                return@show
            }

            presentAd(activity, placementName, placement, ad, guardedReward, guardedComplete)
        })
    }

    fun clearAll() {
        directlyLoadedAds.clear()
        directLoadInFlight.clear()
    }

    private fun presentAd(
        activity: Activity,
        placementName: String,
        placement: AdPlacementConfig,
        ad: RewardedInterstitialAd,
        onReward: () -> Unit,
        onComplete: () -> Unit,
    ) {
        val completion = FullscreenCompletion(onComplete)
        val rewardEarned = AtomicBoolean(false)
        val fullscreenOwner = FullscreenAdState.tryBegin("rewarded_interstitial", placement.name)
        if (fullscreenOwner == null) {
            AdEventTracker.log("ad_suppressed", placement, mapOf("reason" to "fullscreen_ad_active"))
            showFailure(activity, placementName, placement, "Another full-screen ad is already showing.", onReward, onComplete)
            return
        }
        AdEventTracker.log("ad_show_started", placement)
        ad.adEventCallback = object : RewardedInterstitialAdEventCallback {
            override fun onAdShowedFullScreenContent() {
                frequency.markShown(placement)
                AdEventTracker.log("ad_impression", placement)
            }

            override fun onAdDismissedFullScreenContent() {
                AdEventTracker.log("ad_dismissed", placement)
                InlineAdSafetyGate.arm("rewarded_interstitial", placement.name)
                preloadAfterShowIfEnabled(activity, placementName, placement)
                FullscreenAdState.end(fullscreenOwner)
                if (rewardEarned.get()) {
                    safeCallback(onReward)
                    completion.complete()
                }
            }

            override fun onAdFailedToShowFullScreenContent(
                fullScreenContentError: FullScreenContentError,
            ) {
                AdEventTracker.log("ad_show_failed", placement, mapOf("message" to fullScreenContentError.message))
                FullscreenAdState.end(fullscreenOwner)
                if (!showCustomFallback(activity, placement, onReward, onComplete)) {
                    showFailure(activity, placementName, placement, fullScreenContentError.message, onReward, onComplete)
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
                showFailure(activity, placementName, placement, it.message ?: "The rewarded interstitial could not be opened.", onReward, onComplete)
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
            // Use Google's normal single-ad load path.  The next-gen
            // preloader can report NoFill without exposing a usable ad to the
            // show path, which caused custom fallback to appear on every tap.
            RewardedInterstitialAd.load(request, object : com.google.android.libraries.ads.mobile.sdk.common.AdLoadCallback<RewardedInterstitialAd> {
                override fun onAdLoaded(ad: RewardedInterstitialAd) {
                    if (directLoadInFlight.remove(placementName) == null) return
                    directlyLoadedAds[placementName] = ad
                    AdEventTracker.log(
                        "ad_loaded",
                        placement,
                        mapOf("provider" to "admob", "request_path" to "direct_rewarded_interstitial_load"),
                    )
                }

                override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                    directLoadInFlight.remove(placementName)
                    AdEventTracker.log(
                        "rewarded_load_failed",
                        placement,
                        mapOf(
                            "provider" to "admob",
                            "request_path" to "direct_rewarded_interstitial_load",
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
                mapOf("provider" to "admob", "request_path" to "direct_rewarded_interstitial_load", "message" to (it.message ?: "load_exception")),
            )
        }
    }

    private fun pollPreloadedAd(placementName: String): RewardedInterstitialAd? {
        return directlyLoadedAds.remove(placementName)
    }

    private fun waitForAdAndShow(
        activity: Activity,
        placementName: String,
        onReward: () -> Unit,
        onComplete: () -> Unit,
    ) {
        val loadingDialog = AdLoadingDialog(activity)
        val app = configProvider().app
        val timeoutMs = (app["loading_ad_timeout_ms"] as? Number)?.toLong() ?: 7000L
        val lottieUrl = app["loading_lottie_url"] as? String
        var loadRequested = runCatching { adMobReadyProvider() }.getOrDefault(false)
        var requestStartedAt = if (loadRequested) System.currentTimeMillis() else 0L
        loadingDialog.show(lottieUrl)

        fun poll() {
            if (!activity.isUsable()) {
                loadingDialog.dismiss()
                return
            }
            if (!NetworkState.isOnline(activity)) {
                loadingDialog.dismiss()
                val placement = configProvider().ads.placements.firstOrNull { it.name == placementName }
                if (placement != null) {
                    showFailure(activity, placementName, placement, NetworkState.offlineMessage(), onReward, onComplete)
                }
                return
            }
            val ad = pollPreloadedAd(placementName)
            if (ad != null) {
                loadingDialog.dismiss()
                val placement = configProvider().ads.placements.firstOrNull {
                    it.name == placementName && it.enabled && it.format == "rewarded_interstitial"
                }
                if (placement == null) {
                    AdFailureDialog.show(activity, configProvider().adPrimaryColor(), "The rewarded interstitial placement is no longer available.")
                    return
                } else {
                    presentAd(activity, placementName, placement, ad, onReward, onComplete)
                }
                return
            }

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
                        showFailure(activity, placementName, placement, "The ad did not load within ${timeoutMs / 1000} seconds. Check your connection and try again.", onReward, onComplete)
                    }
                }
                return
            }

            mainHandler.postDelayed({ poll() }, 150L)
        }

        mainHandler.postDelayed({ poll() }, 150L)
    }

    private fun showCustomFallback(activity: Activity, placement: com.itwingtech.itwingsdk.core.AdPlacementConfig, onReward: () -> Unit, onComplete: () -> Unit): Boolean {
        val fallback = configProvider().placementWithCustomFallback(placement) ?: return false
        return customRenderer.show(activity, fallback, reward = { safeCallback(onReward) }, onComplete = {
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
    ) {
        AdFailureDialog.show(activity, configProvider().adPrimaryColor(), reason) {
            restartPreloader(activity, placementName)
            waitForAdAndShow(activity, placementName, onReward, onComplete)
        }
        AdEventTracker.log("ad_retry_offered", placement, mapOf("reason" to reason))
    }

    private fun restartPreloader(activity: Activity, placementName: String) {
        clearPreloader(placementName)
        lastLoadAttemptAt.remove(placementName)
        load(activity, placementName, forceRequest = true)
    }

    private fun clearPreloader(placementName: String) {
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
