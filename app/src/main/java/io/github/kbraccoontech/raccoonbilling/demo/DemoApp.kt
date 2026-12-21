package io.github.kbraccoontech.raccoonbilling.demo

import android.app.Application
import android.content.pm.ApplicationInfo
import io.github.kbraccoontech.raccoonbilling.BillingConfig
import io.github.kbraccoontech.raccoonbilling.BillingProduct
import io.github.kbraccoontech.raccoonbilling.ProductKind
import io.github.kbraccoontech.raccoonbilling.RaccoonBilling

class DemoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Only product IDs ("billing keys") are needed: base plan IDs are read from Play automatically.
        // Replace these with the IDs created in Play Console.
        RaccoonBilling.init(
            this,
            BillingConfig(
                products = listOf(
                    BillingProduct("basic_product_weekly", ProductKind.SUBSCRIPTION),
                    BillingProduct("basic_product_monthly", ProductKind.SUBSCRIPTION),
                    BillingProduct("basic_product_yearly", ProductKind.SUBSCRIPTION),
                    BillingProduct("basic_product_lifetime", ProductKind.ONE_TIME),
                ),
                logToLogcat = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
                // onBeforePurchaseSheet = { yourAds.suppressNextAppOpen() }  // when the app also shows App Open ads
            ),
        )
    }
}
