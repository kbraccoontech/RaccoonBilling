package io.github.kbraccoontech.raccoonbilling.store

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.kbraccoontech.raccoonbilling.spi.EntitlementStore
import io.github.kbraccoontech.raccoonbilling.spi.StoredEntitlement
import kotlinx.coroutines.flow.first

// One DataStore per file name per process (a second instance for the same file crashes): keep it top-level.
private val Context.easyBillingDataStore: DataStore<Preferences> by preferencesDataStore(name = "easy_billing")

/** Default store: a small Preferences DataStore, read on a background dispatcher by DataStore itself. */
internal class DataStoreEntitlementStore(context: Context) : EntitlementStore {
    private val dataStore = context.applicationContext.easyBillingDataStore

    override suspend fun load(): StoredEntitlement {
        val p = dataStore.data.first()
        return StoredEntitlement(
            isPremium = p[PREMIUM] ?: false,
            activeProductIds = p[ACTIVE].orEmpty(),
            lastSyncedAtMillis = p[SYNCED],
        )
    }

    override suspend fun save(entitlement: StoredEntitlement) {
        dataStore.edit {
            it[PREMIUM] = entitlement.isPremium
            it[ACTIVE] = entitlement.activeProductIds
            val synced = entitlement.lastSyncedAtMillis
            if (synced != null) it[SYNCED] = synced else it.remove(SYNCED)
        }
    }

    override suspend fun isConsumableGranted(grantId: String): Boolean = grantId in dataStore.data.first()[GRANTED].orEmpty()

    override suspend fun markConsumableGranted(grantId: String) {
        dataStore.edit { it[GRANTED] = it[GRANTED].orEmpty() + grantId }
    }

    override suspend fun clearConsumableGranted(grantId: String) {
        dataStore.edit { it[GRANTED] = it[GRANTED].orEmpty() - grantId }
    }

    private companion object {
        val PREMIUM = booleanPreferencesKey("is_premium")
        val ACTIVE = stringSetPreferencesKey("active_product_ids")
        val SYNCED = longPreferencesKey("last_synced_at")
        val GRANTED = stringSetPreferencesKey("granted_consumables")
    }
}
