package io.github.kbraccoontech.raccoonbilling.demo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kbraccoontech.raccoonbilling.RaccoonBilling
import io.github.kbraccoontech.raccoonbilling.model.ProductInfo
import io.github.kbraccoontech.raccoonbilling.model.ProductsState
import io.github.kbraccoontech.raccoonbilling.model.PurchaseResult
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MaterialTheme { Paywall() } }
    }
}

/** A minimal paywall: every price and period is read from Play, nothing is hardcoded. */
@Composable
private fun Paywall() {
    val scope = rememberCoroutineScope()
    val products by RaccoonBilling.products.collectAsStateWithLifecycle()
    val entitlement by RaccoonBilling.entitlement.collectAsStateWithLifecycle()
    val connection by RaccoonBilling.connection.collectAsStateWithLifecycle()
    var message by remember { mutableStateOf("") }

    Column(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Connection: $connection")
        Text(
            when {
                !entitlement.isLoaded -> "Premium: checking..."
                entitlement.isPremium -> "Premium: ON  ${entitlement.activeProductIds}"
                else -> "Premium: OFF"
            },
        )
        if (message.isNotEmpty()) Text(message)

        when (val state = products) {
            ProductsState.Loading -> Text("Loading products...")
            is ProductsState.Error -> {
                Text("Could not load products: ${state.error}")
                Button(onClick = { scope.launch { RaccoonBilling.refreshProducts() } }) { Text("Try again") }
            }
            is ProductsState.Ready -> {
                if (state.unavailableIds.isNotEmpty()) Text("Not found in Play: ${state.unavailableIds}")
                state.products.forEach { product ->
                    ProductRow(product) { request ->
                        scope.launch {
                            val result = RaccoonBilling.purchase(request)
                            message = when {
                                RaccoonBilling.isSilent(result) -> ""
                                result is PurchaseResult.Pending -> "Complete your payment, premium unlocks when it is paid."
                                else -> result.toString()
                            }
                        }
                    }
                }
            }
        }
        Button(
            onClick = { scope.launch { message = "Restore: ${RaccoonBilling.restore()}" } },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Restore purchases") }
    }
}

@Composable
private fun ProductRow(product: ProductInfo, onBuy: (io.github.kbraccoontech.raccoonbilling.model.PurchaseRequest) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(product.title)
        val offer = product.preferredOffer() // the plan is found automatically; trial first
        if (offer != null) {
            val recurring = offer.recurringPhase
            val trial = if (offer.hasFreeTrial) "${offer.freeTrialDays}-day free trial, then " else ""
            Button(onClick = { onBuy(offer.toRequest()) }, modifier = Modifier.fillMaxWidth()) {
                Text("${if (offer.hasFreeTrial) "Start Free Trial" else "Subscribe"}: $trial${recurring.priceFormatted} / ${recurring.period}")
            }
        }
        product.oneTimeOffers.firstOrNull()?.let { one ->
            Button(
                onClick = { onBuy(io.github.kbraccoontech.raccoonbilling.model.PurchaseRequest.OneTime(product.productId, one.offerId, one.purchaseOptionId)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Buy: ${one.priceFormatted}") }
        }
    }
}
