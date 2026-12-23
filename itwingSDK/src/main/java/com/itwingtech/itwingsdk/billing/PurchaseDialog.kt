package com.itwingtech.itwingsdk.billing

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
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
import com.itwingtech.itwingsdk.ui.SdkDialogWindow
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

        title.text = paywall.headline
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

        var dialog: AlertDialog? = null
        val rows = mutableListOf<LinearLayout>()
        val selectableProducts = products.toList()
        val defaultIndex = selectableProducts.indexOfFirst { it.id == paywall.defaultProductId || it.productId == paywall.defaultProductId }
            .takeIf { it >= 0 } ?: 0
        var selectedIndex = defaultIndex

        fun rowBackground(selected: Boolean): GradientDrawable = GradientDrawable().apply {
            setColor(if (selected) ColorUtils.setAlphaComponent(primaryColor, 0x12) else Color.WHITE)
            setStroke(activity.dp(if (selected) 2 else 1), if (selected) primaryColor else Color.rgb(220, 226, 237))
            cornerRadius = activity.dp(17).toFloat()
        }

        fun renderSelection() {
            rows.forEachIndexed { index, row ->
                val selected = index == selectedIndex
                row.background = rowBackground(selected)
                row.findViewById<android.widget.ImageView>(R.id.itwing_purchase_product_radio)
                    .setImageResource(if (selected) R.drawable.itwing_purchase_radio_selected else R.drawable.itwing_purchase_radio_unselected)
                row.contentDescription = selectableProducts[index].displayName(detailsProvider(selectableProducts[index])) + if (selected) ", selected" else ", not selected"
            }
            val product = selectableProducts.getOrNull(selectedIndex)
            val owned = product != null && currentSubscription?.active == true && product.productId.trim() in ownedProductIds
            continueButton.text = if (owned) "Active purchase" else product?.let { actionTitle(it, detailsProvider(it), paywall) } ?: paywall.ctaLabel
            continueButton.isEnabled = !owned
            continueButton.alpha = if (owned) 0.72f else 1f
            product?.let {
                val oneTime = it.billingProductType() == BillingClient.ProductType.INAPP || it.billingPeriod.equals("lifetime", true)
                renewalNote.text = if (oneTime) {
                    "One-time purchase for lifetime access."
                } else {
                    val price = it.displayPrice(detailsProvider(it))
                    if (price.startsWith("See price", ignoreCase = true)) {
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
            )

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
            val product = selectableProducts.getOrNull(selectedIndex) ?: return@setOnClickListener
            if (activity.isFinishing || activity.isDestroyed) {
                deliverResult(failedResult("Activity is not available."))
                dialog?.dismiss()
                return@setOnClickListener
            }
            continueButton.isEnabled = false
            progress.visibility = View.VISIBLE
            continueButton.text = "Opening Google Play..."
            status.visibility = View.VISIBLE
            status.text = "Opening secure Google Play checkout..."
            launcher(product) { result ->
                activity.runOnUiThread {
                    deliverResult(result)
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                        progress.visibility = View.GONE
                        status.text = "Purchase completed successfully."
                        dialog?.dismiss()
                    } else {
                        progress.visibility = View.GONE
                        continueButton.isEnabled = true
                        continueButton.text = selectableProducts.getOrNull(selectedIndex)?.let { actionTitle(it, detailsProvider(it), paywall) }
                            ?: paywall.ctaLabel
                        status.visibility = View.VISIBLE
                        status.text = result.debugMessage.takeIf { it.isNotBlank() }
                            ?: "Google Play Billing could not open this purchase. Please try again."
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
                isEnabled = false
                progress.visibility = View.VISIBLE
                status.visibility = View.VISIBLE
                status.text = "Checking your purchases..."
                text = "Checking..."
                restore?.invoke { active ->
                    activity.runOnUiThread {
                        progress.visibility = View.GONE
                        isEnabled = true
                        text = if (active) "Restored" else paywall.restoreLabel
                        status.visibility = View.VISIBLE
                        status.text = if (active) "Your purchase was restored successfully." else "No active purchase was found on this Google Play account."
                    }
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

        dialog = AlertDialog.Builder(activity)
            .setView(content)
            .create()

        val previousStatusBarColor = activity.window.statusBarColor
        val previousNavigationBarColor = activity.window.navigationBarColor
        val previousSystemUiVisibility = activity.window.decorView.systemUiVisibility
        fun applyPaywallBars() {
            activity.window.statusBarColor = Color.rgb(238, 244, 255)
            activity.window.navigationBarColor = Color.rgb(238, 244, 255)
            activity.window.decorView.systemUiVisibility = previousSystemUiVisibility or
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        fun restorePaywallBars() {
            activity.window.statusBarColor = previousStatusBarColor
            activity.window.navigationBarColor = previousNavigationBarColor
            activity.window.decorView.systemUiVisibility = previousSystemUiVisibility
        }

        dialog.setOnCancelListener {
            deliverCancellation()
        }
        dialog.setOnDismissListener {
            restorePaywallBars()
            deliverCancellation()
        }
        dialog.setOnShowListener {
            applyPaywallBars()
            SdkDialogWindow.apply(
                dialog.window,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                statusBarColor = Color.rgb(238, 244, 255),
                navigationBarColor = Color.rgb(238, 244, 255),
            )
            cancelButton.setOnClickListener {
                deliverCancellation()
                dialog.dismiss()
            }
            closeButton.setOnClickListener {
                deliverCancellation()
                dialog.dismiss()
            }
        }
        runCatching {
            dialog.show()
        }.onFailure {
            deliverResult(failedResult(it.message ?: "Could not open purchase options."))
        }
    }

    private fun SubscriptionProductConfig.displayPrice(details: ProductDetails?): String {
        return googleCurrentFormattedPrice(details, this)
            ?: googleFormattedPrice(details, this)
            ?: formattedConfiguredPrice()
            ?: "See price in Google Play"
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
