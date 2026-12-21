package io.github.kbraccoontech.raccoonbilling.spi

/** What the library keeps on disk so premium is known on an offline start. */
data class StoredEntitlement(
    val isPremium: Boolean,
    val activeProductIds: Set<String>,
    val lastSyncedAtMillis: Long?,
) {
    companion object {
        val EMPTY = StoredEntitlement(isPremium = false, activeProductIds = emptySet(), lastSyncedAtMillis = null)
    }
}

/**
 * Where the entitlement cache and the consumable ledger live. The default is a Preferences DataStore
 *. Replace it only to keep the flag somewhere else (for example the app's own storage).
 * All calls are `suspend`: never block the main thread inside an implementation.
 */
interface EntitlementStore {
    suspend fun load(): StoredEntitlement
    suspend fun save(entitlement: StoredEntitlement)

    /** Consumables granted to the app but not consumed in Play yet (so a retry never grants twice). */
    suspend fun isConsumableGranted(grantId: String): Boolean
    suspend fun markConsumableGranted(grantId: String)
    suspend fun clearConsumableGranted(grantId: String)
}

/** A purchase the server should check. The token goes to your backend only: never log it or send it to analytics. */
data class VerifiablePurchase(
    val productIds: List<String>,
    val purchaseToken: String,
    val orderId: String?,
    val isSubscription: Boolean,
)

sealed interface VerifyResult {
    /** Genuine: the library grants and acknowledges. */
    data object Valid : VerifyResult

    /** Fake / refunded / reused: nothing is granted, nothing is acknowledged (Play refunds it after 3 days). */
    data object Invalid : VerifyResult

    /** Server not reachable: nothing changes now (an existing entitlement stays), retried at the next refresh. */
    data object Unavailable : VerifyResult
}

/** Optional server-side check. */
fun interface PurchaseVerifier {
    suspend fun verify(purchase: VerifiablePurchase): VerifyResult
}

/**
 * One consumable purchase to give to the user (credits, coins ...). [grantId] is stable for this purchase:
 * use it to make your grant idempotent (the same grant can arrive again after a crash).
 */
data class ConsumableGrant(val productId: String, val quantity: Int, val grantId: String)

/**
 * Gives the consumable to the user and returns `true` once it is SAVED. Return `false` (or throw) to refuse:
 * the purchase is then not consumed and is offered again at the next refresh (Play allows 3 days).
 */
fun interface ConsumableHandler {
    suspend fun grant(grant: ConsumableGrant): Boolean
}

/** Optional log sink. The library never passes a purchase token / order id to it. */
fun interface BillingLogger {
    fun log(level: LogLevel, message: String)
}

enum class LogLevel { DEBUG, INFO, WARN, ERROR }
