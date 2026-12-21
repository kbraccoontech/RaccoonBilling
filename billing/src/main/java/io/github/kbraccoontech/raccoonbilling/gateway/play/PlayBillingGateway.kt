package io.github.kbraccoontech.raccoonbilling.gateway.play

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.InAppMessageParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import io.github.kbraccoontech.raccoonbilling.gateway.BillingGateway
import io.github.kbraccoontech.raccoonbilling.gateway.Code
import io.github.kbraccoontech.raccoonbilling.gateway.GatewayResult
import io.github.kbraccoontech.raccoonbilling.gateway.LaunchPlan
import io.github.kbraccoontech.raccoonbilling.gateway.ProductQuery
import io.github.kbraccoontech.raccoonbilling.gateway.PurchaseUpdate
import io.github.kbraccoontech.raccoonbilling.gateway.RawPurchase
import io.github.kbraccoontech.raccoonbilling.model.ConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * The one and only `BillingClient` of the process. Built once, with the application context, with
 * pending purchases + auto reconnection. Never throws for a Play error: every call answers with a [Code].
 */
internal class PlayBillingGateway(context: Context) : BillingGateway {

    private val _connection = MutableStateFlow(ConnectionState.DISCONNECTED)
    override val connection: StateFlow<ConnectionState> = _connection

    @Volatile override var updateListener: ((PurchaseUpdate) -> Unit)? = null

    /** ProductDetails the Play sheet needs back at purchase time (Play wants the same object it returned). */
    @Volatile private var details: Map<String, ProductDetails> = emptyMap()

    private val client: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener(PurchasesUpdatedListener { result, purchases ->
            updateListener?.invoke(
                PurchaseUpdate(
                    code = Code.fromRaw(result.responseCode),
                    purchases = purchases.orEmpty().map(PlayMapper::purchase),
                    debugMessage = result.debugMessage,
                ),
            )
        })
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().enablePrepaidPlans().build())
        .enableAutoServiceReconnection()
        .build()

    override suspend fun connect(): Code {
        if (client.isReady) {
            _connection.value = ConnectionState.CONNECTED
            return Code.OK
        }
        _connection.value = ConnectionState.CONNECTING
        val code = suspendCancellableCoroutine<Code> { cont ->
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    val c = Code.fromRaw(result.responseCode)
                    _connection.value = if (c.isOk) ConnectionState.CONNECTED else ConnectionState.DISCONNECTED
                    if (cont.isActive) cont.resume(c)
                }

                override fun onBillingServiceDisconnected() {
                    // Auto reconnection brings it back on the next call: no startConnection loop here.
                    _connection.value = ConnectionState.DISCONNECTED
                    if (cont.isActive) cont.resume(Code.SERVICE_DISCONNECTED)
                }
            })
        }
        return code
    }

    override suspend fun queryProducts(subscriptionIds: List<String>, inAppIds: List<String>): GatewayResult<ProductQuery> =
        guarded {
            val found = mutableListOf<ProductDetails>()
            for ((type, ids) in listOf(BillingClient.ProductType.SUBS to subscriptionIds, BillingClient.ProductType.INAPP to inAppIds)) {
                if (ids.isEmpty()) continue
                val params = QueryProductDetailsParams.newBuilder()
                    .setProductList(ids.map { QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(type).build() })
                    .build()
                val r = client.queryProductDetails(params)
                val code = Code.fromRaw(r.billingResult.responseCode)
                if (!code.isOk) return@guarded GatewayResult(code, null, r.billingResult.debugMessage)
                found += r.productDetailsList.orEmpty()
            }
            details = found.associateBy { it.productId }
            GatewayResult(Code.OK, ProductQuery(found.map(PlayMapper::product)))
        }

    override suspend fun queryPurchases(): GatewayResult<List<RawPurchase>> = guarded {
        val all = mutableListOf<RawPurchase>()
        for (type in listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP)) {
            val r = client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(type).build())
            val code = Code.fromRaw(r.billingResult.responseCode)
            // One failed query fails the whole answer: a half list would wrongly revoke the other type.
            if (!code.isOk) return@guarded GatewayResult(code, null, r.billingResult.debugMessage)
            all += r.purchasesList.map(PlayMapper::purchase)
        }
        GatewayResult(Code.OK, all)
    }

    override suspend fun launch(activity: Activity, plan: LaunchPlan): Code {
        val product = details[plan.productId] ?: return Code.ITEM_UNAVAILABLE
        if (!client.isReady) return Code.NOT_READY
        // The builders throw IllegalArgumentException for an empty token / bad params: an answer, never a crash.
        val params = try {
            buildFlowParams(product, plan)
        } catch (e: IllegalArgumentException) {
            return Code.DEVELOPER_ERROR
        }
        // launchBillingFlow must run on the main thread; any failure inside Play becomes ERROR.
        return try {
            withContext(Dispatchers.Main) { Code.fromRaw(client.launchBillingFlow(activity, params).responseCode) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Code.ERROR
        }
    }

    private fun buildFlowParams(product: ProductDetails, plan: LaunchPlan): BillingFlowParams {
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(product)
            .setOfferToken(plan.offerToken)
            .build()
        val builder = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(productParams))
        plan.obfuscatedAccountId?.let(builder::setObfuscatedAccountId)
        if (plan.isOfferPersonalized) builder.setIsOfferPersonalized(true)
        if (plan.oldPurchaseToken != null && plan.replacementMode != null) {
            builder.setSubscriptionUpdateParams(
                BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                    .setOldPurchaseToken(plan.oldPurchaseToken)
                    .setSubscriptionReplacementMode(PlayMapper.replacementMode(plan.replacementMode))
                    .build(),
            )
        }
        return builder.build()
    }

    override suspend fun acknowledge(token: String): Code = guardedCode {
        Code.fromRaw(client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()).responseCode)
    }

    override suspend fun consume(token: String): Code = guardedCode {
        Code.fromRaw(client.consumePurchase(ConsumeParams.newBuilder().setPurchaseToken(token).build()).billingResult.responseCode)
    }

    override suspend fun showInAppMessages(activity: Activity): Code {
        if (!client.isReady) return Code.NOT_READY
        val params = InAppMessageParams.newBuilder()
            .addInAppMessageCategoryToShow(InAppMessageParams.InAppMessageCategoryId.TRANSACTIONAL)
            .build()
        return try {
            withContext(Dispatchers.Main) {
                Code.fromRaw(client.showInAppMessages(activity, params) { /* Play shows its own UI; nothing to do. */ }.responseCode)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Code.ERROR
        }
    }

    override fun release() {
        runCatching { client.endConnection() }
        _connection.value = ConnectionState.DISCONNECTED
    }

    /** Not ready is an answer, not a crash. A Play call that throws becomes ERROR (retryable). */
    private suspend fun <T> guarded(block: suspend () -> GatewayResult<T>): GatewayResult<T> {
        if (!client.isReady) return GatewayResult(Code.NOT_READY)
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GatewayResult(Code.ERROR, null, e.javaClass.simpleName)
        }
    }

    private suspend fun guardedCode(block: suspend () -> Code): Code {
        if (!client.isReady) return Code.NOT_READY
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Code.ERROR
        }
    }
}
