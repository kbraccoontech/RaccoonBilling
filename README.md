# Easy Play Billing

[![JitPack](https://jitpack.io/v/kbraccoontech/easy-play-billing.svg)](https://jitpack.io/#kbraccoontech/easy-play-billing)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)

Google Play subscriptions and in-app purchases for Android, with a small Kotlin API.

- **Product IDs only.** Base plans, offers, prices and free trials are read from Google Play.
- **One flag for premium.** `EasyBilling.isPremium` is a `StateFlow<Boolean>`, available offline.

Version 0.1.1. Verify purchase, trial, cancel, restore and refund with your own Play Console products before release.

## Installation

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.kbraccoontech:easy-play-billing:v0.1.1")
}
```

Requires min SDK 23 and compile SDK 35 or higher. Works with Jetpack Compose and with XML views.

## Setup

Initialize once in your `Application` class and register it in the manifest (`android:name`).

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        EasyBilling.init(
            this,
            BillingConfig(
                products = listOf(
                    BillingProduct("premium_weekly", ProductKind.SUBSCRIPTION),
                    BillingProduct("premium_lifetime", ProductKind.ONE_TIME),
                ),
            ),
        )
    }
}
```

## Usage

### Premium status

```kotlin
val isPremium by EasyBilling.isPremium.collectAsStateWithLifecycle()   // Compose
EasyBilling.isPremium.collect { isPremium -> /* ... */ }               // any coroutine
```

### Paywall and purchase

Prices, periods and trial length come from Google Play. Do not hardcode them.

```kotlin
val state by EasyBilling.products.collectAsStateWithLifecycle()

(state as? ProductsState.Ready)?.products?.forEach { product ->
    val offer = product.preferredOffer() ?: return@forEach   // free trial first, then base plan
    Button(onClick = { scope.launch { handle(EasyBilling.purchase(offer.toRequest())) } }) {
        Text(offer.recurringPhase.priceFormatted)            // offer.hasFreeTrial, offer.freeTrialDays
    }
}
```

`products` is `Loading`, `Ready` or `Error`. For `Error`, offer a retry with `EasyBilling.refreshProducts()`.

### XML (Fragment or Activity)

```kotlin
viewLifecycleOwner.lifecycleScope.launch {
    viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch {
            EasyBilling.isPremium.collect { isPremium -> binding.adsContainer.isVisible = !isPremium }
        }
        launch {
            EasyBilling.products.collect { state ->
                val offer = (state as? ProductsState.Ready)?.products?.firstOrNull()?.preferredOffer() ?: return@collect
                binding.buyButton.text = offer.recurringPhase.priceFormatted
                binding.buyButton.setOnClickListener {
                    viewLifecycleOwner.lifecycleScope.launch { handle(EasyBilling.purchase(offer.toRequest())) }
                }
            }
        }
    }
}
```

### Purchase result

```kotlin
fun handle(result: PurchaseResult) = when {
    EasyBilling.isSilent(result) -> Unit                       // user cancelled
    result is PurchaseResult.Pending -> { /* payment not finished yet */ }
    result.unlocksPremium -> { /* success: close the paywall */ }
    else -> { /* show your own error */ }
}
```

| Result | Meaning |
|---|---|
| `Success` | Paid. `isPremium` is already `true`. |
| `AlreadyOwned` | The user already owns it. Premium is restored. |
| `Pending` | Payment is not complete. Nothing unlocks until it is paid. |
| `UserCancelled` | The user closed the Play sheet. |
| `Failed(error)` | `error` explains why. |

After a purchase, update the UI from `isPremium`, not only from the result: the screen may be gone when the payment completes.

### Subscription state

```kotlin
EasyBilling.entitlement.value.subscriptions.forEach { sub ->
    sub.productId
    sub.isAutoRenewing      // false = cancelled, still active until it expires
    sub.purchaseTimeMillis
}
```

The list is filled from Google Play's last answer. Purchase tokens and order IDs are not exposed.

### Restore and manage

```kotlin
EasyBilling.restore()                                    // "Restore purchases" button
startActivity(EasyBilling.manageSubscriptionIntent())   // Google Play subscription settings
```

## Advanced

```kotlin
// A specific offer. planId is only needed when a product has several base plans.
PurchaseRequest.Subscription("premium_weekly", planId = "weekly-plan", offerId = "intro")

// One-time product
PurchaseRequest.OneTime("premium_lifetime")

// Upgrade or downgrade
PurchaseRequest.Subscription("premium_yearly", replace = ReplaceSubscription("premium_weekly"))

// Consumables: called once per purchase; return true after saving
BillingConfig(
    products = listOf(BillingProduct("coins_100", ProductKind.CONSUMABLE)),
    consumableHandler = { grant -> saveCoins(grant.quantity); true },
)

// Server verification: return Unavailable if your server cannot be reached
BillingConfig(
    products = ...,
    verifier = { p -> if (api.isValid(p)) VerifyResult.Valid else VerifyResult.Invalid },
)
```

## Configuration

`BillingConfig(products, ...)`

| Option | Default | Description |
|---|---|---|
| `verifier` | none | Check a purchase on your server before granting it |
| `consumableHandler` | none | Required for `CONSUMABLE` products |
| `retry` | 1 s, 2 s, 4 s | Delays between retries after a temporary error |
| `callbackTimeoutMillis` | 30 000 | Longest wait for `verifier` and `consumableHandler` |
| `maxCacheAgeMillis` | none | Remove cached premium if the last sync is older than this |
| `refreshOnForeground` | `true` | Re-check purchases when the app returns to the foreground |
| `onBeforePurchaseSheet` | none | Runs before the Play sheet opens, for example to skip an App Open ad |
| `logToLogcat` | `true` | Logs with tag `TAG_BILLING`. Tokens, order IDs and account IDs are never logged |
| `logger` | none | Custom log sink |

EU: set `isOfferPersonalized = true` on a purchase request when the price shown was personalized by automated decision-making.

## Sample and tests

```
./gradlew :app:assembleDebug            # sample paywall: replace the product IDs in DemoApp.kt
./gradlew :billing:testDebugUnitTest    # unit tests
```

## License

Apache License 2.0. See [LICENSE](LICENSE).
