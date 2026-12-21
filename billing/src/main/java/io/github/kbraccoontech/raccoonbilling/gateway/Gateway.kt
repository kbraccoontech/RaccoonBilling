package io.github.kbraccoontech.raccoonbilling.gateway

import android.app.Activity
import io.github.kbraccoontech.raccoonbilling.model.ConnectionState
import io.github.kbraccoontech.raccoonbilling.model.OneTimeOffer
import io.github.kbraccoontech.raccoonbilling.model.PricingPhase
import io.github.kbraccoontech.raccoonbilling.model.ReplacementMode
import kotlinx.coroutines.flow.StateFlow

/** Play response codes the engine cares about, as plain values (no Play Billing types outside gateway.play). */
internal enum class Code(val raw: Int) {
    OK(0), USER_CANCELED(1), SERVICE_UNAVAILABLE(2), BILLING_UNAVAILABLE(3), ITEM_UNAVAILABLE(4),
    DEVELOPER_ERROR(5), ERROR(6), ITEM_ALREADY_OWNED(7), ITEM_NOT_OWNED(8), NETWORK_ERROR(12),
    SERVICE_DISCONNECTED(-1), SERVICE_TIMEOUT(-3), FEATURE_NOT_SUPPORTED(-2),

    /** The client is not connected (set by the gateway, not by Play). */
    NOT_READY(-100),

    /** Any code this library does not know. */
    UNKNOWN(-101);

    val isOk get() = this == OK

    /** Passing problems: try again. BILLING_UNAVAILABLE and DEVELOPER_ERROR never loop. */
    val isRetryable get() = this == SERVICE_DISCONNECTED || this == SERVICE_UNAVAILABLE ||
        this == NETWORK_ERROR || this == ERROR || this == SERVICE_TIMEOUT || this == NOT_READY

    companion object {
        fun fromRaw(raw: Int) = entries.firstOrNull { it.raw == raw && it != NOT_READY && it != UNKNOWN } ?: UNKNOWN
    }
}

internal data class GatewayResult<out T>(val code: Code, val value: T? = null, val debugMessage: String = "") {
    val isOk get() = code.isOk
}

internal enum class RawPurchaseState { PURCHASED, PENDING, OTHER }

/** A purchase without Play types. [token] is secret: never log it, never put it in an event. */
internal data class RawPurchase(
    val productIds: List<String>,
    val token: String,
    val orderId: String?,
    val state: RawPurchaseState,
    val isAcknowledged: Boolean,
    val isSuspended: Boolean,
    val quantity: Int,
    val isAutoRenewing: Boolean,
    val purchaseTimeMillis: Long,
)

internal data class RawSubOffer(
    val planId: String,
    val offerId: String?,
    val token: String,
    val phases: List<PricingPhase>,
    val tags: List<String>,
)

internal data class RawOneTimeOffer(val token: String, val offer: OneTimeOffer)

internal data class RawProduct(
    val id: String,
    val isSubscription: Boolean,
    val title: String,
    val description: String,
    val subscriptionOffers: List<RawSubOffer>,
    val oneTimeOffers: List<RawOneTimeOffer>,
)

internal data class ProductQuery(val products: List<RawProduct>)

/** Everything the Play sheet needs, with the offer already resolved to a token. */
internal data class LaunchPlan(
    val productId: String,
    val isSubscription: Boolean,
    val offerToken: String,
    val oldPurchaseToken: String?,
    val replacementMode: ReplacementMode?,
    val obfuscatedAccountId: String?,
    val isOfferPersonalized: Boolean = false,
)

/** The `PurchasesUpdatedListener` call. */
internal data class PurchaseUpdate(val code: Code, val purchases: List<RawPurchase>, val debugMessage: String = "")

/**
 * The only door to Google Play. The engine talks to this interface; the real one lives in `gateway.play`,
 * tests use a fake. Every call is a suspend function and never throws for a Play error (the [Code] says it).
 */
internal interface BillingGateway {
    val connection: StateFlow<ConnectionState>

    /** Set once by the engine before [connect]. Called from any thread, once per Play purchase update. */
    var updateListener: ((PurchaseUpdate) -> Unit)?

    suspend fun connect(): Code
    suspend fun queryProducts(subscriptionIds: List<String>, inAppIds: List<String>): GatewayResult<ProductQuery>

    /** SUBS + INAPP together. If either query fails the whole result fails (the cache must not be overwritten). */
    suspend fun queryPurchases(): GatewayResult<List<RawPurchase>>
    suspend fun launch(activity: Activity, plan: LaunchPlan): Code
    suspend fun acknowledge(token: String): Code
    suspend fun consume(token: String): Code
    suspend fun showInAppMessages(activity: Activity): Code
    fun release()
}

/** The Activity the Play sheet opens on. */
internal fun interface ActivitySource {
    fun resumed(): Activity?
}
