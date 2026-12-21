package io.github.kbraccoontech.raccoonbilling.model

enum class ConnectionState { DISCONNECTED, CONNECTING, CONNECTED }

/** Why a billing call did not finish. Every case maps one Play response code. */
sealed interface BillingError {
    /** Play Store missing, blocked, or the account cannot buy: do not retry in a loop. */
    data object BillingUnavailable : BillingError
    /** Product not found in Play (ID mismatch, inactive, tester track): refresh the products. */
    data class ProductUnavailable(val productId: String?) : BillingError
    /** Network / service problem: the user can try again. */
    data object Network : BillingError
    /** No resumed Activity to show the Play sheet on. */
    data object NoActivity : BillingError
    /** The connection to Play is not ready yet. */
    data object NotReady : BillingError
    /** The server verifier refused the purchase (nothing is granted). */
    data object VerificationFailed : BillingError

    /**
     * The user paid, but the purchase could not be confirmed right now (verifier server unreachable, or your
     * consumable handler refused). Nothing is lost: it is retried automatically at the next refresh.
     */
    data object NotConfirmedYet : BillingError

    /** A purchase sheet is already open: ignore (a double tap). */
    data object Busy : BillingError
    /** A code or setup bug (bad ID, unsupported feature): log it, do not retry. */
    data class Developer(val message: String) : BillingError
    data class Unknown(val code: Int) : BillingError
}

sealed interface PurchaseRequest {
    /** Used to link the purchase to a user for fraud checks. Never a raw e-mail / phone: Play wants it obfuscated. */
    val obfuscatedAccountId: String?

    /**
     * `true` only when the price shown was personalized with automated decision-making (EU consumer law
     * requires Play to show a disclosure). Default `false`: set it only if your app really personalizes prices.
     */
    val isOfferPersonalized: Boolean

    /**
     * Only [productId] is needed: when the product has ONE base plan (Option 1 IDs) the plan is
     * found from Play, so marketers never have to send plan IDs. A product with several plans needs [planId]
     * (see [ProductInfo.planIds]); guessing would charge the wrong price.
     * [planId] + [offerId] pick the exact offer the paywall showed. [offerId] `null` = the plain base plan. Easiest: `offer.toRequest()`.
     * [replace] set = change from another subscription of the user (upgrade / downgrade).
     */
    data class Subscription(
        val productId: String,
        val planId: String? = null,
        val offerId: String? = null,
        val replace: ReplaceSubscription? = null,
        override val obfuscatedAccountId: String? = null,
        override val isOfferPersonalized: Boolean = false,
    ) : PurchaseRequest

    /** [offerId] / [purchaseOptionId] pick one option of a one-time product (rent, pre-order, discount ...). */
    data class OneTime(
        val productId: String,
        val offerId: String? = null,
        val purchaseOptionId: String? = null,
        override val obfuscatedAccountId: String? = null,
        override val isOfferPersonalized: Boolean = false,
    ) : PurchaseRequest
}

/** Which subscription is replaced and how the price is settled. */
data class ReplaceSubscription(
    val oldProductId: String,
    val mode: ReplacementMode = ReplacementMode.WITH_TIME_PRORATION,
)

/** Mirrors Play's `SubscriptionUpdateParams.ReplacementMode`. Pick per product; Play explains each in its docs. */
enum class ReplacementMode { WITH_TIME_PRORATION, CHARGE_PRORATED_PRICE, WITHOUT_PRORATION, CHARGE_FULL_PRICE, DEFERRED }

sealed interface PurchaseResult {
    /** Paid and verified; the entitlement is already written. */
    data class Success(val productIds: List<String>) : PurchaseResult

    /** Cash / local payment not finished: NO entitlement. A later update or refresh grants it. */
    data class Pending(val productIds: List<String>) : PurchaseResult

    /** The user already owns it: a restore ran, the entitlement comes from it. */
    data object AlreadyOwned : PurchaseResult

    /** Silent: grant nothing, show no error. */
    data object UserCancelled : PurchaseResult
    data class Failed(val error: BillingError) : PurchaseResult

    /** Only [Success] and [AlreadyOwned] move the user past the paywall. */
    val unlocksPremium: Boolean get() = this is Success || this is AlreadyOwned
}

sealed interface RestoreResult {
    data class Restored(val entitlement: Entitlement) : RestoreResult

    /** Play did not answer OK: the cached entitlement is kept untouched. */
    data class Failed(val error: BillingError) : RestoreResult
}

/**
 * What the user owns. [isLoaded] `false` = the offline cache is not read yet (a few milliseconds after start):
 * do not show a paywall while it is `false`.
 */
/** One active subscription. No purchase token or order id is exposed. */
data class ActiveSubscription(
    val productId: String,
    /** `false` = the user cancelled: it stays active until it expires, then ends. */
    val isAutoRenewing: Boolean,
    /** When the purchase was made (epoch millis). */
    val purchaseTimeMillis: Long,
)

data class Entitlement(
    val isLoaded: Boolean,
    val isPremium: Boolean,
    /** Premium products that are active. */
    val activeProductIds: Set<String>,
    /** Last time Play answered a full purchase query, or `null` if never (fresh install, offline). */
    val lastSyncedAtMillis: Long?,
    /**
     * Active subscriptions with their renewal state, filled from Play's last answer (empty until the first sync after
     * a cold start). Use it to tell a cancelled-but-still-active subscription from a renewing one.
     */
    val subscriptions: List<ActiveSubscription> = emptyList(),
) {
    companion object {
        val Loading = Entitlement(isLoaded = false, isPremium = false, activeProductIds = emptySet(), lastSyncedAtMillis = null)
    }
}

/** Things that happen without the app asking, plus analytics-friendly milestones. Never carries a token / order id. */
sealed interface BillingEvent {
    data class PurchaseStarted(val productId: String) : BillingEvent
    data class PurchaseFinished(val result: PurchaseResult) : BillingEvent

    /** A purchase that completed outside a paywall (pending payment finished, promo code, Play Store). */
    data class PurchaseArrived(val result: PurchaseResult) : BillingEvent
    data class EntitlementChanged(val entitlement: Entitlement) : BillingEvent
    data class AcknowledgeFailed(val productIds: List<String>) : BillingEvent
    data class ConsumeFailed(val productIds: List<String>) : BillingEvent
    data class VerificationRejected(val productIds: List<String>) : BillingEvent

    /** The server could not be reached: nothing granted, retried at the next refresh. */
    data class VerificationUnavailable(val productIds: List<String>) : BillingEvent
}
