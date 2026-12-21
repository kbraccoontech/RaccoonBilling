package io.github.kbraccoontech.raccoonbilling

import io.github.kbraccoontech.raccoonbilling.spi.BillingLogger
import io.github.kbraccoontech.raccoonbilling.spi.ConsumableHandler
import io.github.kbraccoontech.raccoonbilling.spi.EntitlementStore
import io.github.kbraccoontech.raccoonbilling.spi.PurchaseVerifier

enum class ProductKind {
    /** Subscription: premium while active. */
    SUBSCRIPTION,

    /** One-time, non-consumable (lifetime unlock): acknowledged, premium for good. */
    ONE_TIME,

    /** One-time, consumable (credits): granted through [ConsumableHandler], then consumed. */
    CONSUMABLE,
}

/** One product of the app. [grantsPremium]: does owning it turn premium (ads off) on? Consumables never do. */
data class BillingProduct(
    val id: String,
    val kind: ProductKind,
    val grantsPremium: Boolean = kind != ProductKind.CONSUMABLE,
) {
    init {
        require(ProductIdRules.isValidProductId(id)) { "Invalid product id '$id': ${ProductIdRules.PRODUCT_ID_HELP}" }
        require(!(kind == ProductKind.CONSUMABLE && grantsPremium)) { "Consumable '$id' cannot grant premium" }
    }
}

/** ID rules from Play Console. */
object ProductIdRules {
    const val PRODUCT_ID_HELP = "start with a lowercase letter or number, then [a-z0-9_.], at most 40 characters"
    const val PLAN_ID_HELP = "[a-z0-9._-], at most 63 characters"
    private val PRODUCT = Regex("^[a-z0-9][a-z0-9_.]{0,39}$")
    private val PLAN = Regex("^[a-z0-9._-]{1,63}$")

    fun isValidProductId(id: String) = PRODUCT.matches(id)
    fun isValidPlanId(id: String) = PLAN.matches(id)
}

/** Delays between tries for query / connect / acknowledge / consume errors that can pass. */
data class RetryPolicy(val delaysMillis: List<Long> = listOf(1_000L, 2_000L, 4_000L)) {
    companion object {
        val Default = RetryPolicy()
        val None = RetryPolicy(emptyList())
    }
}

/**
 * Everything the library needs, once.
 *
 * @property products every product the app sells. Remote Config may only pick an ID from this list.
 * @property store entitlement cache; `null` = the built-in DataStore store.
 * @property verifier optional server check before a purchase is granted.
 * @property consumableHandler required when the list has a [ProductKind.CONSUMABLE] product.
 * @property maxCacheAgeMillis `null` (default) = a cached premium stays until Play answers.
 *   Set a value to drop premium when the last full sync is older than that (stricter, but offline users lose it).
 * @property callbackTimeoutMillis how long the library waits for [verifier] / [consumableHandler]. After that the
 *   call counts as "not answered" (retried at the next refresh) so a hung server never freezes billing.
 *   Never call `RaccoonBilling` from inside those two callbacks (they run while billing holds its internal lock).
 * @property logToLogcat Logcat output for tracing, tag `TAG_BILLING`. On by default; logs never contain purchase tokens,
 *   order IDs or account IDs (only product IDs, result codes and states). Set `false` to silence it.
 * @property onBeforePurchaseSheet runs right before the Play sheet opens: call
 *   `AppOpenAds.suppressNext()` here so returning from the sheet shows no App Open ad.
 */
class BillingConfig(
    val products: List<BillingProduct>,
    val store: EntitlementStore? = null,
    val verifier: PurchaseVerifier? = null,
    val consumableHandler: ConsumableHandler? = null,
    val retry: RetryPolicy = RetryPolicy.Default,
    val maxCacheAgeMillis: Long? = null,
    val refreshOnForeground: Boolean = true,
    val onBeforePurchaseSheet: (() -> Unit)? = null,
    val logger: BillingLogger? = null,
    val logToLogcat: Boolean = true,
    val callbackTimeoutMillis: Long = DEFAULT_CALLBACK_TIMEOUT_MILLIS,
) {
    init {
        require(products.isNotEmpty()) { "BillingConfig.products is empty" }
        val dup = products.groupBy { it.id }.filterValues { it.size > 1 }.keys
        require(dup.isEmpty()) { "Duplicate product ids: $dup" }
        require(products.none { it.kind == ProductKind.CONSUMABLE } || consumableHandler != null) {
            "A CONSUMABLE product needs BillingConfig.consumableHandler"
        }
        require(maxCacheAgeMillis == null || maxCacheAgeMillis > 0) { "maxCacheAgeMillis must be > 0" }
        require(callbackTimeoutMillis > 0) { "callbackTimeoutMillis must be > 0" }
    }

    companion object {
        /** Safety limit for YOUR code (verifier, consumable handler): a call that hangs must not freeze billing. */
        const val DEFAULT_CALLBACK_TIMEOUT_MILLIS = 30_000L
    }
}
