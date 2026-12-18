# Easy Play Billing

[![JitPack](https://jitpack.io/v/kbraccoontech/easy-play-billing.svg)](https://jitpack.io/#kbraccoontech/easy-play-billing)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)

Add Google Play subscriptions and in-app purchases to your Android app in a few lines of Kotlin.

- You only give it your **product IDs**. Plans, offers, prices and free trials are read from Google Play for you.
- You never touch the Play Billing library. There is nothing to connect, acknowledge or retry by hand.
- Premium status is one `StateFlow<Boolean>` you can observe anywhere.

> **Pre-release (0.1.0).** Tested with JVM tests against a fake Google Play. Before you ship, test a real purchase, free trial, cancel, restore and refund with your own Play Console products.

---

## 1. Install

`settings.gradle.kts`

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

`app/build.gradle.kts`

```kotlin
dependencies {
    implementation("com.github.kbraccoontech:easy-play-billing:v0.1.0")
}
```

Requires min SDK 24 and compile SDK 35 or higher.

## 2. Start it once

Put your product IDs from Play Console in your `Application` class. That is all the setup.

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

Remember to register `MyApp` as `android:name` in your `AndroidManifest.xml`.

## 3. Check if the user is premium

```kotlin
// Compose
val isPremium by EasyBilling.isPremium.collectAsStateWithLifecycle()

// Fragment or Activity
lifecycleScope.launch {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        EasyBilling.isPremium.collect { isPremium -> /* hide ads, unlock features */ }
    }
}
```

It works offline too: the last known value is loaded at start-up.

## 4. Show the paywall and buy

A complete Compose screen. Every price, period and trial length comes from Google Play, so nothing is hardcoded.

```kotlin
@Composable
fun PaywallScreen() {
    val scope = rememberCoroutineScope()
    val products by EasyBilling.products.collectAsStateWithLifecycle()

    when (val state = products) {
        ProductsState.Loading -> CircularProgressIndicator()

        is ProductsState.Error ->
            Button(onClick = { scope.launch { EasyBilling.refreshProducts() } }) { Text("Try again") }

        is ProductsState.Ready -> state.products.forEach { product ->
            val offer = product.preferredOffer() ?: return@forEach   // picks the free trial first, then the base plan
            val price = offer.recurringPhase

            Button(onClick = {
                scope.launch {
                    val result = EasyBilling.purchase(offer.toRequest())
                    // see "What purchase() returns" below
                }
            }) {
                Text(
                    if (offer.hasFreeTrial) "Start ${offer.freeTrialDays}-day free trial, then ${price.priceFormatted}"
                    else "Subscribe for ${price.priceFormatted}",
                )
            }
        }
    }

    TextButton(onClick = { scope.launch { EasyBilling.restore() } }) { Text("Restore purchases") }
}
```

For a one-time product use `product.oneTimeOffers.first().priceFormatted` for the price and `EasyBilling.purchase(PurchaseRequest.OneTime(product.productId))` to buy it.

After a purchase finishes, `isPremium` becomes `true` by itself. Update your screen from `isPremium` and not only from the result of `purchase`, because the screen may be gone when the payment completes.

## 5. Let users manage their subscription

```kotlin
startActivity(EasyBilling.manageSubscriptionIntent())
```

---

## What `purchase()` returns

```kotlin
val result = EasyBilling.purchase(offer.toRequest())

when {
    EasyBilling.isSilent(result) -> Unit                    // user cancelled: show nothing
    result is PurchaseResult.Pending -> { /* ask the user to finish the payment */ }
    result.unlocksPremium -> { /* success: close the paywall */ }
    else -> { /* show your own error message */ }
}
```

| Result | Meaning |
|---|---|
| `Success` | Paid. `isPremium` is already `true`. |
| `AlreadyOwned` | The user already owns it. Premium is restored. |
| `Pending` | Payment is not finished yet (for example cash). Nothing is unlocked until it is paid. |
| `UserCancelled` | The user closed the Play sheet. |
| `Failed(error)` | Something went wrong. `error` says what. |

## Common questions

**Do I need base plan IDs?** No. Only the product ID. If one product has several base plans, pass `planId` in `PurchaseRequest.Subscription`, otherwise you get a clear error and nothing is charged.

**Can I buy a specific offer?**
```kotlin
EasyBilling.purchase(PurchaseRequest.Subscription("premium_weekly", planId = "weekly-plan", offerId = "intro"))
```

**How do I upgrade or downgrade?**
```kotlin
EasyBilling.purchase(
    PurchaseRequest.Subscription("premium_yearly", replace = ReplaceSubscription("premium_weekly")),
)
```

**How do I sell consumables (coins, credits)?** Add a handler. It is called once per purchase, and the purchase is consumed after you return `true`.
```kotlin
BillingConfig(
    products = listOf(BillingProduct("coins_100", ProductKind.CONSUMABLE)),
    consumableHandler = { grant -> saveCoins(grant.quantity); true },
)
```

**Can I verify purchases on my server?**
```kotlin
BillingConfig(
    products = ...,
    verifier = { purchase -> if (api.isValid(purchase)) VerifyResult.Valid else VerifyResult.Invalid },
)
```
Return `VerifyResult.Unavailable` if your server cannot be reached. The purchase is retried later and existing premium is kept.

**Do I have to be on the main thread?** No. All functions are safe to call from any coroutine, and none of them throw.

## Options

`BillingConfig(products, ...)`

| Option | Default | What it does |
|---|---|---|
| `verifier` | none | Checks a purchase on your server before granting it |
| `consumableHandler` | none | Required when a product is `CONSUMABLE` |
| `retry` | 1 s, 2 s, 4 s | Delays between retries after a temporary error |
| `callbackTimeoutMillis` | 30 000 | Longest wait for `verifier` and `consumableHandler` |
| `maxCacheAgeMillis` | none | Remove cached premium if the last sync is older than this |
| `refreshOnForeground` | `true` | Check purchases again when the app returns to the foreground |
| `onBeforePurchaseSheet` | none | Runs just before the Play sheet opens, for example to skip an App Open ad |
| `logToLogcat` | `true` | Logs with tag `TAG_BILLING`. Purchase tokens, order IDs and account IDs are never logged |
| `logger` | none | Send logs to your own logger |

For the EU: set `isOfferPersonalized = true` on a purchase request when the price you showed was personalized by automated decision-making.

## Sample app

The `app` module is a working paywall. Replace the product IDs in `DemoApp.kt` with yours and run:

```
./gradlew :app:assembleDebug
```

## Run the tests

```
./gradlew :billing:testDebugUnitTest
```

## License

Apache License 2.0. See [LICENSE](LICENSE).
