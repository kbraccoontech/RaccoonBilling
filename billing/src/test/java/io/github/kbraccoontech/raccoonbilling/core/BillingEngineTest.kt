package io.github.kbraccoontech.raccoonbilling.core

import io.github.kbraccoontech.raccoonbilling.BillingConfig
import io.github.kbraccoontech.raccoonbilling.BillingProduct
import io.github.kbraccoontech.raccoonbilling.ProductKind
import io.github.kbraccoontech.raccoonbilling.RetryPolicy
import io.github.kbraccoontech.raccoonbilling.gateway.Code
import io.github.kbraccoontech.raccoonbilling.gateway.GatewayResult
import io.github.kbraccoontech.raccoonbilling.gateway.PurchaseUpdate
import io.github.kbraccoontech.raccoonbilling.gateway.RawPurchaseState
import io.github.kbraccoontech.raccoonbilling.model.ActiveSubscription
import io.github.kbraccoontech.raccoonbilling.model.BillingError
import io.github.kbraccoontech.raccoonbilling.model.BillingEvent
import io.github.kbraccoontech.raccoonbilling.model.ConnectionState
import io.github.kbraccoontech.raccoonbilling.model.OneTimeOfferKind
import io.github.kbraccoontech.raccoonbilling.model.ProductsState
import io.github.kbraccoontech.raccoonbilling.model.PurchaseRequest
import io.github.kbraccoontech.raccoonbilling.model.PurchaseResult
import io.github.kbraccoontech.raccoonbilling.model.RecurrenceMode
import io.github.kbraccoontech.raccoonbilling.model.ReplaceSubscription
import io.github.kbraccoontech.raccoonbilling.model.RestoreResult
import io.github.kbraccoontech.raccoonbilling.spi.ConsumableGrant
import io.github.kbraccoontech.raccoonbilling.spi.ConsumableHandler
import io.github.kbraccoontech.raccoonbilling.spi.PurchaseVerifier
import io.github.kbraccoontech.raccoonbilling.spi.StoredEntitlement
import io.github.kbraccoontech.raccoonbilling.spi.VerifyResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BillingEngineTest {

    private val sub = BillingProduct("sub_weekly", ProductKind.SUBSCRIPTION)
    private val life = BillingProduct("lifetime", ProductKind.ONE_TIME)
    private val coins = BillingProduct("coins_100", ProductKind.CONSUMABLE)

    /** The engine's own scope on the test clock (not a child of the test, so a retry timer never blocks the test end). */
    private fun TestScope.engineScope() = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))

    private class Rig(
        val gateway: FakeGateway,
        val store: FakeStore,
        val engine: BillingEngine,
        val events: MutableList<BillingEvent>,
    )

    private fun TestScope.rig(
        products: List<BillingProduct>,
        gateway: FakeGateway = FakeGateway(),
        store: FakeStore = FakeStore(),
        verifier: PurchaseVerifier? = null,
        handler: ConsumableHandler? = null,
        maxCacheAge: Long? = null,
        timeout: Long = 30_000,
        scope: CoroutineScope = engineScope(),
    ): Rig {
        val config = BillingConfig(
            products = products, verifier = verifier, consumableHandler = handler,
            maxCacheAgeMillis = maxCacheAge, callbackTimeoutMillis = timeout,
        )
        val engine = BillingEngine(config, gateway, store, FakeActivities(), scope, clock = { currentTime }, log = BillingLog.Silent)
        val events = mutableListOf<BillingEvent>()
        CoroutineScope(UnconfinedTestDispatcher(testScheduler)).launch { engine.events.collect { events += it } }
        return Rig(gateway, store, engine, events)
    }

    // ───────────── start-up, cache, refresh ─────────────

    @Test fun `offline start keeps cached premium and never revokes it`() = runTest {
        val gw = FakeGateway().apply { connectResults += List(10) { Code.SERVICE_UNAVAILABLE } }
        val store = FakeStore(StoredEntitlement(true, setOf("sub_weekly"), 5L))
        val r = rig(listOf(sub), gw, store)
        r.engine.start(); advanceUntilIdle()
        assertTrue(r.engine.entitlement.value.isLoaded)
        assertTrue(r.engine.isPremium.value)
        assertTrue(r.engine.products.value is ProductsState.Error)
    }

    @Test fun `no cache and no answer means free tier, loaded`() = runTest {
        val gw = FakeGateway().apply { connectResults += List(10) { Code.BILLING_UNAVAILABLE } }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertTrue(r.engine.entitlement.value.isLoaded)
        assertFalse(r.engine.isPremium.value)
    }

    @Test fun `unreadable disk cache falls back to free tier without crashing`() = runTest {
        val r = rig(listOf(sub), store = FakeStore().apply { failLoad = true })
        r.engine.start(); advanceUntilIdle()
        assertTrue(r.engine.entitlement.value.isLoaded)
        assertFalse(r.engine.isPremium.value)
    }

    @Test fun `stale cache is dropped only when maxCacheAge is set`() = runTest {
        val stored = StoredEntitlement(true, setOf("sub_weekly"), 0L)
        val offline = { FakeGateway().apply { connectResults += List(10) { Code.BILLING_UNAVAILABLE } } }
        testScheduler.advanceTimeBy(5_000)
        val strict = rig(listOf(sub), offline(), FakeStore(stored), maxCacheAge = 1_000)
        strict.engine.start(); advanceUntilIdle()
        assertFalse(strict.engine.isPremium.value)
        val relaxed = rig(listOf(sub), offline(), FakeStore(stored))
        relaxed.engine.start(); advanceUntilIdle()
        assertTrue("default keeps the cached premium", relaxed.engine.isPremium.value)
    }

    @Test fun `active subscription is granted and acknowledged exactly once`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly")) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertTrue(r.engine.isPremium.value)
        assertEquals(setOf("sub_weekly"), r.engine.entitlement.value.activeProductIds)
        assertEquals(1, gw.acks.size)
    }

    @Test fun `a purchase Play lists as acknowledged is not acknowledged again`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly", acknowledged = true)) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertTrue(r.engine.isPremium.value)
        assertTrue(gw.acks.isEmpty())
    }

    @Test fun `expired or refunded subscription revokes premium at the next good refresh`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly", acknowledged = true)) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertTrue(r.engine.isPremium.value)
        gw.defaultPurchases = owned()
        val result = r.engine.refreshPurchases()
        assertTrue(result is RestoreResult.Restored)
        assertFalse(r.engine.isPremium.value)
        assertTrue(r.events.any { it is BillingEvent.EntitlementChanged && !it.entitlement.isPremium })
    }

    @Test fun `failed purchase query keeps the cache and reports the error`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly", acknowledged = true)) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        gw.defaultPurchases = GatewayResult(Code.NETWORK_ERROR)
        val result = r.engine.refreshPurchases()
        assertTrue(result is RestoreResult.Failed)
        assertTrue("a network error must not take premium away", r.engine.isPremium.value)
    }

    @Test fun `suspended subscription is not entitled`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly", suspended = true)) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertFalse(r.engine.isPremium.value)
    }

    @Test fun `unknown product is ignored and never acknowledged`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("mystery")) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertFalse(r.engine.isPremium.value)
        assertTrue(gw.acks.isEmpty())
    }

    // ───────────── pending ─────────────

    @Test fun `pending purchase gives no premium and is not acknowledged`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("lifetime", state = RawPurchaseState.PENDING)) }
        val r = rig(listOf(life), gw)
        r.engine.start(); advanceUntilIdle()
        assertFalse(r.engine.isPremium.value)
        assertTrue(gw.acks.isEmpty())
    }

    @Test fun `pending that later becomes purchased is granted at the next refresh`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("lifetime", state = RawPurchaseState.PENDING)) }
        val r = rig(listOf(life), gw)
        r.engine.start(); advanceUntilIdle()
        gw.defaultPurchases = owned(purchase("lifetime"))
        r.engine.refreshPurchases(); advanceUntilIdle()
        assertTrue(r.engine.isPremium.value)
        assertEquals(1, gw.acks.size)
    }

    // ───────────── acknowledge retry ─────────────

    @Test fun `acknowledge is retried with backoff and then succeeds`() = runTest {
        val gw = FakeGateway().apply {
            defaultPurchases = owned(purchase("sub_weekly"))
            ackResults += listOf(Code.ERROR, Code.SERVICE_UNAVAILABLE, Code.OK)
        }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertEquals(3, gw.acks.size)
        assertTrue(r.events.none { it is BillingEvent.AcknowledgeFailed })
    }

    @Test fun `acknowledge that keeps failing is reported but premium stays granted`() = runTest {
        val gw = FakeGateway().apply {
            defaultPurchases = owned(purchase("sub_weekly"))
            ackResults += List(10) { Code.ERROR }
        }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertTrue(r.engine.isPremium.value)
        assertTrue(r.events.any { it is BillingEvent.AcknowledgeFailed })
        assertEquals("first try + 3 retries", 4, gw.acks.size)
    }

    @Test fun `acknowledge BILLING_UNAVAILABLE is not retried in a loop`() = runTest {
        val gw = FakeGateway().apply {
            defaultPurchases = owned(purchase("sub_weekly"))
            ackResults += List(10) { Code.BILLING_UNAVAILABLE }
        }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertEquals(1, gw.acks.size)
    }

    @Test fun `two refreshes at once never run two acknowledges for one purchase`() = runTest {
        val gw = FakeGateway().apply {
            defaultPurchases = owned(purchase("sub_weekly"))
            ackResults += List(3) { Code.ERROR }
        }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceTimeBy(500) // first acknowledge is waiting for its retry
        val a = async { r.engine.refreshPurchases() }
        val b = async { r.engine.refreshPurchases() }
        a.await(); b.await(); advanceUntilIdle()
        assertEquals("one in-flight acknowledge per token: first try + 3 retries", 4, gw.acks.size)
    }

    // ───────────── purchase flow ─────────────

    private fun TestScope.successUpdate(gw: FakeGateway, vararg ids: String) {
        gw.onLaunch = { launch { gw.emit(PurchaseUpdate(Code.OK, listOf(purchase(*ids)))) } }
    }

    @Test fun `purchase success grants premium, acknowledges and returns Success`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly()) }
        successUpdate(gw, "sub_weekly")
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val result = r.engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null)
        assertEquals(PurchaseResult.Success(listOf("sub_weekly")), result)
        assertTrue(result.unlocksPremium)
        assertTrue(r.engine.isPremium.value)
        advanceUntilIdle()
        assertTrue(gw.acks.isNotEmpty())
        assertEquals("tok-plan-weekly-null", gw.launches.single().offerToken)
    }

    @Test fun `plan id is found automatically when the product has one plan`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly(plan = "any-plan-name")) }
        successUpdate(gw, "sub_weekly")
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val result = r.engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null)
        assertTrue(result is PurchaseResult.Success)
        assertEquals("tok-any-plan-name-null", gw.launches.single().offerToken)
    }

    @Test fun `several base plans without a plan id is a clear developer error and nothing is bought`() = runTest {
        val two = subProduct(
            "sub_weekly",
            subOffer("plan-a", null, phases = listOf(phase(1, "P1W"))),
            subOffer("plan-b", null, phases = listOf(phase(2, "P1M"))),
        )
        val gw = FakeGateway().apply { defaultProducts = query(two) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val result = r.engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null)
        assertTrue((result as PurchaseResult.Failed).error is BillingError.Developer)
        assertTrue(gw.launches.isEmpty())
    }

    @Test fun `the offer the paywall showed is the offer that is bought`() = runTest {
        val trial = subOffer(
            "plan-weekly", "freetrial",
            phases = listOf(phase(0, "P3D", RecurrenceMode.FINITE_RECURRING, 1), phase(1_990_000, "P1W")),
        )
        val base = subOffer("plan-weekly", null, phases = listOf(phase(1_990_000, "P1W")))
        val gw = FakeGateway().apply { defaultProducts = query(subProduct("sub_weekly", base, trial)) }
        successUpdate(gw, "sub_weekly")
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val product = (r.engine.products.value as ProductsState.Ready).product("sub_weekly")!!
        val offer = product.preferredOffer()!!
        assertTrue(offer.hasFreeTrial)
        assertEquals(3, offer.freeTrialDays)
        r.engine.purchase(offer.toRequest(), null)
        assertEquals(trial.token, gw.launches.single().offerToken)
    }

    @Test fun `an offer id Play does not have is ProductUnavailable`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly()) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val result = r.engine.purchase(PurchaseRequest.Subscription("sub_weekly", offerId = "nope"), null)
        assertEquals(PurchaseResult.Failed(BillingError.ProductUnavailable("sub_weekly")), result)
    }

    @Test fun `user cancel is silent and grants nothing`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly()) }
        gw.onLaunch = { launch { gw.emit(PurchaseUpdate(Code.USER_CANCELED, emptyList())) } }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val result = r.engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null)
        assertEquals(PurchaseResult.UserCancelled, result)
        assertFalse(r.engine.isPremium.value)
    }

    @Test fun `pending payment result is Pending and does not unlock`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(inAppProduct("lifetime")) }
        gw.onLaunch = {
            launch { gw.emit(PurchaseUpdate(Code.OK, listOf(purchase("lifetime", state = RawPurchaseState.PENDING)))) }
        }
        val r = rig(listOf(life), gw)
        r.engine.start(); advanceUntilIdle()
        val result = r.engine.purchase(PurchaseRequest.OneTime("lifetime"), null)
        assertTrue(result is PurchaseResult.Pending)
        assertFalse(result.unlocksPremium)
        assertFalse(r.engine.isPremium.value)
    }

    @Test fun `already owned from the launch call runs a restore`() = runTest {
        val gw = FakeGateway().apply {
            defaultProducts = query(weekly())
            launchResult = Code.ITEM_ALREADY_OWNED
            defaultPurchases = owned(purchase("sub_weekly", acknowledged = true))
        }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val result = r.engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null)
        assertEquals(PurchaseResult.AlreadyOwned, result)
        assertTrue(result.unlocksPremium)
        assertTrue(r.engine.isPremium.value)
    }

    @Test fun `already owned from the update callback runs a restore`() = runTest {
        val gw = FakeGateway().apply {
            defaultProducts = query(weekly())
            defaultPurchases = owned(purchase("sub_weekly", acknowledged = true))
        }
        gw.onLaunch = { launch { gw.emit(PurchaseUpdate(Code.ITEM_ALREADY_OWNED, emptyList())) } }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertEquals(PurchaseResult.AlreadyOwned, r.engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null))
    }

    @Test fun `a second tap while a sheet is open is Busy`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly()) } // no update emitted: the sheet stays open
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val first = async { r.engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null) }
        advanceUntilIdle()
        val second = r.engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null)
        assertEquals(PurchaseResult.Failed(BillingError.Busy), second)
        gw.emit(PurchaseUpdate(Code.USER_CANCELED, emptyList()))
        assertEquals(PurchaseResult.UserCancelled, first.await())
        assertEquals("only one sheet was opened", 1, gw.launches.size)
    }

    @Test fun `a cancelled caller does not stop the purchase from being granted`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly()); defaultPurchases = owned(purchase("sub_weekly")) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val caller = launch { r.engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null) }
        advanceUntilIdle()
        caller.cancel() // the screen went away while the Play sheet was open
        advanceUntilIdle()
        gw.emit(PurchaseUpdate(Code.OK, listOf(purchase("sub_weekly"))))
        advanceUntilIdle()
        assertTrue("still granted", r.engine.isPremium.value)
        assertTrue(gw.acks.isNotEmpty())
        assertTrue(r.events.any { it is BillingEvent.PurchaseArrived })
    }

    @Test fun `no resumed activity answers NoActivity before any sheet`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly()) }
        val engine = BillingEngine(BillingConfig(listOf(sub)), gw, FakeStore(), FakeActivities(null), engineScope(), clock = { 0L })
        engine.start(); advanceUntilIdle()
        assertEquals(PurchaseResult.Failed(BillingError.NoActivity), engine.purchase(PurchaseRequest.Subscription("sub_weekly"), null))
        assertTrue(gw.launches.isEmpty())
    }

    @Test fun `product that is not configured or of the wrong kind is a developer error`() = runTest {
        val r = rig(listOf(sub))
        r.engine.start(); advanceUntilIdle()
        assertTrue((r.engine.purchase(PurchaseRequest.Subscription("other"), null) as PurchaseResult.Failed).error is BillingError.Developer)
        assertTrue((r.engine.purchase(PurchaseRequest.OneTime("sub_weekly"), null) as PurchaseResult.Failed).error is BillingError.Developer)
    }

    @Test fun `purchase arriving without an open sheet is an event and not lost`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly()); defaultPurchases = owned(purchase("sub_weekly")) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        gw.emit(PurchaseUpdate(Code.OK, listOf(purchase("sub_weekly")))) // promo code / pending payment finished
        advanceUntilIdle()
        assertTrue(r.engine.isPremium.value)
        assertTrue(r.events.any { it is BillingEvent.PurchaseArrived && it.result is PurchaseResult.Success })
    }

    @Test fun `upgrade finds the old purchase token and fails clearly when it is not owned`() = runTest {
        val gw = FakeGateway().apply {
            defaultProducts = query(weekly("sub_weekly"), weekly("sub_yearly", "plan-yearly"))
            defaultPurchases = owned(purchase("sub_weekly", acknowledged = true, token = "old-token"))
        }
        successUpdate(gw, "sub_yearly")
        val r = rig(listOf(sub, BillingProduct("sub_yearly", ProductKind.SUBSCRIPTION)), gw)
        r.engine.start(); advanceUntilIdle()
        r.engine.purchase(PurchaseRequest.Subscription("sub_yearly", replace = ReplaceSubscription("sub_weekly")), null)
        assertEquals("old-token", gw.launches.single().oldPurchaseToken)
        gw.defaultPurchases = owned()
        val missing = r.engine.purchase(PurchaseRequest.Subscription("sub_yearly", replace = ReplaceSubscription("sub_weekly")), null)
        assertTrue((missing as PurchaseResult.Failed).error is BillingError.Developer)
    }

    @Test fun `one-time buy never picks a rental or pre-order by accident`() = runTest {
        val rent = inAppProduct("lifetime", OneTimeOfferKind.RENT, "rent")
        val buy = inAppProduct("lifetime", OneTimeOfferKind.BUY, null)
        val both = rent.copy(oneTimeOffers = rent.oneTimeOffers + buy.oneTimeOffers)
        val gw = FakeGateway().apply { defaultProducts = query(both) }
        successUpdate(gw, "lifetime")
        val r = rig(listOf(life), gw)
        r.engine.start(); advanceUntilIdle()
        r.engine.purchase(PurchaseRequest.OneTime("lifetime"), null)
        assertEquals(buy.oneTimeOffers.single().token, gw.launches.single().offerToken)
    }

    // ───────────── products ─────────────

    @Test fun `product query errors are retried 1s 2s 4s then give up`() = runTest {
        val gw = FakeGateway().apply { productResults += List(10) { GatewayResult(Code.ERROR) } }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertEquals("first try + 3 retries", 4, gw.productQueries)
        assertTrue(r.engine.products.value is ProductsState.Error)
        assertEquals(7_000, currentTime) // 1s + 2s + 4s of virtual time
    }

    @Test fun `BILLING_UNAVAILABLE is never retried`() = runTest {
        val gw = FakeGateway().apply { productResults += listOf(GatewayResult(Code.BILLING_UNAVAILABLE)) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertEquals(1, gw.productQueries)
        assertEquals(ProductsState.Error(BillingError.BillingUnavailable), r.engine.products.value)
    }

    @Test fun `ids Play did not return are listed as unavailable`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly()) }
        val r = rig(listOf(sub, life), gw)
        r.engine.start(); advanceUntilIdle()
        val ready = r.engine.products.value as ProductsState.Ready
        assertEquals(listOf("lifetime"), ready.unavailableIds)
        assertEquals(1, ready.products.size)
    }

    @Test fun `a later failed product refresh keeps the list already shown`() = runTest {
        val gw = FakeGateway().apply { defaultProducts = query(weekly()) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        gw.productResults += List(10) { GatewayResult(Code.NETWORK_ERROR) }
        r.engine.refreshProducts()
        assertTrue(r.engine.products.value is ProductsState.Ready)
    }

    @Test fun `connection that fails once is retried and recovers`() = runTest {
        val gw = FakeGateway().apply {
            connectResults += listOf(Code.SERVICE_UNAVAILABLE, Code.OK)
            defaultProducts = query(weekly())
        }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        assertEquals(ConnectionState.CONNECTED, r.engine.connection.value)
        assertTrue(r.engine.products.value is ProductsState.Ready)
    }

    // ───────────── server verification ─────────────

    @Test fun `verifier Invalid grants nothing and acknowledges nothing`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly")) }
        val r = rig(listOf(sub), gw, verifier = PurchaseVerifier { VerifyResult.Invalid })
        r.engine.start(); advanceUntilIdle()
        assertFalse(r.engine.isPremium.value)
        assertTrue(gw.acks.isEmpty())
        assertTrue(r.events.any { it is BillingEvent.VerificationRejected })
    }

    @Test fun `verifier Unavailable grants nothing new but never revokes what the cache had`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly", acknowledged = true)) }
        val store = FakeStore(StoredEntitlement(true, setOf("sub_weekly"), 1L))
        val r = rig(listOf(sub), gw, store, verifier = PurchaseVerifier { VerifyResult.Unavailable })
        r.engine.start(); advanceUntilIdle()
        assertTrue("cached premium stays while the server is down", r.engine.isPremium.value)
        val freshGw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly")) }
        val fresh = rig(listOf(sub), freshGw, FakeStore(), verifier = PurchaseVerifier { VerifyResult.Unavailable })
        fresh.engine.start(); advanceUntilIdle()
        assertFalse("a new unverified purchase is not granted", fresh.engine.isPremium.value)
        assertTrue(freshGw.acks.isEmpty())
    }

    @Test fun `verifier that throws or hangs counts as Unavailable and never blocks billing`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly")) }
        val throwing = rig(listOf(sub), gw, verifier = PurchaseVerifier { error("server 500") })
        throwing.engine.start(); advanceUntilIdle()
        assertFalse(throwing.engine.isPremium.value)

        val hangGw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly")) }
        val hang = rig(listOf(sub), hangGw, verifier = PurchaseVerifier { awaitCancellation() }, timeout = 5_000)
        hang.engine.start(); advanceUntilIdle()
        assertFalse(hang.engine.isPremium.value)
        assertTrue("refresh finished, the lock was released", hang.engine.refreshPurchases() is RestoreResult.Restored)
    }

    @Test fun `verifier Valid grants and acknowledges`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly")) }
        val r = rig(listOf(sub), gw, verifier = PurchaseVerifier { VerifyResult.Valid })
        r.engine.start(); advanceUntilIdle()
        assertTrue(r.engine.isPremium.value)
        assertEquals(1, gw.acks.size)
    }

    // ───────────── consumables ─────────────

    @Test fun `consumable is handed to the app once then consumed and never counts as premium`() = runTest {
        val grants = mutableListOf<ConsumableGrant>()
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("coins_100", quantity = 3)) }
        val r = rig(listOf(coins), gw, handler = { grants += it; true })
        r.engine.start(); advanceUntilIdle()
        assertEquals(1, grants.size)
        assertEquals(3, grants.single().quantity)
        assertEquals(1, gw.consumes.size)
        assertFalse(r.engine.isPremium.value)
        assertTrue("ledger entry removed after consume", r.store.granted.isEmpty())
    }

    @Test fun `consumable refused by the app is not consumed and is offered again`() = runTest {
        var accept = false
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("coins_100")) }
        val r = rig(listOf(coins), gw, handler = { accept })
        r.engine.start(); advanceUntilIdle()
        assertTrue(gw.consumes.isEmpty())
        accept = true
        r.engine.refreshPurchases(); advanceUntilIdle()
        assertEquals(1, gw.consumes.size)
    }

    @Test fun `consume that fails never grants twice`() = runTest {
        var grants = 0
        val gw = FakeGateway().apply {
            defaultPurchases = owned(purchase("coins_100"))
            consumeResults += List(4) { Code.ERROR }
        }
        val r = rig(listOf(coins), gw, handler = { grants++; true })
        r.engine.start(); advanceUntilIdle()
        r.engine.refreshPurchases(); advanceUntilIdle() // still listed: the ledger stops a second grant
        assertEquals(1, grants)
        assertTrue(r.events.any { it is BillingEvent.ConsumeFailed })
    }

    @Test fun `handler that throws or hangs is treated as refused`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("coins_100")) }
        val throwing = rig(listOf(coins), gw, handler = { error("db locked") })
        throwing.engine.start(); advanceUntilIdle()
        assertTrue(gw.consumes.isEmpty())
        val hangGw = FakeGateway().apply { defaultPurchases = owned(purchase("coins_100")) }
        val hanging = rig(listOf(coins), hangGw, handler = { awaitCancellation() }, timeout = 1_000)
        hanging.engine.start(); advanceUntilIdle()
        assertTrue(hangGw.consumes.isEmpty())
    }

    // ───────────── safety nets ─────────────

    @Test fun `sync result wins over an older disk value`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly", acknowledged = true)) }
        val r = rig(listOf(sub), gw, FakeStore(StoredEntitlement(false, emptySet(), null)))
        r.engine.start(); advanceUntilIdle()
        assertTrue(r.engine.isPremium.value)
    }

    @Test fun `no retry policy means a single try`() = runTest {
        val gw = FakeGateway().apply { productResults += List(10) { GatewayResult(Code.ERROR) } }
        val config = BillingConfig(listOf(sub), retry = RetryPolicy.None)
        val engine = BillingEngine(config, gw, FakeStore(), FakeActivities(), engineScope(), clock = { 0L })
        engine.start(); advanceUntilIdle()
        assertEquals(1, gw.productQueries)
    }

    // ───────────── subscription state ─────────────

    @Test fun `entitlement shows auto-renew state and purchase time but never a token`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly", acknowledged = true, autoRenewing = false, time = 42L)) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        val subs = r.engine.entitlement.value.subscriptions
        assertEquals(listOf(ActiveSubscription("sub_weekly", false, 42L)), subs)
        assertFalse(subs.toString().contains("token"))
        assertTrue(r.engine.isPremium.value)
    }

    @Test fun `resubscribing shows renewing again, a refresh with no purchase empties the list`() = runTest {
        val gw = FakeGateway().apply { defaultPurchases = owned(purchase("sub_weekly", acknowledged = true, autoRenewing = false)) }
        val r = rig(listOf(sub), gw)
        r.engine.start(); advanceUntilIdle()
        gw.defaultPurchases = owned(purchase("sub_weekly", acknowledged = true, autoRenewing = true))
        r.engine.refreshPurchases()
        assertTrue(r.engine.entitlement.value.subscriptions.single().isAutoRenewing)
        gw.defaultPurchases = owned()
        r.engine.refreshPurchases()
        assertTrue(r.engine.entitlement.value.subscriptions.isEmpty())
    }
}
