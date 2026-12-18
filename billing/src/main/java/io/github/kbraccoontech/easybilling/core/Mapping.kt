package io.github.kbraccoontech.easybilling.core

import io.github.kbraccoontech.easybilling.BillingProduct
import io.github.kbraccoontech.easybilling.gateway.Code
import io.github.kbraccoontech.easybilling.gateway.RawProduct
import io.github.kbraccoontech.easybilling.model.BillingError
import io.github.kbraccoontech.easybilling.model.ProductInfo
import java.security.MessageDigest

/** Response code -> app-facing error. One table, mirrors. */
internal fun Code.toError(productId: String? = null): BillingError = when (this) {
    Code.BILLING_UNAVAILABLE -> BillingError.BillingUnavailable
    Code.ITEM_UNAVAILABLE -> BillingError.ProductUnavailable(productId)
    Code.NOT_READY -> BillingError.NotReady
    Code.SERVICE_DISCONNECTED, Code.SERVICE_UNAVAILABLE, Code.NETWORK_ERROR, Code.SERVICE_TIMEOUT, Code.ERROR -> BillingError.Network
    Code.DEVELOPER_ERROR, Code.FEATURE_NOT_SUPPORTED -> BillingError.Developer(name)
    else -> BillingError.Unknown(raw)
}

internal fun RawProduct.toPublic(config: BillingProduct): ProductInfo = ProductInfo(
    productId = id,
    kind = config.kind,
    title = title,
    description = description,
    subscriptionOffers = subscriptionOffers.map {
        io.github.kbraccoontech.easybilling.model.SubscriptionOffer(id, it.planId, it.offerId, it.phases, it.tags)
    },
    oneTimeOffers = oneTimeOffers.map { it.offer },
)

/** A stable id for one purchase that is safe to log / store (the token itself is secret). */
internal fun grantIdOf(purchaseToken: String): String =
    MessageDigest.getInstance("SHA-256").digest(purchaseToken.toByteArray()).joinToString("") { "%02x".format(it) }
