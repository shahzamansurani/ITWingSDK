package com.itwingtech.itwingsdk.data

import android.content.Context
import android.provider.Settings
import com.itwingtech.itwingsdk.core.AdPlacementConfig
import com.itwingtech.itwingsdk.core.AdUnitConfig
import com.itwingtech.itwingsdk.core.AdsConfig
import com.itwingtech.itwingsdk.core.ApiKeyConfig
import com.itwingtech.itwingsdk.core.ApiProviderConfig
import com.itwingtech.itwingsdk.core.CustomAdConfig
import com.itwingtech.itwingsdk.core.FirebaseConfig
import com.itwingtech.itwingsdk.core.InAppUpdateConfig
import com.itwingtech.itwingsdk.core.ITWingConfig
import com.itwingtech.itwingsdk.core.ITWingSDK
import com.itwingtech.itwingsdk.core.ITWingOptions
import com.itwingtech.itwingsdk.core.StartupTrace
import com.itwingtech.itwingsdk.core.MediaLibraryConfig
import com.itwingtech.itwingsdk.core.MediaPlacementConfig
import com.itwingtech.itwingsdk.core.NotificationConfig
import com.itwingtech.itwingsdk.core.PaywallConfig
import com.itwingtech.itwingsdk.core.SubscriptionConfig
import com.itwingtech.itwingsdk.core.SubscriptionProductConfig
import com.itwingtech.itwingsdk.core.WallpaperConfig
import com.itwingtech.itwingsdk.core.WallpaperPlacementConfig
import com.itwingtech.itwingsdk.security.RequestSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONObject
import java.net.UnknownHostException
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.UUID


class ConfigRepository(
    private val context: Context,
    private val apiKey: String,
    private val options: ITWingOptions,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(options.bootstrapTimeoutMs.coerceAtLeast(1_000), TimeUnit.MILLISECONDS)
        .readTimeout(options.bootstrapTimeoutMs.coerceAtLeast(1_000), TimeUnit.MILLISECONDS)
        .writeTimeout(options.bootstrapTimeoutMs.coerceAtLeast(1_000), TimeUnit.MILLISECONDS)
        .callTimeout((options.bootstrapTimeoutMs * 2).coerceAtLeast(2_000), TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val signer = RequestSigner(apiKey)
    private val store =EncryptedConfigStore(context)
    private val mediaCache = MediaDiskCache(context)

    suspend fun bootstrap(): ITWingConfig = postConfig("/bootstrap", null)

    suspend fun syncConfig(version: Int): ITWingConfig? = runCatching {
        postConfig("/config/sync", version)
    }.getOrNull()

    internal suspend fun realtimeRequest(
        path: String,
        method: String,
        rawJson: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): JSONObject? = withContext(Dispatchers.IO) {
        signedRequestRaw(path, method, rawJson.orEmpty(), headers).use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val message = runCatching {
                    val error = JSONObject(responseBody)
                    error.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: error.optString("message").takeIf { it.isNotBlank() }
                }.getOrNull().orEmpty().ifBlank { "Realtime request failed (${response.code})." }
                throw RealtimeRequestException(response.code, message)
            }
            if (response.code == 204 || responseBody.isBlank()) return@withContext null
            val envelope = JSONObject(responseBody)
            if (!envelope.optBoolean("success", false)) {
                val error = envelope.optJSONObject("error")
                throw RealtimeRequestException(
                    response.code,
                    error?.optString("message").orEmpty().ifBlank { "Realtime request failed." },
                )
            }
            envelope.optJSONObject("data")
        }
    }

    fun loadCachedConfig(): ITWingConfig? = store.load()

    fun isAdFreeEntitled(): Boolean = store.isAdFreeEntitled()

    fun ownedProductIds(): Set<String> = store.ownedProductIds()

    fun entitlementExpiresAt(): String? = store.entitlementExpiresAt()

    fun isEntitlementActive(): Boolean = store.isEntitlementActive()

    fun entitlementRemovesAds(): Boolean = store.entitlementRemovesAds()

    fun activeProductId(): String? = store.activeProductId()

    fun activeBasePlanId(): String? = store.activeBasePlanId()

    fun activeOfferId(): String? = store.activeOfferId()

    fun activeFormattedPrice(): String? = store.activeFormattedPrice()

    fun saveActivePlan(productId: String?, basePlanId: String?, offerId: String?) {
        store.saveActivePlan(productId, basePlanId, offerId)
    }

    fun savePendingPlan(productId: String?, basePlanId: String?, offerId: String?) {
        store.savePendingPlan(productId, basePlanId, offerId)
    }

    fun clearPendingPlan() {
        store.savePendingPlan(null, null, null)
    }

    fun pendingProductId(): String? = store.pendingProductId()

    fun pendingBasePlanId(): String? = store.pendingBasePlanId()

    fun pendingOfferId(): String? = store.pendingOfferId()

    fun saveActivePlanPrice(formattedPrice: String?) {
        store.saveActivePlanPrice(formattedPrice)
    }

    fun savePlayOwnership(productIds: Set<String>, removesAds: Boolean) {
        val preservedExpiry = store.entitlementExpiresAt()?.takeIf { expiresAt ->
            productIds.isNotEmpty() && runCatching {
                java.time.Instant.parse(expiresAt).toEpochMilli() > System.currentTimeMillis()
            }.getOrDefault(false)
        }
        store.saveOwnedProductIds(productIds)
        if (productIds.isEmpty()) store.saveActivePlan(null, null, null)
        store.saveEntitlement(productIds.isNotEmpty(), removesAds, preservedExpiry)
    }

    fun consumeFirstOpen(): Boolean = store.consumeFirstOpen()

    fun consumeAppUpdate(): Pair<String?, String?>? {
        val current = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull()
        val previous = store.lastAppVersionName()
        if (current.isNullOrBlank()) return null
        store.saveLastAppVersionName(current)
        return if (!previous.isNullOrBlank() && previous != current) previous to current else null
    }

    fun endpointBaseUrl(): String = options.endpoint

    fun sdkSigningInterceptor(): Interceptor = Interceptor { chain ->
        val original = chain.request()
        val bodyText = original.body?.let { body ->
            val buffer = Buffer()
            body.writeTo(buffer)
            buffer.readUtf8()
        }.orEmpty()
        val timestamp = Instant.now().toString()
        val nonce = UUID.randomUUID().toString()
        val bodyHash = sha256(bodyText)
        val method = original.method.uppercase()
        val signature = signer.sign(method, original.url.encodedPath, timestamp, nonce, bodyHash)
        val signed = original.newBuilder()
            .header("Accept", original.header("Accept") ?: "application/json")
            .header("X-ITW-Key", apiKey)
            .header("X-ITW-Timestamp", timestamp)
            .header("X-ITW-Nonce", nonce)
            .header("X-ITW-Signature", signature)
            .header("X-ITW-Platform", "android")
            .header("X-ITW-App-Identifier", context.packageName)
            .header(SDK_VERSION_HEADER, sdkVersionHeaderValue())
            .build()

        chain.proceed(signed)
    }

    suspend fun verifySubscriptionPurchase(
        productId: String,
        purchaseToken: String,
        productType: String? = null,
        basePlanId: String? = null,
        offerId: String? = null,
        orderId: String? = null,
        purchaseSignature: String? = null,
        purchaseOriginalJson: String? = null,
        formattedPrice: String? = null,
    ): JSONObject = signedPost(
        "/subscriptions/verify",
        JSONObject()
            .put("install_id", installId())
            .put("store", "google_play")
            .put("product_id", productId)
            .put("purchase_token", purchaseToken)
            .apply {
                if (!productType.isNullOrBlank()) put("product_type", productType)
                if (!basePlanId.isNullOrBlank()) put("base_plan_id", basePlanId)
                if (!offerId.isNullOrBlank()) put("offer_id", offerId)
                if (!orderId.isNullOrBlank()) put("order_id", orderId)
                if (!purchaseSignature.isNullOrBlank()) put("purchase_signature", purchaseSignature)
                if (!purchaseOriginalJson.isNullOrBlank()) put("purchase_original_json", purchaseOriginalJson)
                if (!formattedPrice.isNullOrBlank()) put("formatted_price", formattedPrice)
            },
    ).also {
        requireSuccessfulBusinessResponse(it, "subscription verification")
        updateEntitlementFromResponse(it)
    }

    suspend fun restoreSubscriptions(): JSONObject = signedPost(
        "/subscriptions/restore",
        JSONObject().put("install_id", installId()),
    ).also {
        requireSuccessfulBusinessResponse(it, "subscription restore")
        updateEntitlementFromResponse(it)
    }

    suspend fun submitAttribution(values: Map<String, String?>): JSONObject = signedPost(
        "/attribution/install-referrer",
        JSONObject()
            .put("install_id", installId())
            .apply {
                values.forEach { (key, value) ->
                    if (!value.isNullOrBlank()) put(key, value)
                }
            },
    )

    suspend fun submitAnalytics(events: List<JSONObject>): JSONObject = signedPost(
        "/analytics/events",
        JSONObject()
            .put("install_id", installId())
            .put("country", Locale.getDefault().country.takeIf { it.isNotBlank() })
            .put("timezone", TimeZone.getDefault().id)
            .put("events", org.json.JSONArray(events)),
    )

    suspend fun registerNotificationDevice(
        token: String,
        provider: String = "itwing",
        topics: List<String> = emptyList(),
        segments: List<String> = emptyList(),
        tags: Map<String, String> = emptyMap(),
    ): JSONObject = signedPost(
        "/notifications/device",
        JSONObject()
            .put("install_id", installId())
            .put("provider", provider)
            .put("token", token)
            .put("platform", "android")
            .put("app_version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
            .putCountryIfValid()
            .put("topics", org.json.JSONArray(topics))
            .put("segments", org.json.JSONArray(segments))
            .put("metadata", JSONObject(tags)),
    )

    suspend fun registerItwingNotificationDevice(
        topics: List<String> = emptyList(),
        segments: List<String> = emptyList(),
        tags: Map<String, String> = emptyMap(),
    ): JSONObject = signedPost(
        "/notifications/device",
        JSONObject()
            .put("install_id", installId())
            .put("provider", "itwing")
            .put("token", installId())
            .put("platform", "android")
            .put("app_version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
            .putCountryIfValid()
            .put("topics", org.json.JSONArray(topics))
            .put("segments", org.json.JSONArray(segments))
            .put("metadata", JSONObject(tags)),
    )

    suspend fun fetchPendingNotifications(): JSONObject = signedPost(
        "/notifications/pending",
        JSONObject().put("install_id", installId()),
    )

    suspend fun reportNotificationEvent(notificationId: String, event: String): JSONObject = signedPost(
        "/notifications/${notificationId.trim('/')}/event",
        JSONObject()
            .put("install_id", installId())
            .put("event", event),
    )

    suspend fun submitCustomAdEvent(customAdId: String, eventType: String, metadata: JSONObject = JSONObject()): JSONObject = signedPost(
        "/custom-ads/$customAdId/events",
        JSONObject()
            .put("install_id", installId())
            .put("event_type", eventType)
            .put("country", detectCountry())
            .put("metadata", metadata),
    )

    suspend fun fetchWallpapers(
        categoryId: String? = null,
        categorySlug: String? = null,
        limit: Int = 60,
        trendingLimit: Int? = null,
        sort: String? = null,
        selectedWallpaperIds: List<String> = emptyList(),
    ): JSONObject {
        val payload = JSONObject()
            .put("install_id", installId())
            .apply {
                if (!categoryId.isNullOrBlank()) put("category_id", categoryId)
                if (!categorySlug.isNullOrBlank()) put("category_slug", categorySlug)
                put("limit", limit.coerceIn(1, 500))
                trendingLimit?.let { put("trending_limit", it.coerceIn(1, 100)) }
                if (!sort.isNullOrBlank()) put("sort", sort)
                if (selectedWallpaperIds.isNotEmpty()) {
                    put("wallpaper_ids", org.json.JSONArray(selectedWallpaperIds.distinct().take(500)))
                }
            }
        val cacheKey = mediaCacheKey("wallpapers", payload)
        return runCatching {
            signedPost("/wallpapers", payload).also {
                mediaCache.saveResponse(cacheKey, it)
                mediaCache.prefetchResponseMedia(it)
            }
        }.getOrElse { throwable ->
            mediaCache.loadResponse(cacheKey) ?: throw throwable
        }
    }

    suspend fun submitWallpaperEvent(
        wallpaperId: String,
        eventType: String,
        metadata: JSONObject = JSONObject(),
    ): JSONObject = signedPost(
        "/wallpapers/${wallpaperId.trim('/')}/events",
        JSONObject()
            .put("install_id", installId())
            .put("event_type", eventType)
            .put("country", detectCountry())
            .put("metadata", metadata),
    )

    suspend fun fetchMediaLibrary(
        kind: String,
        categoryId: String? = null,
        categorySlug: String? = null,
        limit: Int = 60,
        trendingLimit: Int? = null,
        sort: String? = null,
        selectedItemIds: List<String> = emptyList(),
    ): JSONObject {
        val cleanKind = kind.trim('/')
        val payload = JSONObject()
            .put("install_id", installId())
            .apply {
                if (!categoryId.isNullOrBlank()) put("category_id", categoryId)
                if (!categorySlug.isNullOrBlank()) put("category_slug", categorySlug)
                put("limit", limit.coerceIn(1, 500))
                trendingLimit?.let { put("trending_limit", it.coerceIn(1, 100)) }
                if (!sort.isNullOrBlank()) put("sort", sort)
                if (selectedItemIds.isNotEmpty()) {
                    put("item_ids", org.json.JSONArray(selectedItemIds.distinct().take(500)))
                }
            }
        val cacheKey = mediaCacheKey("media_$cleanKind", payload)
        return runCatching {
            signedPost("/media/$cleanKind", payload).also {
                mediaCache.saveResponse(cacheKey, it)
                mediaCache.prefetchResponseMedia(it)
            }
        }.getOrElse { throwable ->
            mediaCache.loadResponse(cacheKey) ?: throw throwable
        }
    }

    suspend fun submitMediaLibraryEvent(
        kind: String,
        itemId: String,
        eventType: String,
        metadata: JSONObject = JSONObject(),
    ): JSONObject = signedPost(
        "/media/${kind.trim('/')}/${itemId.trim('/')}/events",
        JSONObject()
            .put("install_id", installId())
            .put("event_type", eventType)
            .put("country", detectCountry())
            .put("metadata", metadata),
    )

    suspend fun reportApiKeyUsage(configKey: String, selectedKeyId: String? = null): JSONObject = signedPost(
        "/api-keys/${configKey.trim('/')}/usage",
        JSONObject()
            .put("install_id", installId())
            .apply {
                if (!selectedKeyId.isNullOrBlank()) put("selected_key_id", selectedKeyId)
            },
    )

    fun enqueueAnalyticsEvent(event: JSONObject) {
        store.appendAnalyticsEvent(event)
    }

    suspend fun flushAnalytics(batchSize: Int = 50): Boolean {
        val events = store.analyticsEvents(batchSize)
        if (events.isEmpty()) return true

        return runCatching {
            submitAnalytics(events)
            store.removeAnalyticsEvents(events.size)
            true
        }.getOrDefault(false)
    }

    suspend fun proxy(provider: String, path: String, method: String = "GET", payload: JSONObject? = null): Response =
        signedRequest("/proxy/${provider.trim('/')}/${path.trim('/')}", method, payload)

    fun updateEntitlementFromResponse(root: JSONObject) {
        val data = root.optJSONObject("data") ?: root
        val active = data.optBoolean("active", false)
        val removesAds = data.optBoolean("removes_ads", false) ||
            data.optJSONArray("purchases")?.let { purchases ->
                (0 until purchases.length()).any { index ->
                    val item = purchases.optJSONObject(index)
                    item?.optBoolean("active", false) == true && item.optBoolean("removes_ads", false)
                }
            } == true
        val expiresAt = data.optString("expires_at").takeIf(String::isNotBlank)
            ?: data.optJSONArray("purchases")?.let { purchases ->
                (0 until purchases.length()).mapNotNull { index ->
                    purchases.optJSONObject(index)?.takeIf {
                        it.optBoolean("active", false) && it.optBoolean("removes_ads", false)
                    }?.optString("expires_at")?.takeIf(String::isNotBlank)
                }.maxOrNull()
            }
        val activePurchase = data.optJSONArray("purchases")?.let { purchases ->
            (0 until purchases.length()).mapNotNull { purchases.optJSONObject(it) }
                .firstOrNull { it.optBoolean("active", false) }
        }
        val creditIdentity = data.optCleanString("credit_identity")
            ?: activePurchase?.optCleanString("credit_identity")
        val productId = data.optCleanString("product_id") ?: activePurchase?.optCleanString("product_id")
        val incomingBasePlanId = data.optCleanString("base_plan_id") ?: activePurchase?.optCleanString("base_plan_id")
        val incomingOfferId = data.optCleanString("offer_id") ?: activePurchase?.optCleanString("offer_id")
        val basePlanId = incomingBasePlanId ?: store.activeBasePlanId()?.takeIf { productId == store.activeProductId() }
        val offerId = incomingOfferId ?: store.activeOfferId()?.takeIf { productId == store.activeProductId() }
        val formattedPrice = data.optCleanString("formatted_price")
            ?: activePurchase?.optCleanString("formatted_price")
            ?: formattedPriceFromParts(data)
            ?: activePurchase?.let { formattedPriceFromParts(it) }
        if (active && !productId.isNullOrBlank()) {
            store.saveActivePlan(productId, basePlanId, offerId)
            store.savePendingPlan(null, null, null)
            if (!formattedPrice.isNullOrBlank()) {
                store.saveActivePlanPrice(formattedPrice)
            }
            store.saveSubscriptionIdentity(creditIdentity)
        } else if (!active) {
            store.saveActivePlan(null, null, null)
            store.saveActivePlanPrice(null)
            store.savePendingPlan(null, null, null)
            store.saveSubscriptionIdentity(null)
        } else {
            store.saveSubscriptionIdentity(creditIdentity)
        }
        store.saveEntitlement(active, removesAds, expiresAt)
    }

    private fun formattedPriceFromParts(data: JSONObject): String? {
        if (!data.has("price") || data.isNull("price")) return null
        val currency = data.optCleanString("currency") ?: "USD"
        val amount = data.optDouble("price").takeIf { !it.isNaN() } ?: return null
        return "$currency ${"%.2f".format(java.util.Locale.US, amount)}"
    }

    private suspend fun postConfig(path: String, lastVersion: Int?): ITWingConfig =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("install_id", installId())
                .put("app_version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
                .put("premium", store.isAdFreeEntitled())
                .apply {
                    detectCountry().takeIf { it.length == 2 }?.let { put("country", it) }
                    if (lastVersion != null) put("last_config_version", lastVersion)
                }
                .toString()

            val root = signedPost(path, JSONObject(body))
                val data = root.optJSONObject("data") ?: root
                val app = data.optJSONObject("app")
                val ads = data.optJSONObject("ads")
                val notifications = data.optJSONObject("notifications")
                val wallpapers = data.optJSONObject("wallpapers")
                val ringtones = data.optJSONObject("ringtones")
                val videos = data.optJSONObject("videos")
                val vpnServers = data.optJSONObject("vpn_servers")
                val subscriptions = data.optJSONObject("subscriptions")
                val firebase = data.optJSONObject("firebase")
                val parsed = ITWingConfig(
                    configVersion = data.optInt("config_version", 0),
                    ttlSeconds = data.optInt("ttl_seconds", 3600),
                    app = app?.toMap() ?: emptyMap(),
                    ads = AdsConfig(
                        globalEnabled = ads?.optBoolean("global_enabled", false) ?: false,
                        premiumDisablesAds = ads?.optBoolean("premium_disables_ads", true) ?: true,
                        blockedReason = ads?.optString("blocked_reason").takeIf { !it.isNullOrBlank() },
                        testMode = ads?.optBoolean("test_mode", false) ?: false,
                        admobAppId = ads?.optString("admob_app_id"),
                        futureFormats = ads?.optJSONArray("future_formats")?.toStringList()
                            ?: emptyList(),
                        placements = parsePlacements(ads),
                        customAds = parseCustomAds(ads),
                    ),
                    features = data.optJSONObject("features")?.toMap() ?: emptyMap(),
                    remoteConfig = data.optJSONObject("remote_config")?.toMap() ?: emptyMap(),
                    analytics = data.optJSONObject("analytics")?.toMap() ?: emptyMap(),
                    notifications = NotificationConfig(
                        provider = notifications?.optString("provider", "itwing") ?: "itwing",
                        enabled = notifications?.optBoolean("enabled", false) ?: false,
                        deviceRegistrationEndpoint = notifications?.optString("device_registration_endpoint", "/notifications/device")
                            ?: "/notifications/device",
                        pendingEndpoint = notifications?.optString("pending_endpoint", "/notifications/pending")
                            ?: "/notifications/pending",
                        eventEndpoint = notifications?.optString("event_endpoint", "/notifications/{id}/event")
                            ?: "/notifications/{id}/event",
                        pollIntervalSeconds = notifications?.optInt("poll_interval_seconds", 300) ?: 300,
                        promptForPermission = notifications?.optBoolean(
                            "prompt_for_permission",
                            false
                        )
                            ?: false,
                        topics = notifications?.optJSONArray("topics")?.toStringList() ?: emptyList(),
                        segments = notifications?.optJSONArray("segments")?.toStringList()
                            ?: emptyList(),
                        tags = notifications?.optJSONObject("tags")?.toStringMap() ?: emptyMap(),
                    ),
                    wallpapers = WallpaperConfig(
                        enabled = wallpapers?.optBoolean("enabled", false) ?: false,
                        topLimit = wallpapers?.optInt("top_limit", 10) ?: 10,
                        defaultSort = wallpapers?.optCleanString("default_sort") ?: "trending",
                        listEndpoint = wallpapers?.optCleanString("list_endpoint") ?: "/wallpapers",
                        eventEndpoint = wallpapers?.optCleanString("event_endpoint") ?: "/wallpapers/{id}/events",
                        placements = parseWallpaperPlacements(wallpapers),
                    ),
                    ringtones = parseMediaLibraryConfig("ringtones", ringtones),
                    videos = parseMediaLibraryConfig("videos", videos),
                    vpnServers = parseMediaLibraryConfig("vpn_servers", vpnServers),
                    subscriptions = SubscriptionConfig(
                        enabled = subscriptions?.optBoolean("enabled", false) ?: false,
                        verifyEndpoint = subscriptions?.optString("verify_endpoint", "/subscriptions/verify")
                            ?: "/subscriptions/verify",
                        restoreEndpoint = subscriptions?.optString("restore_endpoint", "/subscriptions/restore")
                            ?: "/subscriptions/restore",
                        paywall = parsePaywall(subscriptions),
                        products = parseSubscriptionProducts(subscriptions),
                    ),
                    firebase = FirebaseConfig(
                        enabled = firebase?.optBoolean("enabled", false) ?: false,
                        projectId = firebase?.optCleanString("project_id"),
                        googleAppId = firebase?.optCleanString("google_app_id"),
                        apiKey = firebase?.optCleanString("api_key"),
                        gcmSenderId = firebase?.optCleanString("gcm_sender_id"),
                        metadata = firebase?.optJSONObject("metadata")?.toMap() ?: emptyMap(),
                    ),
                    apiProviders = parseApiProviders(data.optJSONObject("api_providers")),
                    apiKeys = parseApiKeys(data.optJSONObject("api_keys")),
                )
                store.save(parsed)
                parsed
        }

    private fun parsePlacements(ads: JSONObject?): List<AdPlacementConfig> {
        val placements = ads?.optJSONArray("placements") ?: return emptyList()
        return (0 until placements.length()).mapNotNull { index ->
            val item = placements.optJSONObject(index) ?: return@mapNotNull null
            val units = item.optJSONArray("units")
            val metadata = item.optJSONObject("metadata")?.toMap() ?: emptyMap()
            AdPlacementConfig(
                name = item.opt("name").asSafeString(),
                format = item.opt("format").asSafeString(),
                enabled = item.optBoolean("enabled", false),
                testMode = item.optBoolean("test_mode", false),
                priority = item.optInt("priority", 100),
                triggerInterval = item.optNullableInt("trigger_interval"),
                refreshSeconds = item.optNullableInt("refresh_seconds"),
                cooldownSeconds = item.optNullableInt("cooldown_seconds"),
                sessionCap = item.optNullableInt("session_cap"),
                dailyCap = item.optNullableInt("daily_cap"),
                metadata = metadata,
                customAd = parseCustomAd(item.optJSONObject("custom_ad")),
                units = if (units == null) emptyList() else (0 until units.length()).mapNotNull { unitIndex ->
                    val unit = units.optJSONObject(unitIndex) ?: return@mapNotNull null
                    AdUnitConfig(
                        network = unit.optString("network"),
                        adUnitId = unit.optString("ad_unit_id"),
                        waterfallOrder = unit.optInt("waterfall_order", 1),
                    )
                },
                sourceMode = item.optCleanString("source_mode") ?: metadata["source_mode"]?.toString(),
            )
        }
    }

    fun subscriptionIdentity(): String? = store.subscriptionIdentity()

    private fun Any?.asSafeString(): String = (this as? String)?.trim().orEmpty()

    private fun parseCustomAds(ads: JSONObject?): List<CustomAdConfig> {
        val customAds = ads?.optJSONArray("custom_ads") ?: return emptyList()
        return (0 until customAds.length()).mapNotNull { index ->
            val item = customAds.optJSONObject(index) ?: return@mapNotNull null
            CustomAdConfig(
                id = item.optString("id"),
                name = item.optString("name"),
                campaignGroup = item.optString("campaign_group").takeIf(String::isNotBlank),
                format = item.optString("format"),
                priority = item.optInt("priority", 100),
                dailyFrequencyCap = item.optNullableInt("daily_frequency_cap"),
                sessionFrequencyCap = item.optNullableInt("session_frequency_cap"),
                deviceTargeting = item.optString("device_targeting").takeIf(String::isNotBlank),
                headline = item.optString("headline").takeIf(String::isNotBlank),
                body = item.optString("body").takeIf(String::isNotBlank),
                cta = item.optString("cta").takeIf(String::isNotBlank),
                targetUrl = item.optString("target_url").takeIf(String::isNotBlank),
                androidTargetUrl = item.optString("android_target_url").takeIf(String::isNotBlank),
                iosTargetUrl = item.optString("ios_target_url").takeIf(String::isNotBlank),
                imageUrl = item.optString("image_url").takeIf(String::isNotBlank),
                videoUrl = item.optString("video_url").takeIf(String::isNotBlank),
                mediaUrl = item.optString("media_url").takeIf(String::isNotBlank),
                mediaType = item.optString("media_type").takeIf(String::isNotBlank),
                html = item.optString("html").takeIf(String::isNotBlank),
                metadata = item.optJSONObject("metadata")?.toMap() ?: emptyMap(),
            )
        }
    }

    private fun parseCustomAd(item: JSONObject?): CustomAdConfig? {
        if (item == null) return null
        return CustomAdConfig(
            id = item.optString("id"),
            name = item.optString("name"),
            campaignGroup = item.optString("campaign_group").takeIf(String::isNotBlank),
            format = item.optString("format"),
            priority = item.optInt("priority", 100),
            dailyFrequencyCap = item.optNullableInt("daily_frequency_cap"),
            sessionFrequencyCap = item.optNullableInt("session_frequency_cap"),
            deviceTargeting = item.optString("device_targeting").takeIf(String::isNotBlank),
            headline = item.optString("headline").takeIf(String::isNotBlank),
            body = item.optString("body").takeIf(String::isNotBlank),
            cta = item.optString("cta").takeIf(String::isNotBlank),
            targetUrl = item.optString("target_url").takeIf(String::isNotBlank),
            androidTargetUrl = item.optString("android_target_url").takeIf(String::isNotBlank),
            iosTargetUrl = item.optString("ios_target_url").takeIf(String::isNotBlank),
            imageUrl = item.optString("image_url").takeIf(String::isNotBlank),
            videoUrl = item.optString("video_url").takeIf(String::isNotBlank),
            mediaUrl = item.optString("media_url").takeIf(String::isNotBlank),
            mediaType = item.optString("media_type").takeIf(String::isNotBlank),
            html = item.optString("html").takeIf(String::isNotBlank),
            metadata = item.optJSONObject("metadata")?.toMap() ?: emptyMap(),
        )
    }

    private fun JSONObject.optNullableInt(name: String): Int? {
        return if (has(name) && !isNull(name)) optInt(name) else null
    }

    private fun org.json.JSONArray.toStringList(): List<String> {
        return (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }
    }

    private fun JSONObject.toMap(): Map<String, Any?> {
        return keys().asSequence().associateWith { key ->
            when (val value = opt(key)) {
                JSONObject.NULL -> null
                is JSONObject -> value.toMap()
                is org.json.JSONArray -> value.toList()
                else -> value
            }
        }
    }

    private fun org.json.JSONArray.toList(): List<Any?> {
        return (0 until length()).map { index ->
            when (val value = opt(index)) {
                JSONObject.NULL -> null
                is JSONObject -> value.toMap()
                is org.json.JSONArray -> value.toList()
                else -> value
            }
        }
    }

    private fun JSONObject.toStringMap(): Map<String, String> {
        return keys().asSequence().associateWith { key -> optString(key) }
    }

    private fun parseApiKeys(keys: JSONObject?): Map<String, ApiKeyConfig> {
        if (keys == null) return emptyMap()
        return keys.keys().asSequence().mapNotNull { key ->
            val item = keys.optJSONObject(key) ?: return@mapNotNull null
            key to ApiKeyConfig(
                id = item.optCleanString("id"),
                name = item.optCleanString("name") ?: key,
                value = item.optCleanString("value").orEmpty(),
                provider = item.optCleanString("provider"),
                proxyEndpoint = item.optCleanString("proxy_endpoint"),
                baseUrl = item.optCleanString("base_url"),
                description = item.optCleanString("description"),
                dailyQuota = if (item.has("daily_quota") && !item.isNull("daily_quota")) item.optInt("daily_quota") else null,
                dailyUsage = item.optInt("daily_usage", 0),
                poolSize = item.optInt("pool_size", 1),
            )
        }.toMap()
    }

    private fun parseApiProviders(providers: JSONObject?): Map<String, ApiProviderConfig> {
        if (providers == null) return emptyMap()
        return providers.keys().asSequence().mapNotNull { provider ->
            val item = providers.optJSONObject(provider) ?: return@mapNotNull null
            provider to ApiProviderConfig(
                provider = item.optCleanString("provider") ?: provider,
                proxyEndpoint = item.optCleanString("proxy_endpoint").orEmpty(),
                healthyKeyCount = item.optInt("healthy_key_count", 0),
                dailyQuota = item.optInt("daily_quota", 0),
                dailyUsage = item.optInt("daily_usage", 0),
            )
        }.toMap()
    }

    private fun parseWallpaperPlacements(wallpapers: JSONObject?): Map<String, WallpaperPlacementConfig> {
        val placements = wallpapers?.optJSONObject("placements") ?: return emptyMap()
        return placements.keys().asSequence().mapNotNull { name ->
            val item = placements.optJSONObject(name) ?: return@mapNotNull null
            name to WallpaperPlacementConfig(
                name = item.optCleanString("name") ?: name,
                type = item.optCleanString("type") ?: "wallpapers",
                enabled = item.optBoolean("enabled", true),
                limit = item.optNullableInt("limit"),
                trendingLimit = item.optNullableInt("trending_limit"),
                sort = item.optCleanString("sort"),
                columns = item.optNullableInt("columns"),
                horizontal = if (item.has("horizontal") && !item.isNull("horizontal")) item.optBoolean("horizontal") else null,
                itemWidthDp = item.optNullableInt("item_width_dp"),
                itemHeightDp = item.optNullableInt("item_height_dp"),
                itemSpacingDp = item.optNullableInt("item_spacing_dp"),
                cornerRadiusDp = item.optNullableInt("corner_radius_dp"),
                showTitle = if (item.has("show_title") && !item.isNull("show_title")) item.optBoolean("show_title") else null,
                premiumUnlockPlacement = item.optCleanString("premium_unlock_placement"),
                categoryDisplayMode = item.optCleanString("category_display_mode"),
                contentSource = item.optCleanString("content_source"),
                categoryId = item.optCleanString("category_id"),
                timeRange = item.optCleanString("time_range"),
                selectedWallpaperIds = item.optJSONArray("selected_wallpaper_ids")
                    ?.let { array -> (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) } }
                    ?: emptyList(),
                selectedCategoryIds = item.optJSONArray("selected_category_ids")
                    ?.let { array -> (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) } }
                    ?: emptyList(),
                inlineAdEnabled = item.optBoolean("inline_ad_enabled", false),
                inlineAdPlacement = item.optCleanString("inline_ad_placement"),
                inlineAdInterval = item.optInt("inline_ad_interval", 0),
                inlineAdStartAfter = item.optInt("inline_ad_start_after", 0),
                inlineAdMaxAds = item.optInt("inline_ad_max_ads", 0),
            )
        }.toMap()
    }

    private fun parseMediaLibraryConfig(kind: String, source: JSONObject?): MediaLibraryConfig {
        return MediaLibraryConfig(
            kind = kind,
            enabled = source?.optBoolean("enabled", false) ?: false,
            topLimit = source?.optInt("top_limit", 10) ?: 10,
            defaultSort = source?.optCleanString("default_sort") ?: "trending",
            listEndpoint = source?.optCleanString("list_endpoint") ?: "/media/$kind",
            eventEndpoint = source?.optCleanString("event_endpoint") ?: "/media/$kind/{id}/events",
            placements = parseMediaPlacements(source),
        )
    }

    private fun parseMediaPlacements(source: JSONObject?): Map<String, MediaPlacementConfig> {
        val placements = source?.optJSONObject("placements") ?: return emptyMap()
        return placements.keys().asSequence().mapNotNull { name ->
            val item = placements.optJSONObject(name) ?: return@mapNotNull null
            name to MediaPlacementConfig(
                name = item.optCleanString("name") ?: name,
                type = item.optCleanString("type") ?: "items",
                enabled = item.optBoolean("enabled", true),
                limit = item.optNullableInt("limit"),
                sort = item.optCleanString("sort"),
                columns = item.optNullableInt("columns"),
                horizontal = if (item.has("horizontal") && !item.isNull("horizontal")) item.optBoolean("horizontal") else null,
                showTitle = if (item.has("show_title") && !item.isNull("show_title")) item.optBoolean("show_title") else null,
                premiumUnlockPlacement = item.optCleanString("premium_unlock_placement"),
                categoryDisplayMode = item.optCleanString("category_display_mode"),
                contentSource = item.optCleanString("content_source"),
                categoryId = item.optCleanString("category_id"),
                selectedItemIds = item.optJSONArray("selected_item_ids")
                    ?.let { array -> (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) } }
                    ?: emptyList(),
                inlineAdEnabled = item.optBoolean("inline_ad_enabled", false),
                inlineAdPlacement = item.optCleanString("inline_ad_placement"),
                inlineAdInterval = item.optInt("inline_ad_interval", 0),
                inlineAdStartAfter = item.optInt("inline_ad_start_after", 0),
                inlineAdMaxAds = item.optInt("inline_ad_max_ads", 0),
            )
        }.toMap()
    }

    private fun parseSubscriptionProducts(subscriptions: JSONObject?): List<SubscriptionProductConfig> {
        val products = subscriptions?.optJSONArray("products") ?: return emptyList()
        return (0 until products.length()).mapNotNull { index ->
            val item = products.optJSONObject(index) ?: return@mapNotNull null
            SubscriptionProductConfig(
                id = item.optString("id"),
                name = item.optString("name"),
                store = item.optString("store", "google_play"),
                productType = item.optCleanString("product_type")
                    ?: item.optJSONObject("metadata")?.optCleanString("product_type")
                    ?: if (item.optString("billing_period", "monthly") == "lifetime") "inapp" else "subscription",
                productId = item.optString("product_id"),
                basePlanId = item.optString("base_plan_id").takeIf(String::isNotBlank),
                offerId = item.optString("offer_id").takeIf(String::isNotBlank),
                billingPeriod = item.optString("billing_period", "monthly"),
                price = if (item.has("price") && !item.isNull("price")) item.optDouble("price") else null,
                currency = item.optString("currency").takeIf(String::isNotBlank),
                removesAds = item.optBoolean("removes_ads", true),
                entitlements = item.optJSONObject("entitlements")?.toMap() ?: emptyMap(),
                metadata = item.optJSONObject("metadata")?.toMap() ?: emptyMap(),
            )
        }
    }

    private fun parsePaywall(subscriptions: JSONObject?): PaywallConfig {
        val item = subscriptions?.optJSONObject("paywall") ?: return PaywallConfig()
        val benefitArray = item.optJSONArray("benefits")
        val benefits = if (benefitArray == null) emptyList() else (0 until benefitArray.length())
            .mapNotNull { benefitArray.optString(it).trim().takeIf(String::isNotBlank) }
            .take(5)
        return PaywallConfig(
            enabled = item.optBoolean("enabled", true),
            dailyAutoShow = item.optBoolean("daily_auto_show", true),
            dailyShowDelaySeconds = item.optInt("daily_show_delay_seconds", 2).coerceIn(0, 30),
            dailyShowActivity = item.optCleanString("daily_show_activity"),
            headline = item.optCleanString("headline") ?: "Go Premium",
            subtitle = item.optCleanString("subtitle") ?: "Unlock the full premium experience",
            ctaLabel = item.optCleanString("cta_label") ?: "Subscribe yearly",
            restoreLabel = item.optCleanString("restore_label") ?: "Restore purchases",
            benefits = benefits.ifEmpty { PaywallConfig().benefits },
            defaultProductId = item.optCleanString("default_product_id"),
        )
    }

    private fun JSONObject.optCleanString(name: String): String? {
        if (!has(name) || isNull(name)) return null
        val value = optString(name, "").trim()
        return value.takeUnless {
            it.isBlank() ||
                it.equals("null", ignoreCase = true) ||
                it.equals("undefined", ignoreCase = true)
        }
    }

    private suspend fun signedPost(path: String, payload: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        signedRequest(path, "POST", payload).use { response ->
            StartupTrace.event(context, "BOOTSTRAP_HTTP_STATUS", "path=$path code=${response.code}")
            val responseBody = response.body.string().orEmpty()
            if (!response.isSuccessful) error("SDK request failed: ${response.code} ${responseBody.take(300)}")
            JSONObject(responseBody)
        }
    }

    private fun requireSuccessfulBusinessResponse(root: JSONObject, operation: String) {
        val rootFailed = root.has("success") && !root.optBoolean("success")
        val data = root.optJSONObject("data")
        val dataFailed = data?.has("success") == true && !data.optBoolean("success")
        if (!rootFailed && !dataFailed) return

        val error = root.optJSONObject("error") ?: data?.optJSONObject("error")
        val message = error?.optString("message").orEmpty()
            .ifBlank { root.optString("message").ifBlank { "$operation was rejected by the server." } }
        throw IllegalStateException(message)
    }

    private suspend fun signedRequest(
        path: String,
        method: String,
        payload: JSONObject? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Response = signedRequestRaw(path, method, payload?.toString().orEmpty(), extraHeaders)

    private suspend fun signedRequestRaw(
        path: String,
        method: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Response = withContext(Dispatchers.IO) {
        val timestamp = Instant.now().toString()
        val nonce = UUID.randomUUID().toString()
        val bodyHash = sha256(body)
        val normalizedMethod = method.uppercase()
        val signature = signer.sign(normalizedMethod, "/api/sdk/v1$path", timestamp, nonce, bodyHash)

        val builder = Request.Builder()
            .url(options.endpoint + path)
            .header("Accept", "application/json")
            .header("X-ITW-Key", apiKey)
            .header("X-ITW-Timestamp", timestamp)
            .header("X-ITW-Nonce", nonce)
            .header("X-ITW-Signature", signature)
            .header("X-ITW-Platform", "android")
            .header("X-ITW-App-Identifier", context.packageName)
            .header(SDK_VERSION_HEADER, sdkVersionHeaderValue())
        extraHeaders.forEach { (name, value) -> builder.header(name, value) }

        val request = if (normalizedMethod == "GET") {
            builder.get().build()
        } else {
            builder.method(normalizedMethod, body.toRequestBody("application/json".toMediaType())).build()
        }

        try {
            client.newCall(request).execute()
        } catch (e: UnknownHostException) {
            throw IllegalStateException(
                "network_dns_unavailable: unable to reach the SDK server. Check device internet, DNS, VPN/private DNS, or server connection.",
                e,
            )
        }
    }

    private fun mediaCacheKey(type: String, payload: JSONObject): String {
        val filtered = JSONObject(payload.toString())
        filtered.remove("install_id")
        return "$type:${filtered.toString()}"
    }

    private fun installId(): String {
        store.installId()?.let { return it }
        val value = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?: UUID.randomUUID().toString()
        store.saveInstallId(value)
        return value
    }

    private fun sha256(value: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun detectCountry(): String {
        return try {
            val tm =
                context.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager

            when {
                !tm.simCountryIso.isNullOrEmpty() ->
                    tm.simCountryIso.uppercase()

                !tm.networkCountryIso.isNullOrEmpty() ->
                    tm.networkCountryIso.uppercase()

                else ->
                    context.resources.configuration.locales[0].country.uppercase()
            }
        } catch (e: Exception) {
            context.resources.configuration.locales[0].country.uppercase()
        }
    }

    private fun JSONObject.putCountryIfValid(): JSONObject {
        val country = detectCountry().trim().uppercase()
        if (country.length == 2) {
            put("country", country)
        }
        return this
    }
}

internal const val SDK_VERSION_HEADER = "X-ITW-SDK-Version"

internal fun sdkVersionHeaderValue(): String = ITWingSDK.VERSION

internal class RealtimeRequestException(val statusCode: Int, message: String) : IllegalStateException(message)
