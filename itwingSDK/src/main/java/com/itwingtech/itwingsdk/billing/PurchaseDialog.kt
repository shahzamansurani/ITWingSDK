package com.itwingtech.itwingsdk.billing

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ProductDetails
import com.google.android.material.button.MaterialButton
import com.itwingtech.itwingsdk.R
import com.itwingtech.itwingsdk.core.SubscriptionProductConfig
import com.itwingtech.itwingsdk.core.SubscriptionPlanInfo
import com.itwingtech.itwingsdk.core.PaywallConfig
import com.itwingtech.itwingsdk.core.ITWingSDK
import com.itwingtech.itwingsdk.ui.SdkDialogTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.concurrent.atomic.AtomicBoolean

internal object PurchaseDialog {
    fun show(
        activity: Activity,
        products: List<SubscriptionProductConfig>,
        primaryColor: Int,
        detailsProvider: (SubscriptionProductConfig) -> ProductDetails?,
        ownedProductIds: Set<String>,
        currentSubscription: SubscriptionPlanInfo?,
        paywall: PaywallConfig = PaywallConfig(),
        launcher: (SubscriptionProductConfig, (BillingResult) -> Unit) -> Unit,
        restore: (((Boolean) -> Unit) -> Unit)? = null,
        onResult: (BillingResult) -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) {
            onResult(failedResult("Activity is not available."))
            return
        }

        if (products.isEmpty()) {
            onResult(failedResult("No subscription or in-app products are configured."))
            return
        }

        val content = LayoutInflater.from(activity).inflate(R.layout.dialog_purchase, null, false)
        val list = content.findViewById<LinearLayout>(R.id.itwing_purchase_products)
        val title = content.findViewById<TextView>(R.id.itwing_purchase_title)
        val subtitle = content.findViewById<TextView>(R.id.itwing_purchase_subtitle)
        val status = content.findViewById<TextView>(R.id.itwing_purchase_status)
        val renewalNote = content.findViewById<TextView>(R.id.itwing_purchase_renewal_note)
        val benefits = content.findViewById<LinearLayout>(R.id.itwing_purchase_benefits)
        val continueButton = content.findViewById<MaterialButton>(R.id.itwing_purchase_continue)
        val progress = content.findViewById<android.widget.ProgressBar>(R.id.itwing_purchase_progress)
        val restoreLink = content.findViewById<TextView>(R.id.itwing_purchase_restore)
        val restoreProgress = content.findViewById<android.widget.ProgressBar>(R.id.itwing_purchase_restore_progress)
        val termsLink = content.findViewById<TextView>(R.id.itwing_purchase_terms)
        val privacyLink = content.findViewById<TextView>(R.id.itwing_purchase_privacy)
        val cancelButton = content.findViewById<MaterialButton>(R.id.itwing_purchase_cancel)
        val closeButton = content.findViewById<ImageButton>(R.id.itwing_purchase_close)
        val resultDelivered = AtomicBoolean(false)
        SdkDialogTheme.apply(content.findViewById(R.id.itwing_purchase_surface), activity)
        val titleColor = SdkDialogTheme.color(activity, "dialog_title_color", Color.rgb(17, 24, 39))
        val descriptionColor = SdkDialogTheme.color(activity, "dialog_description_color", Color.rgb(102, 112, 133))
        val closeColor = SdkDialogTheme.color(activity, "dialog_close_icon_color", descriptionColor)
        title.setTextColor(titleColor)
        subtitle.setTextColor(descriptionColor)
        closeButton.imageTintList = ColorStateList.valueOf(closeColor)
        progress.indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        restoreProgress.indeterminateTintList = ColorStateList.valueOf(primaryColor)
        (closeButton.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { params ->
            params.topMargin = activity.dp(8)
            params.marginEnd = activity.dp(16)
            closeButton.layoutParams = params
        }

        fun deliverResult(result: BillingResult) {
            if (resultDelivered.compareAndSet(false, true)) {
                onResult(result)
            }
        }

        fun deliverCancellation() {
            deliverResult(
                BillingResult.newBuilder()
                    .setResponseCode(BillingClient.BillingResponseCode.USER_CANCELED)
                    .setDebugMessage("Purchase options were closed by the user.")
                    .build()
            )
        }

        var overlayParent: ViewGroup? = null
        var overlayRemoved = false

        val previousStatusBarColor = activity.window.statusBarColor
        val previousNavigationBarColor = activity.window.navigationBarColor
        val previousSystemUiVisibility = activity.window.decorView.systemUiVisibility
        fun applyPaywallBars() {
            activity.window.statusBarColor = Color.rgb(238, 244, 255)
            activity.window.navigationBarColor = Color.WHITE
            activity.window.decorView.systemUiVisibility = previousSystemUiVisibility or
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        fun restorePaywallBars() {
            activity.window.statusBarColor = previousStatusBarColor
            activity.window.navigationBarColor = previousNavigationBarColor
            activity.window.decorView.systemUiVisibility = previousSystemUiVisibility
        }
        fun closeOverlay(cancel: Boolean = true) {
            if (overlayRemoved) return
            overlayRemoved = true
            overlayParent?.removeView(content)
            restorePaywallBars()
            if (cancel) deliverCancellation()
        }

        title.text = if (paywall.headline.trim().equals("Go Premium", ignoreCase = true)) {
            buildSpannedString {
                color(titleColor) { append("Go ") }
                color(primaryColor) { append("Premium") }
            }
        } else {
            paywall.headline
        }
        val hasActivePurchase = currentSubscription?.active == true
        subtitle.text = paywall.subtitle
        if (hasActivePurchase) {
            status.visibility = View.VISIBLE
            status.text = currentSubscription?.activeDescription()
                ?: "Premium is active. Ads are disabled for products configured to remove ads."
            status.setTextColor(descriptionColor)
        }

        paywall.benefits.take(5).forEach { benefit ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, activity.dp(4), 0, activity.dp(4))
                contentDescription = benefit
            }
            val icon = TextView(activity).apply {
                text = "✓"
                gravity = android.view.Gravity.CENTER
                setTextColor(primaryColor)
                textSize = 12f
                background = activity.getDrawable(R.drawable.itwing_benefit_icon_bg)
            }
            row.addView(icon, LinearLayout.LayoutParams(activity.dp(34), activity.dp(34)))
            val label = TextView(activity).apply {
                text = benefit
                setTextColor(titleColor)
                textSize = 14f
                setPadding(activity.dp(12), 0, 0, 0)
            }
            row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            benefits.addView(row)
        }

        val rows = mutableListOf<LinearLayout>()
        val selectableProducts = products.toList()
        val defaultIndex = selectableProducts.indexOfFirst { it.id == paywall.defaultProductId || it.productId == paywall.defaultProductId }
            .takeIf { it >= 0 } ?: 0
        var selectedIndex = defaultIndex
        var isBusy = false
        var transientStatusRunnable: Runnable? = null

        fun showStatus(
            message: String,
            error: Boolean = false,
            success: Boolean = false,
            transient: Boolean = false,
        ) {
            transientStatusRunnable?.let { content.removeCallbacks(it) }
            status.visibility = View.VISIBLE
            status.text = message
            val textColor = when {
                error -> Color.rgb(185, 28, 28)
                success -> Color.rgb(22, 101, 52)
                else -> descriptionColor
            }
            val fillColor = when {
                error -> Color.rgb(254, 242, 242)
                success -> Color.rgb(240, 253, 244)
                else -> Color.rgb(248, 250, 252)
            }
            val strokeColor = when {
                error -> Color.rgb(252, 165, 165)
                success -> Color.rgb(134, 239, 172)
                else -> Color.rgb(226, 232, 240)
            }
            status.setTextColor(textColor)
            status.background = GradientDrawable().apply {
                setColor(fillColor)
                setStroke(activity.dp(1), strokeColor)
                cornerRadius = activity.dp(14).toFloat()
            }
            if (transient) {
                transientStatusRunnable = Runnable {
                    status.visibility = View.GONE
                }
                transientStatusRunnable?.let { content.postDelayed(it, 3_000L) }
            }
        }

        fun setBusy(busy: Boolean, buttonLabel: String? = null, restoreOnly: Boolean = false) {
            isBusy = busy
            continueButton.isEnabled = !busy && !restoreOnly
            restoreLink.isEnabled = !busy
            continueButton.alpha = if (busy) 0.84f else 1f
            restoreLink.alpha = if (busy) 0.55f else 1f
            rows.forEach { it.isEnabled = !busy }
            progress.visibility = if (busy && !restoreOnly) View.VISIBLE else View.GONE
            restoreProgress.visibility = if (busy && restoreOnly) View.VISIBLE else View.GONE
            if (buttonLabel != null) continueButton.text = buttonLabel
        }

        fun rowBackground(selected: Boolean): GradientDrawable = GradientDrawable().apply {
            setColor(if (selected) ColorUtils.setAlphaComponent(primaryColor, 0x12) else Color.WHITE)
            setStroke(activity.dp(if (selected) 2 else 1), if (selected) primaryColor else Color.rgb(220, 226, 237))
            cornerRadius = activity.dp(17).toFloat()
        }

        fun renderSelection() {
            rows.forEachIndexed { index, row ->
                val selected = index == selectedIndex
                row.background = rowBackground(selected)
                row.findViewById<android.widget.ImageView>(R.id.itwing_purchase_product_radio).apply {
                    setImageDrawable(
                        if (selected) selectedRadioDrawable(activity, primaryColor)
                        else activity.getDrawable(R.drawable.itwing_purchase_radio_unselected)
                    )
                    contentDescription = if (selected) "Selected" else "Not selected"
                }
                row.contentDescription = selectableProducts[index].displayName(detailsProvider(selectableProducts[index])) + if (selected) ", selected" else ", not selected"
            }
            val product = selectableProducts.getOrNull(selectedIndex)
            val owned = product != null && currentSubscription?.active == true && product.productId.trim() in ownedProductIds
            continueButton.text = if (owned) "Active purchase" else product?.let { actionTitle(it, detailsProvider(it), paywall) } ?: paywall.ctaLabel
            continueButton.isEnabled = !owned && !isBusy
            continueButton.alpha = if (owned) 0.72f else 1f
            product?.let {
                val oneTime = it.billingProductType() == BillingClient.ProductType.INAPP || it.billingPeriod.equals("lifetime", true)
                renewalNote.text = if (oneTime) {
                    "One-time purchase for lifetime access."
                } else {
                    val price = it.displayPrice(detailsProvider(it))
                    if (price.equals("Price unavailable", ignoreCase = true)) {
                        "Renews automatically.\nCancel anytime in Google Play."
                    } else {
                        "Renews automatically at $price.\nCancel anytime in Google Play."
                    }
                }
            }
        }

        selectableProducts.forEachIndexed { index, product ->
            val productType = product.billingProductType()
            val details = detailsProvider(product)
            val row = LayoutInflater.from(activity)
                .inflate(R.layout.item_purchase_product, list, false) as LinearLayout
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = activity.dp(10) }

            row.findViewById<TextView>(R.id.itwing_purchase_product_name).apply {
                text = product.displayName(details)
                setTextColor(titleColor)
            }
            row.findViewById<TextView>(R.id.itwing_purchase_product_price).apply {
                text = product.displayPrice(details)
                setTextColor(primaryColor)
            }
            row.findViewById<TextView>(R.id.itwing_purchase_product_offer).apply {
                val offerText = product.offerText(details)
                visibility = if (offerText.isNullOrBlank()) View.GONE else View.VISIBLE
                text = offerText.orEmpty()
            }
            row.findViewById<TextView>(R.id.itwing_purchase_product_period).apply {
                text = if (productType == BillingClient.ProductType.INAPP) {
                    "One-time purchase"
                } else {
                    details?.subscriptionPeriodLabel(product) ?: product.billingPeriod.replaceFirstChar { it.titlecase() }
                }
                setTextColor(descriptionColor)
            }
            row.findViewById<TextView>(R.id.itwing_purchase_product_price_period).text = when {
                productType == BillingClient.ProductType.INAPP -> "one-time"
                product.billingPeriod.equals("yearly", true) || product.billingPeriod.equals("annual", true) -> "/ year"
                product.billingPeriod.equals("weekly", true) -> "/ week"
                else -> "/ month"
            }

            val description = details?.description?.takeIf { it.isNotBlank() }
                ?: product.metadata["description"]?.toString()?.takeIf { it.isNotBlank() }
                ?: product.entitlements.entries.joinToString(", ") { it.key.replace('_', ' ') }.takeIf { it.isNotBlank() }
                ?: "Secure Google Play checkout. Active purchases are restored automatically."
            rows += row
            row.setOnClickListener { selectedIndex = index; renderSelection() }
            list.addView(row)
        }

        continueButton.backgroundTintList = ColorStateList.valueOf(primaryColor)
        continueButton.rippleColor = ColorStateList.valueOf(primaryColor.withAlpha(0x33))
        continueButton.setOnClickListener {
            if (isBusy) return@setOnClickListener
            val product = selectableProducts.getOrNull(selectedIndex) ?: return@setOnClickListener
            if (activity.isFinishing || activity.isDestroyed) {
                deliverResult(failedResult("Activity is not available."))
                closeOverlay()
                return@setOnClickListener
            }
            setBusy(true, "Opening Google Play…")
            showStatus("Opening secure Google Play checkout…")
            launcher(product) { result ->
                activity.runOnUiThread {
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                        setBusy(false)
                        showStatus("Purchase completed successfully.", success = true)
                        deliverResult(result)
                        closeOverlay(cancel = false)
                    } else {
                        setBusy(false)
                        renderSelection()
                        val message = if (result.responseCode == BillingClient.BillingResponseCode.USER_CANCELED) {
                            "Purchase canceled. You can try again whenever you’re ready."
                        } else {
                            safeBillingErrorMessage(result)
                        }
                        showStatus(
                            message,
                            error = result.responseCode != BillingClient.BillingResponseCode.USER_CANCELED,
                            transient = true,
                        )
                    }
                }
            }
        }
        renderSelection()

        restoreLink.apply {
            visibility = if (restore == null) View.GONE else View.VISIBLE
            setTextColor(primaryColor)
            text = paywall.restoreLabel
            setOnClickListener {
                if (isBusy) return@setOnClickListener
                setBusy(true, restoreOnly = true)
                showStatus("Checking your purchases…")
                runCatching {
                    restore?.invoke { active ->
                        activity.runOnUiThread {
                            setBusy(false)
                            renderSelection()
                            if (active) {
                                showStatus("Your purchase was restored successfully.", success = true)
                            } else {
                                showStatus("No active purchase was found on this Google Play account.")
                            }
                        }
                    }
                }.onFailure {
                    setBusy(false)
                    renderSelection()
                    showStatus("Could not check your purchases. Please try again.", error = true)
                }
            }
        }

        content.findViewById<android.widget.ScrollView>(R.id.itwing_purchase_scroll).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setOnTouchListener { _, event -> event.actionMasked == android.view.MotionEvent.ACTION_MOVE }
        }

        termsLink.setOnClickListener { openLegal(activity, "terms", "Terms of Use") }
        privacyLink.setOnClickListener { openLegal(activity, "privacy", "Privacy Policy") }

        cancelButton.apply {
            setTextColor(Color.rgb(100, 116, 139))
            rippleColor = ColorStateList.valueOf(primaryColor.withAlpha(0x18))
        }

        cancelButton.setOnClickListener { closeOverlay() }
        closeButton.setOnClickListener { closeOverlay() }
        content.isFocusableInTouchMode = true
        content.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                closeOverlay()
                true
            } else false
        }
        runCatching {
            applyPaywallBars()
            overlayParent = activity.findViewById(android.R.id.content)
            overlayParent?.addView(
                content,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            content.requestFocus()
        }.onFailure {
            restorePaywallBars()
            deliverResult(failedResult(it.message ?: "Could not open purchase options."))
        }
    }

    private fun SubscriptionProductConfig.displayPrice(details: ProductDetails?): String {
        return googleCurrentFormattedPrice(details, this)
            ?: googleFormattedPrice(details, this)
            ?: formattedConfiguredPrice()
            ?: "Price unavailable"
    }

    private fun actionTitle(
        product: SubscriptionProductConfig,
        details: ProductDetails?,
        paywall: PaywallConfig,
    ): String {
        val label = product.displayName(details).trim().removeSuffix(" Plan").trim().ifBlank {
            product.billingPeriod.replace('_', ' ').replaceFirstChar { it.titlecase() }
        }.lowercase()
        val configured = paywall.ctaLabel.trim()
        if (configured.contains("{plan}", ignoreCase = true)) {
            return configured.replace("{plan}", label.lowercase(), ignoreCase = true)
        }
        if (configured.equals("Subscribe yearly", ignoreCase = true) || configured.equals("Continue", ignoreCase = true)) {
            return if (product.billingProductType() == BillingClient.ProductType.INAPP || product.billingPeriod.equals("lifetime", true)) {
                "Buy ${label.lowercase()}"
            } else {
                "Subscribe ${label.lowercase()}"
            }
        }
        return configured.ifBlank { "Subscribe ${label.lowercase()}" }
    }

    /** Never expose store diagnostics, product IDs, package names, or admin metadata in the paywall. */
    private fun safeBillingErrorMessage(result: BillingResult): String = when (result.responseCode) {
        BillingClient.BillingResponseCode.ITEM_UNAVAILABLE ->
            "This plan is temporarily unavailable. Please choose another plan or try again later."
        BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
        BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
        BillingClient.BillingResponseCode.NETWORK_ERROR ->
            "Google Play is temporarily unavailable. Check your connection and try again."
        BillingClient.BillingResponseCode.BILLING_UNAVAILABLE ->
            "Purchases are not available on this device right now."
        BillingClient.BillingResponseCode.DEVELOPER_ERROR ->
            "This purchase could not be started. Please try again later."
        else -> "We couldn’t complete the purchase. Please try again."
    }

    private fun selectedRadioDrawable(activity: Activity, primaryColor: Int): Drawable {
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(primaryColor)
        }
        val check = activity.getDrawable(R.drawable.itwing_purchase_radio_check)
            ?: return circle
        return android.graphics.drawable.LayerDrawable(arrayOf(circle, check))
    }

    private fun openLegal(activity: Activity, kind: String, title: String) {
        val url = ITWingSDK.getAppUrl(kind)?.trim().orEmpty()
        if (url.isNotBlank()) {
            runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                .onFailure { showLegalContent(activity, kind, title) }
            return
        }
        showLegalContent(activity, kind, title)
    }

    private fun showLegalContent(activity: Activity, kind: String, title: String) {
        val content = ITWingSDK.getLegalContent(kind)?.trim().orEmpty()
        if (content.isBlank()) return
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(content)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun SubscriptionProductConfig.displayName(details: ProductDetails?): String {
        val adminName = name.trim().takeIf { it.isNotBlank() }
        if (adminName != null) return adminName
        val playName = runCatching { details?.name }.getOrNull()?.takeIf { it.isNotBlank() }
        if (playName != null) return playName
        return details?.title
            ?.substringBefore("(", details.title)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: productId.trim()
    }

    private fun SubscriptionProductConfig.offerText(details: ProductDetails?): String? {
        val label = metadata.stringValue("offer_label")
            ?: metadata.stringValue("discount_label")
            ?: metadata.stringValue("promo_label")
        val original = metadata.stringValue("formatted_original_price")
            ?: metadata.stringValue("original_price")
            ?: metadata.stringValue("old_price")
            ?: metadata.stringValue("regular_price")
            ?: metadata.stringValue("compare_at_price")
        val current = googleCurrentFormattedPrice(details, this)
        val recurring = googleFormattedPrice(details, this)
        if (!current.isNullOrBlank() && !recurring.isNullOrBlank() && current != recurring) {
            return "${label ?: "Intro offer"}: $current, then $recurring"
        }
        if (!original.isNullOrBlank()) {
            return "${label ?: "Limited offer"}: was $original"
        }
        return label
    }

    private fun SubscriptionProductConfig.formattedConfiguredPrice(): String? {
        val value = price ?: return null
        val amount = "%.2f".format(java.util.Locale.US, value)
        return currency?.takeIf { it.isNotBlank() }?.let { "$it $amount" } ?: amount
    }

    private fun SubscriptionPlanInfo.activeDescription(): String {
        val expiry = when {
            !active -> "Expired"
            !expiresAt.isNullOrBlank() -> "Expires ${formatExpiry(expiresAt)}"
            productType.equals("inapp", ignoreCase = true) -> "Lifetime access"
            else -> "Expiry is syncing from Google Play"
        }
        val period = billingPeriod.replace('_', ' ').replaceFirstChar { it.titlecase() }
        return "Premium is active\nPlan: $name\nBilling: $period\n$expiry"
    }

    private fun formatExpiry(value: String): String = runCatching {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
            .withZone(ZoneId.systemDefault())
            .format(Instant.parse(value))
    }.getOrDefault(value)

    private fun googleCurrentFormattedPrice(details: ProductDetails?, product: SubscriptionProductConfig): String? {
        if (details == null) return null
        return details.subscriptionOfferDetails
            ?.firstOrNull { offer ->
                (product.basePlanId.isNullOrBlank() || offer.basePlanId == product.basePlanId) &&
                    (product.offerId.isNullOrBlank() || offer.offerId == product.offerId)
            }
            ?.pricingPhases
            ?.pricingPhaseList
            ?.firstOrNull()
            ?.formattedPrice
            ?.takeIf { it.isNotBlank() }
            ?: details.subscriptionOfferDetails
            ?.firstOrNull { offer -> product.basePlanId.isNullOrBlank() || offer.basePlanId == product.basePlanId }
            ?.pricingPhases
            ?.pricingPhaseList
            ?.firstOrNull()
            ?.formattedPrice
            ?.takeIf { it.isNotBlank() }
            ?: oneTimeFormattedPrice(details)
    }

    private fun googleFormattedPrice(details: ProductDetails?, product: SubscriptionProductConfig): String? {
        if (details == null) return null
        return details.subscriptionOfferDetails
            ?.firstOrNull { offer ->
                (product.basePlanId.isNullOrBlank() || offer.basePlanId == product.basePlanId) &&
                    (product.offerId.isNullOrBlank() || offer.offerId == product.offerId)
            }
            ?.pricingPhases
            ?.pricingPhaseList
            ?.lastOrNull()
            ?.formattedPrice
            ?.takeIf { it.isNotBlank() }
            ?: details.subscriptionOfferDetails
            ?.firstOrNull { offer -> product.basePlanId.isNullOrBlank() || offer.basePlanId == product.basePlanId }
            ?.pricingPhases
            ?.pricingPhaseList
            ?.lastOrNull()
            ?.formattedPrice
            ?.takeIf { it.isNotBlank() }
            ?: oneTimeFormattedPrice(details)
    }

    private fun oneTimeFormattedPrice(details: ProductDetails): String? = runCatching {
        val oneTime = details.javaClass.methods
            .firstOrNull { it.name == "getOneTimePurchaseOfferDetails" }
            ?.invoke(details)
        oneTime?.javaClass?.methods
            ?.firstOrNull { it.name == "getFormattedPrice" }
            ?.invoke(oneTime) as? String
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun Map<String, Any?>.stringValue(key: String): String? =
        this[key]?.toString()?.trim()?.takeIf { it.isNotBlank() }

    private fun ProductDetails.subscriptionPeriodLabel(product: SubscriptionProductConfig): String? {
        val phase = subscriptionOfferDetails
            ?.firstOrNull { offer ->
                (product.basePlanId.isNullOrBlank() || offer.basePlanId == product.basePlanId) &&
                    (product.offerId.isNullOrBlank() || offer.offerId == product.offerId)
            }
            ?.pricingPhases
            ?.pricingPhaseList
            ?.lastOrNull()
            ?: subscriptionOfferDetails
            ?.firstOrNull { offer -> product.basePlanId.isNullOrBlank() || offer.basePlanId == product.basePlanId }
            ?.pricingPhases
            ?.pricingPhaseList
            ?.lastOrNull()
            ?: return null
        return when (phase.billingPeriod) {
            "P1W" -> "Weekly subscription"
            "P1M" -> "Monthly subscription"
            "P3M" -> "3 month subscription"
            "P6M" -> "6 month subscription"
            "P1Y" -> "Yearly subscription"
            else -> "Subscription"
        }
    }

    private fun SubscriptionProductConfig.billingProductType(): String {
        val configured = productType.ifBlank {
            metadata["product_type"]?.toString().orEmpty()
        }.lowercase()
        return when (configured) {
            "inapp", "in_app", "one_time", "one-time", "one_time_product", "iap", "consumable", "non_consumable" -> BillingClient.ProductType.INAPP
            else -> if (billingPeriod == "lifetime") BillingClient.ProductType.INAPP else BillingClient.ProductType.SUBS
        }
    }

    private fun failedResult(message: String): BillingResult =
        BillingResult.newBuilder()
            .setResponseCode(BillingClient.BillingResponseCode.ERROR)
            .setDebugMessage(message)
            .build()

    private fun Int.withAlpha(alpha: Int): Int =
        Color.argb(alpha, Color.red(this), Color.green(this), Color.blue(this))

    private fun Activity.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun Activity.dialogWidth(): Int {
        val screenWidth = resources.displayMetrics.widthPixels
        val maxWidth = dp(430)
        val horizontalMargin = dp(28)
        return minOf(maxWidth, screenWidth - horizontalMargin).coerceAtLeast(dp(300))
    }
}
