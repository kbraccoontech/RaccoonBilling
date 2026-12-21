package io.github.kbraccoontech.raccoonbilling

import io.github.kbraccoontech.raccoonbilling.model.BillingPeriod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ModelTest {

    @Test fun `billing period parses Play values and ignores garbage`() {
        assertEquals(BillingPeriod(weeks = 1), BillingPeriod.parse("P1W"))
        assertEquals(BillingPeriod(months = 1), BillingPeriod.parse("P1M"))
        assertEquals(BillingPeriod(years = 1), BillingPeriod.parse("P1Y"))
        assertEquals(BillingPeriod(days = 3), BillingPeriod.parse("P3D"))
        assertEquals(BillingPeriod(years = 1, months = 6), BillingPeriod.parse("P1Y6M"))
        assertTrue(BillingPeriod.parse(null).isZero)
        assertTrue(BillingPeriod.parse("garbage").isZero)
        assertEquals(7, BillingPeriod.parse("P1W").approximateDays)
    }

    @Test fun `product id rules follow Play Console`() {
        assertTrue(ProductIdRules.isValidProductId("basic_product_weekly"))
        assertTrue(ProductIdRules.isValidProductId("com.example.app"))
        assertFalse(ProductIdRules.isValidProductId("Basic"))
        assertFalse(ProductIdRules.isValidProductId("_start"))
        assertFalse(ProductIdRules.isValidProductId("has space"))
        assertFalse(ProductIdRules.isValidProductId("a".repeat(41)))
        assertTrue(ProductIdRules.isValidPlanId("basic-plan-weekly"))
        assertFalse(ProductIdRules.isValidPlanId("a".repeat(64)))
        assertFalse(ProductIdRules.isValidPlanId("UPPER"))
    }

    @Test fun `config rejects mistakes at init instead of at purchase time`() {
        assertThrows(IllegalArgumentException::class.java) { BillingConfig(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) {
            BillingConfig(listOf(BillingProduct("a", ProductKind.ONE_TIME), BillingProduct("a", ProductKind.SUBSCRIPTION)))
        }
        assertThrows(IllegalArgumentException::class.java) { BillingConfig(listOf(BillingProduct("coins", ProductKind.CONSUMABLE))) }
        assertThrows(IllegalArgumentException::class.java) { BillingProduct("coins", ProductKind.CONSUMABLE, grantsPremium = true) }
        assertThrows(IllegalArgumentException::class.java) { BillingProduct("Bad Id", ProductKind.ONE_TIME) }
    }

    /**: only the gateway.play package may touch com.android.billingclient. */
    @Test fun `no Play Billing import outside the gateway play package`() {
        val root = File("src/main/java")
        assertTrue("run from the module dir", root.exists())
        val offenders = root.walkTopDown()
            .filter { it.extension == "kt" && !it.path.replace('\\', '/').contains("/gateway/play/") }
            .filter { f -> f.readLines().any { it.trimStart().startsWith("import com.android.billingclient") } }
            .map { it.name }.toList()
        assertEquals(emptyList<String>(), offenders)
    }

    /** The library must never own a thread or block the caller: no Thread, runBlocking, executor or sleep. */
    @Test fun `no blocking calls and no own threads anywhere`() {
        val banned = listOf("runBlocking", "Thread(", "Thread.sleep", "Executors.", "HandlerThread", "GlobalScope")
        val root = File("src/main/java")
        val hits = root.walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            f.readLines()
                .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
                .filter { line -> banned.any { line.contains(it) } }
                .map { "${f.name}: ${it.trim()}" }
        }.toList()
        assertEquals(emptyList<String>(), hits)
    }

    /** Logs go through BillingLog only; a library never shows a Toast. */
    @Test fun `no Toast and no raw Log calls outside BillingLog`() {
        val root = File("src/main/java")
        val hits = root.walkTopDown().filter { it.extension == "kt" && it.name != "BillingLog.kt" }.flatMap { f ->
            f.readLines()
                .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/*") }
                .filter { it.contains("Toast") || Regex("""\bLog\.[dieqw]\(""").containsMatchIn(it) || it.contains("println(") }
                .map { "${f.name}: ${it.trim()}" }
        }.toList()
        assertEquals(emptyList<String>(), hits)
    }
}
