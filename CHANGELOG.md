# Changelog

## ITWingSDK v1.85

- Replaced rewarded-interstitial preloader-only loading with Google’s direct `RewardedInterstitialAd.load` path so a valid AdMob request is actually attempted before custom fallback.
- Made Admin delivery mode authoritative for rewarded and rewarded-interstitial placements, including strict `custom_only`, `admob_only`, and `disabled` behavior.
- Delayed the fallback timeout until the AdMob request has actually started, preserving custom fallback only for the configured fallback mode after a terminal AdMob failure.

## ITWingSDK v1.83

- Hardened Google Play subscription checkout against billing readiness races and premature success responses.
- Kept all Admin-configured paywall products visible while validating the selected product and offer before checkout.
- Moved acknowledgement after server verification and made restore completion wait for asynchronous verification.
- Rejected false-positive server verification responses and corrected purchase-dialog lifecycle cleanup.


- Added the approved responsive full-screen paywall with admin-managed copy, benefit rows, recommended-plan selection, localized store pricing, restore/legal actions, and once-per-day eligible foreground presentation.
- Preserved Google Play product, offer, entitlement, restore, plan-change, and ad suppression behavior while preventing paywall and fullscreen-ad stacking.

## ITWingSDK v1.82

- Fixed the rewarded AdMob initialization race: rewarded and rewarded-interstitial requests now wait for Google Mobile Ads readiness before loading.
- Added provider-aware rewarded load telemetry and retained custom creative fallback only after an AdMob load or presentation failure.

## ITWingSDK v1.81

- Restored AdMob-first rewarded and rewarded-interstitial delivery when custom creatives are configured as fallbacks.
- Replaced the rewarded opt-in “Not now” action with “Buy Premium”, opening the existing purchase flow without changing billing callbacks.

## ITWingSDK v1.79

- Published the approved full-screen paywall interaction and visual parity updates.
- Preserved Google Play billing, restore, entitlement, plan-change, and ad suppression behavior.

## ITWingSDK v1.80

- Corrected the release package to include the selected-plan radio check drawable.

## ITWingSDK v1.71

- Added the approved admin-managed responsive full-screen paywall with once-per-day eligible foreground presentation.
- Preserved Google Play billing, restore, entitlement, plan-change, and ad suppression behavior while preventing overlapping paywall and fullscreen-ad presentations.

## ITWingSDK v1.70

- Matched the subscription purchase dialog’s card surface, colors, and window
  treatment to the approved SDK action dialog presentation.
- Preserved Google Play billing, restore, product selection, entitlement, and
  ad behavior.

## ITWingSDK v1.69

- Made the SDK subscription purchase dialog use the same opaque SDK-card window
  treatment as the action dialog instead of the previous glass/transparent
  window treatment.
- Preserved Google Play billing, restore, product selection, and entitlement
  behavior.

## ITWingSDK v1.68

- Fixed automatic App Open ads on process resume when Android delivers the
  process foreground callback before the resumed Activity callback.
- Preserved the existing splash, manual App Open, interstitial, banner, native,
  frequency, and request throttling behavior.

## ITWingSDK v1.67

- Fixed splash and manual App Open requests racing Google Mobile Ads initialization.
- Added a bounded readiness wait and explicit App Open load-failure telemetry.

## ITWingSDK v1.66

- Correctly carries the v1.65.1 stable subscription identity persistence fix
  under the required `v1.<minor>` release convention.
- Adds release-time validation that rejects patch-style SDK versions.

## ITWingSDK v1.65.1

- Correct the runtime SDK version reported by `ITWingSDK.VERSION`.
- Persist the verified subscription credit identity for active products.

## ITWingSDK v1.65

- Exposes the verified, non-secret subscription credit identity returned by
  the backend so app-owned realtime ledgers survive reinstall and token
  rotation correlation.
- Preserves the identity through entitlement restore and clears it when the
  verified entitlement becomes inactive.

## ITWingSDK v1.64

- Hardened the universal inline view so renderer binding is deferred outside
  attachment traversal and cancelled safely on detach.
- Preserved existing placement, provider, fullscreen, shimmer, and recovery
  behavior while reducing lifecycle-time work that can contribute to input
  dispatch stalls.

## ITWingSDK v1.63

- Fixed a production `ClassCastException` in `ITWingAdView` during attachment and asynchronous refresh.
- Hardened universal inline placement and renderer resolution against malformed runtime configuration and unsafe casts.
- Improved attach/detach/config-refresh safety without changing placement, rendering, or provider behavior.

## ITWingSDK v1.62

- Unified `ITWingAdView` integration for current placement-driven Native and
  Banner rendering.
- Stabilized screen-edge collapsible Top/Bottom banners and post-interstitial
  Native/Banner recovery.
- Hardened malformed-config handling, daily placement caps, Banner refresh
  intervals, lifecycle safety, and release/R8 behavior.
- Updated Premium, dialog, loading, Exit rating/feedback/review, and Admin
  theming consistency, including shared SDK CTA geometry.
- Modernized the example app and current public integration documentation.

## ITWingSDK v1.61

- Added explicit AdMob/custom provider attribution and per-request IDs to ad
  load telemetry so request, load, and impression reporting can be correlated
  without changing ad selection behavior.
- Preserved exact collapsible top/bottom request metadata and added bounded
  debug tracing for resolved type, request direction, and served collapsible
  result.
- Ensured Native post-interstitial recovery commits the approved shimmer for a
  render frame before starting the normal provider request; no arbitrary delay
  or fallback-preemption was added.

## ITWingSDK v1.60

- Added the public XML `ITWingAdView` that resolves a host-supplied placement
  name to the configured Native or Banner renderer without changing the host
  layout contract.
- Hardened malformed placement-format/config boundaries so invalid values fall
  back safely instead of crashing Terms or startup preload.
- Preserved collapsible top/bottom requests and post-interstitial first-touch
  inline recovery on the approved v1.57 runtime behavior.

## ITWingSDK v1.59.1

- Armed post-interstitial inline suppression when a fullscreen ad is actually
  shown, preventing destination Native/Banner loads from racing ahead of the
  first-touch release boundary.
- Preserved the admin suppression switch and the normal shimmer, AdMob-first,
  and Custom-fallback loading path.

## ITWingSDK v1.59

- Restored the approved v1.57 runtime baseline and layouts.
- Added safe collapsible-banner requests for supported top and bottom metadata.
- Added first-touch post-interstitial inline-ad recovery for current destination
  Native and Banner containers, preserving the normal shimmer, AdMob-first, and
  Custom-fallback loading path.

## ITWingSDK v1.58

- Hardened placement-format conversion against malformed or unsupported values.
- Improved interstitial preload and in-app-update safety.
- Added input-dispatch and lifecycle protection around inline-ad recovery.
- Preserved post-interstitial shimmer restoration and single-shot callbacks.
- Centralized collapsible-banner metadata mapping for `top` and `bottom`.
- Recorded whether a loaded banner was actually collapsible while retaining
  normal-banner fallback behavior.
- Preserved existing ad eligibility, frequency, and provider-selection rules.
