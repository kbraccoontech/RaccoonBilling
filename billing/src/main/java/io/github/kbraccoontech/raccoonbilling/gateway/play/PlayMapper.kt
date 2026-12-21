package io.github.kbraccoontech.raccoonbilling.gateway.play

import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import io.github.kbraccoontech.raccoonbilling.gateway.RawOneTimeOffer
import io.github.kbraccoontech.raccoonbilling.gateway.RawProduct
import io.github.kbraccoontech.raccoonbilling.gateway.RawPurchase
import io.github.kbraccoontech.raccoonbilling.gateway.RawPurchaseState
import io.github.kbraccoontech.raccoonbilling.gateway.RawSubOffer
import io.github.kbraccoontech.raccoonbilling.model.BillingPeriod
import io.github.kbraccoontech.raccoonbilling.model.OneTimeOffer
import io.github.kbraccoontech.raccoonbilling.model.OneTimeOfferKind
import io.github.kbraccoontech.raccoonbilling.model.PricingPhase
import io.github.kbraccoontech.raccoonbilling.model.RecurrenceMode
import io.github.kbraccoontech.raccoonbilling.model.ReplacementMode
import com.android.billingclient.api.BillingClient.ProductType

/** Play types -> plain types. The only file (with PlayBillingGateway) that imports com.android.billingclient. */
internal object PlayMapper {

    fun purchase(p: Purchase) = RawPurchase(
        productIds = p.products,
        token = p.purchaseToken,
        orderId = p.orderId,
        state = when (p.purchaseState) {
            Purchase.PurchaseState.PURCHASED -> RawPurchaseState.PURCHASED
            Purchase.PurchaseState.PENDING -> RawPurchaseState.PENDING
            else -> RawPurchaseState.OTHER
        },
        isAcknowledged = p.isAcknowledged,
        isSuspended = p.isSuspended,
        quantity = p.quantity,
        isAutoRenewing = p.isAutoRenewing,
        purchaseTimeMillis = p.purchaseTime,
    )

    fun product(d: ProductDetails) = RawProduct(
        id = d.productId,
        isSubscription = d.productType == ProductType.SUBS,
        title = d.title,
        description = d.description,
        subscriptionOffers = d.subscriptionOfferDetails.orEmpty().map { o ->
            RawSubOffer(
                planId = o.basePlanId,
                offerId = o.offerId,
                token = o.offerToken,
                phases = o.pricingPhases.pricingPhaseList.map(::phase),
                tags = o.offerTags,
            )
        },
        oneTimeOffers = oneTimeOffers(d),
    )

    private fun phase(p: ProductDetails.PricingPhase) = PricingPhase(
        priceFormatted = p.formattedPrice,
        priceMicros = p.priceAmountMicros,
        currencyCode = p.priceCurrencyCode,
        period = BillingPeriod.parse(p.billingPeriod),
        billingCycleCount = p.billingCycleCount,
        recurrence = when (p.recurrenceMode) {
            ProductDetails.RecurrenceMode.INFINITE_RECURRING -> RecurrenceMode.INFINITE_RECURRING
            ProductDetails.RecurrenceMode.FINITE_RECURRING -> RecurrenceMode.FINITE_RECURRING
            else -> RecurrenceMode.NON_RECURRING
        },
    )

    /** A product can have several purchase options / offers (buy, rent, pre-order, discount). */
    private fun oneTimeOffers(d: ProductDetails): List<RawOneTimeOffer> {
        val list = d.oneTimePurchaseOfferDetailsList ?: d.oneTimePurchaseOfferDetails?.let { listOf(it) } ?: return emptyList()
        return list.mapNotNull { o ->
            val token = o.offerToken ?: return@mapNotNull null // an offer without a token cannot be bought
            val rental = o.rentalDetails
            val preorder = o.preorderDetails
            val discount = o.discountDisplayInfo
            val kind = when {
                rental != null -> OneTimeOfferKind.RENT
                preorder != null -> OneTimeOfferKind.PREORDER
                discount != null -> OneTimeOfferKind.DISCOUNT
                else -> OneTimeOfferKind.BUY
            }
            RawOneTimeOffer(
                token = token,
                offer = OneTimeOffer(
                    productId = d.productId,
                    offerId = o.offerId,
                    purchaseOptionId = o.purchaseOptionId,
                    kind = kind,
                    priceFormatted = o.formattedPrice,
                    priceMicros = o.priceAmountMicros,
                    currencyCode = o.priceCurrencyCode,
                    fullPriceMicros = o.fullPriceMicros,
                    percentageDiscount = discount?.percentageDiscount,
                    rentalPeriod = rental?.let { BillingPeriod.parse(it.rentalPeriod) },
                    preorderReleaseTimeMillis = preorder?.preorderReleaseTimeMillis,
                    validFromMillis = o.validTimeWindow?.startTimeMillis,
                    validUntilMillis = o.validTimeWindow?.endTimeMillis,
                    remainingQuantity = o.limitedQuantityInfo?.remainingQuantity,
                    tags = o.offerTags.orEmpty(),
                ),
            )
        }
    }

    fun replacementMode(mode: ReplacementMode): Int = when (mode) {
        ReplacementMode.WITH_TIME_PRORATION -> BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITH_TIME_PRORATION
        ReplacementMode.CHARGE_PRORATED_PRICE -> BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_PRORATED_PRICE
        ReplacementMode.WITHOUT_PRORATION -> BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.WITHOUT_PRORATION
        ReplacementMode.CHARGE_FULL_PRICE -> BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.CHARGE_FULL_PRICE
        ReplacementMode.DEFERRED -> BillingFlowParams.SubscriptionUpdateParams.ReplacementMode.DEFERRED
    }
}
