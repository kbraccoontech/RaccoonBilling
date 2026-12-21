package io.github.kbraccoontech.raccoonbilling.core

import android.app.Activity
import io.github.kbraccoontech.raccoonbilling.gateway.ActivitySource
import io.github.kbraccoontech.raccoonbilling.gateway.BillingGateway
import io.github.kbraccoontech.raccoonbilling.gateway.Code
import io.github.kbraccoontech.raccoonbilling.gateway.GatewayResult
import io.github.kbraccoontech.raccoonbilling.gateway.LaunchPlan
import io.github.kbraccoontech.raccoonbilling.gateway.ProductQuery
import io.github.kbraccoontech.raccoonbilling.gateway.PurchaseUpdate
import io.github.kbraccoontech.raccoonbilling.gateway.RawOneTimeOffer
import io.github.kbraccoontech.raccoonbilling.gateway.RawProduct
import io.github.kbraccoontech.raccoonbilling.gateway.RawPurchase
import io.github.kbraccoontech.raccoonbilling.gateway.RawPurchaseState
import io.github.kbraccoontech.raccoonbilling.gateway.RawSubOffer
import io.github.kbraccoontech.raccoonbilling.model.BillingPeriod
import io.github.kbraccoontech.raccoonbilling.model.ConnectionState
import io.github.kbraccoontech.raccoonbilling.model.OneTimeOffer
import io.github.kbraccoontech.raccoonbilling.model.OneTimeOfferKind
import io.github.kbraccoontech.raccoonbilling.model.PricingPhase
import io.github.kbraccoontech.raccoonbilling.model.RecurrenceMode
import io.github.kbraccoontech.raccoonbilling.spi.EntitlementStore
import io.github.kbraccoontech.raccoonbilling.spi.StoredEntitlement
import kotlinx.coroutines.flow.MutableStateFlow

/** A scripted Google Play: queues of answers, plus a record of every call. */
internal class FakeGateway : BillingGateway {
    override val connection = MutableStateFlow(ConnectionState.DISCONNECTED)
    override var updateListener: ((PurchaseUpdate) -> Unit)? = null

    val connectResults = ArrayDeque<Code>()
    val productResults = ArrayDeque<GatewayResult<ProductQuery>>()
    val purchaseResults = ArrayDeque<GatewayResult<List<RawPurchase>>>()
    val ackResults = ArrayDeque<Code>()
    val consumeResults = ArrayDeque<Code>()

    var defaultProducts: GatewayResult<ProductQuery> = GatewayResult(Code.OK, ProductQuery(emptyList()))
    var defaultPurchases: GatewayResult<List<RawPurchase>> = GatewayResult(Code.OK, emptyList())
    var launchResult = Code.OK
    var onLaunch: ((LaunchPlan) -> Unit)? = null

    var connectCalls = 0
    var productQueries = 0
    var purchaseQueries = 0
    val acks = mutableListOf<String>()
    val consumes = mutableListOf<String>()
    val launches = mutableListOf<LaunchPlan>()

    override suspend fun connect(): Code {
        connectCalls++
        val code = connectResults.removeFirstOrNull() ?: Code.OK
        connection.value = if (code.isOk) ConnectionState.CONNECTED else ConnectionState.DISCONNECTED
        return code
    }

    override suspend fun queryProducts(subscriptionIds: List<String>, inAppIds: List<String>): GatewayResult<ProductQuery> {
        productQueries++
        if (connection.value != ConnectionState.CONNECTED) return GatewayResult(Code.NOT_READY)
        return productResults.removeFirstOrNull() ?: defaultProducts
    }

    override suspend fun queryPurchases(): GatewayResult<List<RawPurchase>> {
        purchaseQueries++
        if (connection.value != ConnectionState.CONNECTED) return GatewayResult(Code.NOT_READY)
        return purchaseResults.removeFirstOrNull() ?: defaultPurchases
    }

    override suspend fun launch(activity: Activity, plan: LaunchPlan): Code {
        launches += plan
        onLaunch?.invoke(plan)
        return launchResult
    }

    override suspend fun acknowledge(token: String): Code {
        acks += token
        return ackResults.removeFirstOrNull() ?: Code.OK
    }

    override suspend fun consume(token: String): Code {
        consumes += token
        return consumeResults.removeFirstOrNull() ?: Code.OK
    }

    override suspend fun showInAppMessages(activity: Activity) = Code.OK
    override fun release() = Unit

    fun emit(update: PurchaseUpdate) = updateListener?.invoke(update)
}

internal class FakeStore(var stored: StoredEntitlement = StoredEntitlement.EMPTY) : EntitlementStore {
    val granted = mutableSetOf<String>()
    var saves = 0
    var failLoad = false

    override suspend fun load(): StoredEntitlement {
        if (failLoad) error("disk")
        return stored
    }

    override suspend fun save(entitlement: StoredEntitlement) {
        saves++
        stored = entitlement
    }

    override suspend fun isConsumableGranted(grantId: String) = grantId in granted
    override suspend fun markConsumableGranted(grantId: String) { granted += grantId }
    override suspend fun clearConsumableGranted(grantId: String) { granted -= grantId }
}

internal class FakeActivities(var activity: Activity? = Activity()) : ActivitySource {
    override fun resumed() = activity
}

// ───────── builders ─────────

internal fun phase(micros: Long, period: String, recurrence: RecurrenceMode = RecurrenceMode.INFINITE_RECURRING, count: Int = 0) =
    PricingPhase("$micros", micros, "USD", BillingPeriod.parse(period), count, recurrence)

internal fun subOffer(plan: String, offerId: String? = null, token: String = "tok-$plan-$offerId", phases: List<PricingPhase>) =
    RawSubOffer(plan, offerId, token, phases, emptyList())

internal fun subProduct(id: String, vararg offers: RawSubOffer) =
    RawProduct(id, true, id, id, offers.toList(), emptyList())

internal fun weekly(id: String = "sub_weekly", plan: String = "plan-weekly") =
    subProduct(id, subOffer(plan, null, phases = listOf(phase(1_990_000, "P1W"))))

internal fun inAppProduct(id: String, kind: OneTimeOfferKind = OneTimeOfferKind.BUY, offerId: String? = null) = RawProduct(
    id, false, id, id, emptyList(),
    listOf(
        RawOneTimeOffer(
            "tok-$id-$offerId",
            OneTimeOffer(id, offerId, "opt", kind, "$1", 1_000_000, "USD", null, null, null, null, null, null, null, emptyList()),
        ),
    ),
)

internal fun query(vararg products: RawProduct) = GatewayResult(Code.OK, ProductQuery(products.toList()))

internal fun purchase(
    vararg ids: String,
    token: String = "token-${ids.joinToString("-")}",
    state: RawPurchaseState = RawPurchaseState.PURCHASED,
    acknowledged: Boolean = false,
    suspended: Boolean = false,
    quantity: Int = 1,
    autoRenewing: Boolean = true,
    time: Long = 1L,
) = RawPurchase(ids.toList(), token, "order-$token", state, acknowledged, suspended, quantity, autoRenewing, time)

internal fun owned(vararg p: RawPurchase) = GatewayResult(Code.OK, p.toList())
