package io.github.kbraccoontech.raccoonbilling.model

/** How a pricing phase repeats (subscriptions). */
enum class RecurrenceMode { INFINITE_RECURRING, FINITE_RECURRING, NON_RECURRING }

/** One phase of a subscription offer: a free trial, an intro price, or the recurring price. */
data class PricingPhase(
    val priceFormatted: String,
    val priceMicros: Long,
    val currencyCode: String,
    val period: BillingPeriod,
    val billingCycleCount: Int,
    val recurrence: RecurrenceMode,
) {
    val isFree: Boolean get() = priceMicros == 0L
}

/**
 * One purchasable subscription offer. A base plan without offer has [offerId] == null.
 * Every price comes from Play Console: never hardcode one.
 */
data class SubscriptionOffer(
    val productId: String,
    val planId: String,
    val offerId: String?,
    val phases: List<PricingPhase>,
    val tags: List<String>,
) {
    /** The phase that repeats until the user cancels. */
    val recurringPhase: PricingPhase get() = phases.lastOrNull { it.recurrence == RecurrenceMode.INFINITE_RECURRING } ?: phases.last()
    val freeTrialPhase: PricingPhase? get() = phases.firstOrNull { it.isFree && it.recurrence != RecurrenceMode.INFINITE_RECURRING }
    val hasFreeTrial: Boolean get() = freeTrialPhase != null
    val freeTrialDays: Int get() = freeTrialPhase?.let { it.period.approximateDays * maxOf(1, it.billingCycleCount) } ?: 0

    /** A paid first phase before the recurring price (intro price). */
    val introPhase: PricingPhase? get() = phases.firstOrNull { !it.isFree && it.recurrence != RecurrenceMode.INFINITE_RECURRING }

    /** The exact request for this offer: the offer the user sees is the offer that is bought. */
    fun toRequest(
        replace: ReplaceSubscription? = null,
        obfuscatedAccountId: String? = null,
        isOfferPersonalized: Boolean = false,
    ) = PurchaseRequest.Subscription(productId, planId, offerId, replace, obfuscatedAccountId, isOfferPersonalized)

    /** Price of the recurring phase, per month, in micros: compare plans on the same scale. */
    val recurringPricePerMonthMicros: Long
        get() {
            val months = recurringPhase.period.approximateMonths
            return if (months <= 0.0) recurringPhase.priceMicros else (recurringPhase.priceMicros / months).toLong()
        }
}

enum class OneTimeOfferKind { BUY, RENT, PREORDER, DISCOUNT }

/** One purchase option / offer of a one-time product (buy, rent, pre-order, discount). */
data class OneTimeOffer(
    val productId: String,
    val offerId: String?,
    val purchaseOptionId: String?,
    val kind: OneTimeOfferKind,
    val priceFormatted: String,
    val priceMicros: Long,
    val currencyCode: String,
    /** Price before the discount, when Play gives it (discount offers). */
    val fullPriceMicros: Long?,
    val percentageDiscount: Int?,
    val rentalPeriod: BillingPeriod?,
    val preorderReleaseTimeMillis: Long?,
    val validFromMillis: Long?,
    val validUntilMillis: Long?,
    val remainingQuantity: Int?,
    val tags: List<String>,
)

/** A product as Play returned it, in plain Kotlin (no Play Billing types). */
data class ProductInfo(
    val productId: String,
    val kind: io.github.kbraccoontech.raccoonbilling.ProductKind,
    val title: String,
    val description: String,
    val subscriptionOffers: List<SubscriptionOffer>,
    val oneTimeOffers: List<OneTimeOffer>,
) {
    /** Base plan IDs Play returned for this product, found automatically (no need to be sent by the marketer). */
    val planIds: List<String> get() = subscriptionOffers.map { it.planId }.distinct()

    /** Offers of one base plan, trial first. */
    fun offersOfPlan(planId: String): List<SubscriptionOffer> =
        subscriptionOffers.filter { it.planId == planId }.sortedByDescending { it.hasFreeTrial }

    /**
     * Prefer-trial rule: an eligible offer with a free trial, else any other eligible intro
     * offer, else the plain base plan offer. Play already hides offers the user is not eligible for.
     * [planId] `null` = the product's only plan; a product with several plans needs the plan (`null` is returned).
     */
    fun preferredOffer(planId: String? = null): SubscriptionOffer? {
        val plan = planId ?: planIds.singleOrNull() ?: return null
        val offers = subscriptionOffers.filter { it.planId == plan }
        return offers.firstOrNull { it.offerId != null && it.hasFreeTrial }
            ?: offers.firstOrNull { it.offerId != null && it.introPhase != null }
            ?: offers.firstOrNull { it.offerId == null }
            ?: offers.firstOrNull()
    }
}

/** The product list the paywall shows. */
sealed interface ProductsState {
    data object Loading : ProductsState
    data class Ready(
        val products: List<ProductInfo>,
        /** Configured IDs Play did not return: usually a Console mismatch. */
        val unavailableIds: List<String>,
    ) : ProductsState {
        fun product(productId: String): ProductInfo? = products.firstOrNull { it.productId == productId }
    }

    data class Error(val error: BillingError) : ProductsState
}
