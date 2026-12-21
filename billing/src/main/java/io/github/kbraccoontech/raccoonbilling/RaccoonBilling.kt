package io.github.kbraccoontech.raccoonbilling

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.github.kbraccoontech.raccoonbilling.core.BillingEngine
import io.github.kbraccoontech.raccoonbilling.core.BillingLog
import io.github.kbraccoontech.raccoonbilling.gateway.play.PlayBillingGateway
import io.github.kbraccoontech.raccoonbilling.model.BillingError
import io.github.kbraccoontech.raccoonbilling.model.BillingEvent
import io.github.kbraccoontech.raccoonbilling.model.ConnectionState
import io.github.kbraccoontech.raccoonbilling.model.Entitlement
import io.github.kbraccoontech.raccoonbilling.model.ProductsState
import io.github.kbraccoontech.raccoonbilling.model.PurchaseRequest
import io.github.kbraccoontech.raccoonbilling.model.PurchaseResult
import io.github.kbraccoontech.raccoonbilling.model.RestoreResult
import io.github.kbraccoontech.raccoonbilling.platform.ForegroundActivityTracker
import io.github.kbraccoontech.raccoonbilling.store.DataStoreEntitlementStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.io.File

/**
 * Raccoon Billing: Google Play subscriptions and one-time products behind one app-lifetime layer.
 *
 * ```
 * // Application.onCreate
 * RaccoonBilling.init(this, BillingConfig(products = listOf(
 *     BillingProduct("basic_product_weekly", ProductKind.SUBSCRIPTION),
 *     BillingProduct("com.example.app", ProductKind.ONE_TIME),
 * )))
 *
 * // ads / UI
 * RaccoonBilling.isPremium.collect { premium -> ... }
 *
 * // paywall
 * RaccoonBilling.products            // StateFlow<ProductsState>: prices come from Play, never hardcoded
 * RaccoonBilling.purchase(PurchaseRequest.Subscription(productId, planId, offerId))
 * RaccoonBilling.restore()
 * ```
 * No Play Billing type appears in this API, so screens and ViewModels can use it directly.
 *
 * **No public function throws**: an unexpected failure becomes a failed result, and before [init] (or in a
 * non-main process) the API answers "not ready" instead of crashing.
 * **After a purchase** do not restart screens from the purchase call: the Activity may be gone, or the process
 * killed while the Play sheet was open. Collect [isPremium] / [entitlement] with a lifecycle-aware collector
 * and update the UI from there.
 */
object RaccoonBilling {

    @Volatile private var engine: BillingEngine? = null
    @Volatile private var app: Application? = null

    val isInitialized: Boolean get() = engine != null

    /**
     * Starts billing. Call once from `Application.onCreate` (on the main thread). A second call is ignored.
     * Returns at once: connecting and the first sync run in the background.
     */
    @Synchronized
    fun init(application: Application, config: BillingConfig) {
        if (engine != null) return
        // Billing lives in the MAIN process only. A second process (push, WebView, ...) would open a second
        // BillingClient and write the same DataStore file: a known source of crashes. There [isInitialized] stays false.
        if (!isMainProcess(application)) return
        val tracker = ForegroundActivityTracker()
        application.registerActivityLifecycleCallbacks(tracker)
        // Default dispatcher only: the library owns no thread of its own and never blocks the main thread.
        // The handler is the last net: a stray exception in a billing job is logged, never a crash.
        // Logs never contain tokens, order ids or personal data, so [BillingConfig.logToLogcat] alone decides.
        val logger = BillingLog(config.logger, config.logToLogcat)
        log = logger
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default +
                CoroutineExceptionHandler { _, t -> logger.e("RaccoonBilling: uncaught: ${t.javaClass.simpleName}") },
        )
        val created = BillingEngine(
            config = config,
            gateway = PlayBillingGateway(application),
            store = config.store ?: DataStoreEntitlementStore(application),
            activities = tracker,
            scope = scope,
            log = logger,
        )
        engine = created
        app = application
        if (config.refreshOnForeground) {
            // Back from the background (or from the Play sheet / Play Store): purchases are checked again.
            val observer = object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = created.onForeground()
            }
            // addObserver must run on the main thread: init() may be called from anywhere.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                ProcessLifecycleOwner.get().lifecycle.addObserver(observer)
            } else {
                Handler(Looper.getMainLooper()).post { ProcessLifecycleOwner.get().lifecycle.addObserver(observer) }
            }
        }
        created.start()
    }

    private fun isMainProcess(app: Application): Boolean = try {
        if (Build.VERSION.SDK_INT >= 28) {
            Application.getProcessName() == app.packageName
        } else {
            File("/proc/self/cmdline").readText().trim { it == '\u0000' || it.isWhitespace() } == app.packageName
        }
    } catch (e: Exception) {
        true // cannot tell: act as the main process rather than leave billing off
    }

    /** Answers used before [init] or in a non-main process: "not ready", never a crash. */
    private object Inert {
        val connection = MutableStateFlow(ConnectionState.DISCONNECTED).asStateFlow()
        val products = MutableStateFlow<ProductsState>(ProductsState.Error(BillingError.NotReady)).asStateFlow()
        val entitlement = MutableStateFlow(Entitlement(true, false, emptySet(), null)).asStateFlow()
        val isPremium = MutableStateFlow(false).asStateFlow()
        val events = MutableSharedFlow<BillingEvent>().asSharedFlow()
    }

    @Volatile private var warned = false

    /** Silent until [init]. */
    @Volatile private var log: BillingLog = BillingLog.Silent

    private fun e(): BillingEngine? {
        val current = engine
        if (current == null && !warned) {
            warned = true
            log.e("RaccoonBilling: e: NotReady: used before init() or in a non-main process")
        }
        return current
    }

    private suspend fun <T> guard(notReady: T, onError: T, block: suspend (BillingEngine) -> T): T {
        val current = e() ?: return notReady
        return try {
            block(current)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            log.e("RaccoonBilling: guard: Failed: ${t.javaClass.simpleName}")
            onError
        }
    }

    /** Connected to Google Play or not. */
    val connection: StateFlow<ConnectionState> get() = e()?.connection ?: Inert.connection

    /** Products and prices from Play Console. [ProductsState.Ready] has everything a paywall shows. */
    val products: StateFlow<ProductsState> get() = e()?.products ?: Inert.products

    /** What the user owns, from the offline cache first, then from Play. */
    val entitlement: StateFlow<Entitlement> get() = e()?.entitlement ?: Inert.entitlement

    /** `true` = premium (ads off, features open). Only this layer writes it. */
    val isPremium: StateFlow<Boolean> get() = e()?.isPremium ?: Inert.isPremium

    /** Unprompted purchases (pending payment completed, promo code) and analytics milestones. No tokens inside. */
    val events: SharedFlow<BillingEvent> get() = e()?.events ?: Inert.events

    /** Suspends until the offline cache is read (milliseconds): use it before deciding to show a paywall at start. */
    suspend fun awaitEntitlementLoaded(): Entitlement = entitlement.first { it.isLoaded }

    /**
     * Opens the Play sheet and waits for the answer. Without [activity] the resumed Activity is used.
     * Only [PurchaseResult.Success] and [PurchaseResult.AlreadyOwned] let the user past the paywall.
     */
    suspend fun purchase(request: PurchaseRequest, activity: Activity? = null): PurchaseResult =
        guard(PurchaseResult.Failed(BillingError.NotReady), PurchaseResult.Failed(BillingError.Unknown(-1))) { it.purchase(request, activity) }

    /** Restore Purchases button: asks Play again. On an error the cached entitlement stays. */
    suspend fun restore(): RestoreResult =
        guard(RestoreResult.Failed(BillingError.NotReady), RestoreResult.Failed(BillingError.Unknown(-1))) { it.refreshPurchases() }

    /** Reload products and prices (for a "Try again" button after [ProductsState.Error]). */
    suspend fun refreshProducts(): ProductsState =
        guard(Inert.products.value, ProductsState.Error(BillingError.Unknown(-1))) { it.refreshProducts() }

    /** Play's own messages (for example "payment declined, update your card"). Optional; call from a resumed Activity. */
    suspend fun showInAppMessages(activity: Activity): Boolean =
        guard(false, false) { it.showInAppMessages(activity).isOk }

    /**
     * The Play "manage subscriptions" screen. [productId] opens that subscription directly.
     * Start it from a Settings button; it is not an ad, so no App Open suppression is needed.
     */
    fun manageSubscriptionIntent(productId: String? = null): Intent {
        val pkg = app?.packageName.orEmpty()
        val uri = Uri.parse("https://play.google.com/store/account/subscriptions").buildUpon()
            .apply { if (pkg.isNotEmpty()) appendQueryParameter("package", pkg) }
            .apply { productId?.let { appendQueryParameter("sku", it) } }
            .build()
        return Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** User-facing text for an error, as a hint only: write your own copy in the app's strings. */
    fun isSilent(result: PurchaseResult): Boolean =
        result is PurchaseResult.UserCancelled || (result is PurchaseResult.Failed && result.error is BillingError.Busy)
}
