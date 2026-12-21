package io.github.kbraccoontech.raccoonbilling.core

import android.app.Activity
import io.github.kbraccoontech.raccoonbilling.BillingConfig
import io.github.kbraccoontech.raccoonbilling.ProductIdRules
import io.github.kbraccoontech.raccoonbilling.ProductKind
import io.github.kbraccoontech.raccoonbilling.gateway.ActivitySource
import io.github.kbraccoontech.raccoonbilling.gateway.BillingGateway
import io.github.kbraccoontech.raccoonbilling.gateway.Code
import io.github.kbraccoontech.raccoonbilling.gateway.GatewayResult
import io.github.kbraccoontech.raccoonbilling.gateway.LaunchPlan
import io.github.kbraccoontech.raccoonbilling.gateway.PurchaseUpdate
import io.github.kbraccoontech.raccoonbilling.gateway.RawProduct
import io.github.kbraccoontech.raccoonbilling.gateway.RawPurchase
import io.github.kbraccoontech.raccoonbilling.gateway.RawPurchaseState
import io.github.kbraccoontech.raccoonbilling.model.ActiveSubscription
import io.github.kbraccoontech.raccoonbilling.model.BillingError
import io.github.kbraccoontech.raccoonbilling.model.BillingEvent
import io.github.kbraccoontech.raccoonbilling.model.ConnectionState
import io.github.kbraccoontech.raccoonbilling.model.Entitlement
import io.github.kbraccoontech.raccoonbilling.model.OneTimeOfferKind
import io.github.kbraccoontech.raccoonbilling.model.ProductsState
import io.github.kbraccoontech.raccoonbilling.model.PurchaseRequest
import io.github.kbraccoontech.raccoonbilling.model.PurchaseResult
import io.github.kbraccoontech.raccoonbilling.model.RestoreResult
import io.github.kbraccoontech.raccoonbilling.spi.ConsumableGrant
import io.github.kbraccoontech.raccoonbilling.spi.EntitlementStore
import io.github.kbraccoontech.raccoonbilling.spi.StoredEntitlement
import io.github.kbraccoontech.raccoonbilling.spi.VerifiablePurchase
import io.github.kbraccoontech.raccoonbilling.spi.VerifyResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import java.lang.ref.WeakReference
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * The brain: connection, products, purchase flow, entitlement. It knows nothing about Google Play types
 * (everything goes through [BillingGateway]), so every rule below is covered by JVM tests with a fake.
 *
 * Locks (never taken in the opposite order, so no deadlock):
 *  - [purchaseMutex]  one purchase sheet at a time (taken with tryLock: a double tap is [BillingError.Busy]).
 *  - [refreshMutex]   one purchase query at a time.
 *  - [ledgerMutex]    reading / changing the entitlement and deciding grants (short, no network inside
 *                     except the optional verifier and your consumable handler).
 */
internal class BillingEngine(
    private val config: BillingConfig,
    private val gateway: BillingGateway,
    private val store: EntitlementStore,
    private val activities: ActivitySource,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: BillingLog = BillingLog.Silent,
) {
    private val byId = config.products.associateBy { it.id }
    private val premiumIds = config.products.filter { it.grantsPremium }.map { it.id }.toSet()
    private val subscriptionIds = config.products.filter { it.kind == ProductKind.SUBSCRIPTION }.map { it.id }.toSet()

    private val _entitlement = MutableStateFlow(Entitlement.Loading)
    val entitlement: StateFlow<Entitlement> = _entitlement.asStateFlow()

    private val _isPremium = MutableStateFlow(false)
    val isPremium: StateFlow<Boolean> = _isPremium.asStateFlow()

    private val _products = MutableStateFlow<ProductsState>(ProductsState.Loading)
    val products: StateFlow<ProductsState> = _products.asStateFlow()

    private val _events = MutableSharedFlow<BillingEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<BillingEvent> = _events.asSharedFlow()

    val connection: StateFlow<ConnectionState> get() = gateway.connection

    @Volatile private var catalog: Map<String, RawProduct> = emptyMap()

    private val purchaseMutex = Mutex()
    private val refreshMutex = Mutex()
    private val ledgerMutex = Mutex()
    private val connectMutex = Mutex()
    private val productsMutex = Mutex()

    /** Tokens with an acknowledge / consume already running: one job per purchase. */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val pending = AtomicReference<PendingPurchase?>(null)

    /** Grant ids consumed a moment ago: a refresh that listed the purchase just before the consume finished must not grant again. */
    private val recentlyConsumed = LinkedHashSet<String>()
    private val recentlyConsumedLock = Any()

    private class PendingPurchase(val productId: String, val result: CompletableDeferred<PurchaseResult>)

    /**
     * Every background job goes through here: an exception is logged, never thrown into the app (an uncaught
     * exception in a coroutine would crash the process). Cancellation passes through untouched.
     */
    private fun launchSafe(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.e("BillingEngine: background job: Failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** `runCatching` that lets cancellation through (a swallowed cancellation leaves a job running after its scope died). */
    private suspend inline fun <T> attempt(block: () -> T): Result<T> =
        try { Result.success(block()) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }

    private fun markConsumed(grantId: String) = synchronized(recentlyConsumedLock) {
        recentlyConsumed.add(grantId)
        if (recentlyConsumed.size > MAX_RECENT) recentlyConsumed.remove(recentlyConsumed.first())
    }

    private fun wasConsumed(grantId: String) = synchronized(recentlyConsumedLock) { grantId in recentlyConsumed }

    // ───────────────────────────── start ─────────────────────────────

    fun start() {
        gateway.updateListener = { update -> launchSafe { onPurchaseUpdate(update) } }
        launchSafe { loadCache() }
        launchSafe {
            if (ensureConnected().isOk) {
                // Prices (paywall) and ownership (ads / premium) do not depend on each other: ask Play for both at once.
                coroutineScope {
                    launch { refreshProducts() }
                    launch { refreshPurchases() }
                }
            } else {
                setProductsError(Code.NOT_READY)
            }
        }
    }

    /** The cached entitlement, so premium is known before (and without) any answer from Play. */
    private suspend fun loadCache() {
        val stored = attempt { store.load() }.onFailure { log.e("BillingEngine: loadCache: Failed: ${it.javaClass.simpleName}") }
            .getOrDefault(StoredEntitlement.EMPTY)
        ledgerMutex.withLock {
            if (_entitlement.value.isLoaded) return // a sync already answered: it is newer than the disk
            val maxAge = config.maxCacheAgeMillis
            val synced = stored.lastSyncedAtMillis
            val stale = maxAge != null && stored.isPremium && (synced == null || clock() - synced > maxAge)
            val active = if (stale) emptySet() else stored.activeProductIds.filter { it in premiumIds }.toSet()
            val premium = stored.isPremium && !stale && active.isNotEmpty()
            setEntitlement(Entitlement(isLoaded = true, isPremium = premium, activeProductIds = active, lastSyncedAtMillis = synced))
            log.d("BillingEngine: loadCache: Success: isPremium=$premium stale=$stale")
        }
    }

    // ───────────────────────────── connection + retry ─────────────────────────────

    private suspend fun ensureConnected(): Code {
        if (gateway.connection.value == ConnectionState.CONNECTED) return Code.OK
        return connectMutex.withLock {
            if (gateway.connection.value == ConnectionState.CONNECTED) return@withLock Code.OK
            retryingCode { gateway.connect() }
        }
    }

    private suspend fun <T> retrying(call: suspend () -> GatewayResult<T>): GatewayResult<T> {
        var result = call()
        var attempt = 0
        while (!result.isOk && result.code.isRetryable && attempt < config.retry.delaysMillis.size) {
            log.d("BillingEngine: retrying: Waiting: code=${result.code} attempt=${attempt + 1}")
            delay(config.retry.delaysMillis[attempt++])
            result = call()
        }
        return result
    }

    private suspend fun retryingCode(call: suspend () -> Code): Code = retrying { GatewayResult<Unit>(call()) }.code

    // ───────────────────────────── products ─────────────────────────────

    suspend fun refreshProducts(): ProductsState = productsMutex.withLock {
        if (_products.value !is ProductsState.Ready) _products.value = ProductsState.Loading
        val subs = config.products.filter { it.kind == ProductKind.SUBSCRIPTION }.map { it.id }
        val inApp = config.products.filter { it.kind != ProductKind.SUBSCRIPTION }.map { it.id }
        val result = retrying {
            val c = ensureConnected()
            if (!c.isOk) GatewayResult(c) else gateway.queryProducts(subs, inApp)
        }
        val query = result.value
        if (!result.isOk || query == null) {
            log.w("BillingEngine: refreshProducts: Failed: code=${result.code}")
            // A product list we already have stays usable; only an empty screen shows the error.
            if (_products.value !is ProductsState.Ready) setProductsError(result.code)
            return@withLock _products.value
        }
        catalog = query.products.associateBy { it.id }
        val ready = ProductsState.Ready(
            products = config.products.mapNotNull { p -> catalog[p.id]?.toPublic(p) },
            unavailableIds = config.products.map { it.id }.filter { it !in catalog },
        )
        if (ready.unavailableIds.isNotEmpty()) {
            log.w("BillingEngine: refreshProducts: Unavailable: ${ready.unavailableIds} (Console ID mismatch / inactive / not on a tester track)")
        }
        _products.value = ready
        log.d("BillingEngine: refreshProducts: Success: ${ready.products.size} products")
        ready
    }

    private fun setProductsError(code: Code) {
        _products.value = ProductsState.Error(code.toError())
    }

    // ───────────────────────────── refresh / restore ─────────────────────────────

    /** Restore: ask Play what the user owns and bring the entitlement in line (grant, acknowledge, revoke). */
    suspend fun refreshPurchases(): RestoreResult = refreshMutex.withLock { doRefresh() }

    /** Active subscriptions from the granted purchases of one Play answer. */
    private fun subscriptionsOf(purchases: List<RawPurchase>, outcomes: List<Outcome>): List<ActiveSubscription> =
        purchases.zip(outcomes).filter { (_, o) -> o is Outcome.Granted }.flatMap { (p, _) ->
            p.productIds.filter { it in subscriptionIds }.map { ActiveSubscription(it, p.isAutoRenewing, p.purchaseTimeMillis) }
        }

    private suspend fun doRefresh(): RestoreResult {
        val result = retrying {
            val c = ensureConnected()
            if (!c.isOk) GatewayResult(c) else gateway.queryPurchases()
        }
        val purchases = result.value
        // Play did not answer OK: keep the cached entitlement. A network error must never take premium away.
        if (!result.isOk || purchases == null) {
            log.w("BillingEngine: refreshPurchases: Failed: code=${result.code}, cache kept")
            return RestoreResult.Failed(result.code.toError())
        }
        val entitlement = ledgerMutex.withLock {
            val outcomes = purchases.map { process(it) }
            val previous = _entitlement.value.activeProductIds
            val active = linkedSetOf<String>()
            outcomes.forEach { o -> if (o is Outcome.Granted) active += o.premiumProductIds }
            // A purchase we could not verify right now neither grants nor revokes: what the cache said stays.
            outcomes.filterIsInstance<Outcome.Unverified>().forEach { o -> active += o.productIds.filter { it in previous && it in premiumIds } }
            val kept = outcomes.filterIsInstance<Outcome.Unverified>().flatMap { it.productIds }.toSet()
            val subscriptions = subscriptionsOf(purchases, outcomes) +
                _entitlement.value.subscriptions.filter { it.productId in kept }
            setEntitlement(Entitlement(true, active.isNotEmpty(), active, clock(), subscriptions.distinctBy { it.productId }))
            _entitlement.value
        }
        log.d("BillingEngine: refreshPurchases: Success: isPremium=${entitlement.isPremium}")
        return RestoreResult.Restored(entitlement)
    }

    fun onForeground() {
        if (!config.refreshOnForeground) return
        launchSafe {
            if (!refreshMutex.isLocked) refreshPurchases()
            if (_products.value !is ProductsState.Ready) refreshProducts()
        }
    }

    // ───────────────────────────── processing one purchase ─────────────────────────────

    private sealed interface Outcome {
        val productIds: List<String>

        /** Paid and confirmed. [premiumProductIds] are the ones that turn premium on. */
        data class Granted(override val productIds: List<String>, val premiumProductIds: Set<String>) : Outcome
        data class Pending(override val productIds: List<String>) : Outcome
        data class Ignored(override val productIds: List<String>) : Outcome
        data class Rejected(override val productIds: List<String>) : Outcome
        data class Unverified(override val productIds: List<String>) : Outcome
    }

    /** Must run inside [ledgerMutex]. */
    private suspend fun process(purchase: RawPurchase): Outcome {
        val ids = purchase.productIds
        val known = ids.mapNotNull { byId[it] }
        if (known.isEmpty()) {
            log.w("BillingEngine: process: Ignored: product not in BillingConfig.products: $ids")
            return Outcome.Ignored(ids)
        }
        when (purchase.state) {
            RawPurchaseState.PENDING -> {
                log.d("BillingEngine: process: Pending: $ids, no entitlement until PURCHASED")
                return Outcome.Pending(ids)
            }
            RawPurchaseState.OTHER -> return Outcome.Ignored(ids)
            RawPurchaseState.PURCHASED -> Unit
        }
        if (purchase.isSuspended) { // subscription on account hold: not entitled
            log.d("BillingEngine: process: Ignored: suspended subscription $ids")
            return Outcome.Ignored(ids)
        }
        val verdict = verify(purchase, known.any { it.kind == ProductKind.SUBSCRIPTION })
        when (verdict) {
            VerifyResult.Invalid -> {
                log.w("BillingEngine: process: Rejected: verifier refused $ids")
                _events.tryEmit(BillingEvent.VerificationRejected(ids))
                return Outcome.Rejected(ids)
            }
            VerifyResult.Unavailable -> {
                log.w("BillingEngine: process: Unverified: verifier unreachable $ids, retried at the next refresh")
                _events.tryEmit(BillingEvent.VerificationUnavailable(ids))
                return Outcome.Unverified(ids)
            }
            VerifyResult.Valid -> Unit
        }
        return if (known.all { it.kind == ProductKind.CONSUMABLE }) processConsumable(purchase, ids) else processDurable(purchase, ids)
    }

    private suspend fun verify(purchase: RawPurchase, isSubscription: Boolean): VerifyResult {
        val verifier = config.verifier ?: return VerifyResult.Valid
        return try {
            withTimeout(config.callbackTimeoutMillis) {
                verifier.verify(VerifiablePurchase(purchase.productIds, purchase.token, purchase.orderId, isSubscription))
            }
        } catch (e: TimeoutCancellationException) {
            log.w("BillingEngine: verify: Unavailable: timeout")
            VerifyResult.Unavailable
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.w("BillingEngine: verify: Unavailable: ${e.javaClass.simpleName}")
            VerifyResult.Unavailable
        }
    }

    /** Subscription / lifetime: grant first (the user paid), then acknowledge in the background with retries. */
    private fun processDurable(purchase: RawPurchase, ids: List<String>): Outcome {
        val premium = ids.filter { it in premiumIds }.toSet()
        if (!purchase.isAcknowledged) {
            finalize(
                purchase.token, ids, "acknowledge",
                call = { gateway.acknowledge(purchase.token) },
                onFailed = { _events.tryEmit(BillingEvent.AcknowledgeFailed(ids)) },
            )
        }
        return Outcome.Granted(ids, premium)
    }

    /** Consumable: hand it to the app (once), then consume in the background. */
    private suspend fun processConsumable(purchase: RawPurchase, ids: List<String>): Outcome {
        val handler = config.consumableHandler ?: return Outcome.Ignored(ids) // validated at init, defensive only
        val grantId = grantIdOf(purchase.token)
        if (wasConsumed(grantId)) return Outcome.Granted(ids, emptySet()) // consumed a moment ago: nothing to do
        val alreadyGranted = attempt { store.isConsumableGranted(grantId) }.getOrDefault(false)
        if (!alreadyGranted) {
            val granted = try {
                withTimeout(config.callbackTimeoutMillis) {
                    handler.grant(ConsumableGrant(ids.first(), purchase.quantity.coerceAtLeast(1), grantId))
                }
            } catch (e: TimeoutCancellationException) {
                log.w("BillingEngine: processConsumable: Failed: handler timeout")
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.w("BillingEngine: processConsumable: Failed: handler threw ${e.javaClass.simpleName}")
                false
            }
            if (!granted) {
                log.w("BillingEngine: processConsumable: Unverified: handler refused $ids, retried at the next refresh")
                return Outcome.Unverified(ids)
            }
            attempt { store.markConsumableGranted(grantId) }
        }
        finalize(
            purchase.token, ids, "consume",
            call = { gateway.consume(purchase.token) },
            onFailed = { _events.tryEmit(BillingEvent.ConsumeFailed(ids)) },
            onDone = {
                markConsumed(grantId)
                attempt { store.clearConsumableGranted(grantId) }
            },
        )
        return Outcome.Granted(ids, emptySet())
    }

    /**
     * Acknowledge / consume with retries, outside every lock (so a slow retry never blocks the paywall).
     * If it still fails, the purchase stays open in Play and the next refresh tries again (Play allows 3 days).
     */
    private fun finalize(
        token: String,
        ids: List<String>,
        what: String,
        call: suspend () -> Code,
        onFailed: () -> Unit,
        onDone: suspend () -> Unit = {},
    ) {
        if (!inFlight.add(token)) return
        launchSafe {
            try {
                val code = retryingCode(call)
                if (code.isOk || code == Code.ITEM_NOT_OWNED) { // not owned = already acknowledged / consumed
                    log.d("BillingEngine: $what: Success: $ids")
                    onDone()
                } else {
                    log.e("BillingEngine: $what: Failed: code=$code $ids, retried at the next refresh")
                    onFailed()
                }
            } finally {
                inFlight.remove(token)
            }
        }
    }

    // ───────────────────────────── purchase updates (Play calls this) ─────────────────────────────

    private suspend fun onPurchaseUpdate(update: PurchaseUpdate) {
        val result: PurchaseResult = when (update.code) {
            Code.OK -> handleOkUpdate(update.purchases)
            Code.USER_CANCELED -> PurchaseResult.UserCancelled
            Code.ITEM_ALREADY_OWNED -> {
                refreshPurchases()
                PurchaseResult.AlreadyOwned
            }
            else -> PurchaseResult.Failed(update.code.toError())
        }
        log.d("BillingEngine: onPurchaseUpdate: ${update.code} -> ${result.javaClass.simpleName}")
        deliver(result, update)
        if (result is PurchaseResult.Success) launchSafe { refreshPurchases() } // full sync after a new purchase
    }

    private suspend fun handleOkUpdate(purchases: List<RawPurchase>): PurchaseResult {
        if (purchases.isEmpty()) return PurchaseResult.Failed(BillingError.Unknown(Code.OK.raw))
        val outcomes = ledgerMutex.withLock {
            val list = purchases.map { process(it) }
            // A listener call carries only the new purchases: it can add premium, never take it away.
            val granted = list.filterIsInstance<Outcome.Granted>().flatMap { it.premiumProductIds }
            if (granted.isNotEmpty()) {
                val active = _entitlement.value.activeProductIds + granted
                val fresh = subscriptionsOf(purchases, list)
                val subscriptions = fresh + _entitlement.value.subscriptions.filter { s -> fresh.none { it.productId == s.productId } }
                setEntitlement(Entitlement(true, true, active, clock(), subscriptions))
            }
            list
        }
        val granted = outcomes.filterIsInstance<Outcome.Granted>()
        return when {
            granted.isNotEmpty() -> PurchaseResult.Success(granted.flatMap { it.productIds }.distinct())
            outcomes.any { it is Outcome.Pending } -> PurchaseResult.Pending(outcomes.flatMap { it.productIds }.distinct())
            outcomes.any { it is Outcome.Rejected } -> PurchaseResult.Failed(BillingError.VerificationFailed)
            outcomes.any { it is Outcome.Unverified } -> PurchaseResult.Failed(BillingError.NotConfirmedYet)
            else -> PurchaseResult.Failed(BillingError.Unknown(Code.OK.raw))
        }
    }

    /** The open [purchase] call gets its own result; anything else is an unprompted arrival. */
    private fun deliver(result: PurchaseResult, update: PurchaseUpdate) {
        val waiter = pending.get()
        val mine = waiter != null && (update.code != Code.OK || update.purchases.any { waiter.productId in it.productIds })
        if (mine && waiter != null && pending.compareAndSet(waiter, null)) {
            waiter.result.complete(result)
        } else {
            _events.tryEmit(BillingEvent.PurchaseArrived(result))
        }
    }

    // ───────────────────────────── purchase (the paywall calls this) ─────────────────────────────

    suspend fun purchase(request: PurchaseRequest, activity: Activity?): PurchaseResult {
        if (!purchaseMutex.tryLock()) return PurchaseResult.Failed(BillingError.Busy)
        try {
            val result = doPurchase(request, activity)
            _events.tryEmit(BillingEvent.PurchaseFinished(result))
            return result
        } finally {
            purchaseMutex.unlock()
        }
    }

    private suspend fun doPurchase(request: PurchaseRequest, activity: Activity?): PurchaseResult {
        val productId = when (request) {
            is PurchaseRequest.Subscription -> request.productId
            is PurchaseRequest.OneTime -> request.productId
        }
        val configured = byId[productId] ?: return dev("'$productId' is not in BillingConfig.products")
        when (request) {
            is PurchaseRequest.Subscription -> {
                if (configured.kind != ProductKind.SUBSCRIPTION) return dev("'$productId' is not a subscription")
                val given = request.planId
                if (given != null && !ProductIdRules.isValidPlanId(given)) return dev("invalid plan id '$given': ${ProductIdRules.PLAN_ID_HELP}")
            }
            is PurchaseRequest.OneTime -> if (configured.kind == ProductKind.SUBSCRIPTION) return dev("'$productId' is a subscription")
        }

        val connected = ensureConnected()
        if (!connected.isOk) return PurchaseResult.Failed(connected.toError(productId))
        if (catalog[productId] == null) refreshProducts()
        val product = catalog[productId] ?: return PurchaseResult.Failed(BillingError.ProductUnavailable(productId))

        val plan = buildPlan(request, product) ?: return PurchaseResult.Failed(BillingError.ProductUnavailable(productId))
        if (plan is PlanError) return plan.result

        val host = (activity ?: activities.resumed())?.takeUnless { it.isFinishing || it.isDestroyed }
            ?: return PurchaseResult.Failed(BillingError.NoActivity) // a closing Activity cannot show the Play sheet
        config.onBeforePurchaseSheet?.let { attempt { it() } }
        _events.tryEmit(BillingEvent.PurchaseStarted(productId))

        val holder = PendingPurchase(productId, CompletableDeferred())
        pending.set(holder)
        try {
            val launch = gateway.launch(host, (plan as PlanOk).plan)
            when (launch) {
                Code.OK -> Unit
                Code.ITEM_ALREADY_OWNED -> { // Play can answer this straight from launchBillingFlow
                    pending.compareAndSet(holder, null)
                    refreshPurchases()
                    return PurchaseResult.AlreadyOwned
                }
                Code.USER_CANCELED -> {
                    pending.compareAndSet(holder, null)
                    return PurchaseResult.UserCancelled
                }
                else -> {
                    pending.compareAndSet(holder, null)
                    return PurchaseResult.Failed(launch.toError(productId))
                }
            }
            // The Play sheet is open. Processing runs in the engine scope, so even if this caller goes away
            // (Activity destroyed) the purchase is still granted and acknowledged.
            return holder.result.await()
        } finally {
            pending.compareAndSet(holder, null)
        }
    }

    private fun dev(message: String): PurchaseResult {
        log.e("BillingEngine: purchase: Failed: $message")
        return PurchaseResult.Failed(BillingError.Developer(message))
    }

    private sealed interface PlanResult
    private class PlanOk(val plan: LaunchPlan) : PlanResult
    private class PlanError(val result: PurchaseResult) : PlanResult

    /** Finds the exact offer token (the offer the user saw is the offer bought). `null` = no such offer. */
    private suspend fun buildPlan(request: PurchaseRequest, product: RawProduct): PlanResult? {
        return when (request) {
            is PurchaseRequest.Subscription -> {
                // No plan given: use the only base plan Play returned (marketers send product IDs, not plan IDs).
                val plans = product.subscriptionOffers.map { it.planId }.distinct()
                val planId = request.planId ?: when (plans.size) {
                    0 -> return null
                    1 -> plans.first()
                    else -> return PlanError(PurchaseResult.Failed(BillingError.Developer(
                        "'${product.id}' has several base plans $plans: pass planId (or use offer.toRequest())",
                    )))
                }
                val offer = product.subscriptionOffers.firstOrNull { it.planId == planId && it.offerId == request.offerId }
                    ?: return null
                var oldToken: String? = null
                val replace = request.replace
                if (replace != null) {
                    val owned = retrying {
                        val c = ensureConnected()
                        if (!c.isOk) GatewayResult(c) else gateway.queryPurchases()
                    }
                    if (!owned.isOk) return PlanError(PurchaseResult.Failed(owned.code.toError()))
                    oldToken = owned.value.orEmpty().firstOrNull {
                        replace.oldProductId in it.productIds && it.state == RawPurchaseState.PURCHASED
                    }?.token ?: return PlanError(PurchaseResult.Failed(BillingError.Developer("old subscription '${replace.oldProductId}' is not owned")))
                }
                PlanOk(LaunchPlan(product.id, true, offer.token, oldToken, replace?.mode, request.obfuscatedAccountId, request.isOfferPersonalized))
            }
            is PurchaseRequest.OneTime -> {
                val offers = product.oneTimeOffers
                val chosen = when {
                    request.offerId != null || request.purchaseOptionId != null -> offers.firstOrNull {
                        (request.offerId == null || it.offer.offerId == request.offerId) &&
                            (request.purchaseOptionId == null || it.offer.purchaseOptionId == request.purchaseOptionId)
                    }
                    // No choice made: the plain buy option, never a rental / pre-order by accident.
                    else -> offers.firstOrNull { it.offer.kind == OneTimeOfferKind.BUY && it.offer.offerId == null }
                        ?: offers.firstOrNull { it.offer.kind == OneTimeOfferKind.BUY }
                } ?: return null
                PlanOk(LaunchPlan(product.id, false, chosen.token, null, null, request.obfuscatedAccountId, request.isOfferPersonalized))
            }
        }
    }

    suspend fun showInAppMessages(activity: Activity): Code =
        if (activity.isFinishing || activity.isDestroyed) Code.NOT_READY else gateway.showInAppMessages(activity)

    private companion object {
        const val MAX_RECENT = 100
    }

    // ───────────────────────────── entitlement ─────────────────────────────

    /** Must run inside [ledgerMutex] (or before anything else can). Persists, then announces a real change. */
    private suspend fun setEntitlement(next: Entitlement) {
        val previous = _entitlement.value
        _entitlement.value = next
        _isPremium.value = next.isPremium
        attempt { store.save(StoredEntitlement(next.isPremium, next.activeProductIds, next.lastSyncedAtMillis)) }
            .onFailure { log.e("BillingEngine: saveEntitlement: Failed: ${it.javaClass.simpleName}") }
        if (previous.isPremium != next.isPremium || previous.activeProductIds != next.activeProductIds || !previous.isLoaded) {
            _events.tryEmit(BillingEvent.EntitlementChanged(next))
        }
    }
}
