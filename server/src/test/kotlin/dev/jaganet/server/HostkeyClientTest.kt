package dev.jaganet.server

import dev.jaganet.server.services.HostkeyClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostkeyClientTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun obj(s: String) = json.parseToJsonElement(s).jsonObject

    @Test fun `parses hosting fields and every address of a server`() {
        val show = obj(
            """{"result":"OK","server_data":{"status":"rent","limit_traffic":3,"limit_bands":1000,
               "trafficPeriodOut":1.2,"trafficPeriodIn":0.3,"datePeriod":"2027-01-26 00:00:00",
               "IsShape":1,"due_date":"2027-01-26","days_left":31,"suspend_reason_server":""},
               "location":{"dc_location":"DC1"},
               "IP":[{"IP":"203.0.113.10","main_ip":1},{"IP":"203.0.113.11","main_ip":0}],
               "shape":{"active":false,"speed_mbps":null}}""",
        )
        val billing = obj(
            """{"billing_status":"Active","billing_cycle":"Monthly","billing_reccuring":"10.00",
               "currencysuffix":"EUR","next_due_date":"2027-01-26","days_left":31,"suspend_reason":""}""",
        )
        val info = HostkeyClient.hostingOf(show, billing, "5.00", Instant.parse("2026-12-26T12:00:00Z"))
        assertEquals("DC1", info.location)
        val regional = HostkeyClient.hostingOf(
            obj("""{"location":{"country":"Region A","region":"Zone 2"},"server_data":{"limit_traffic":3,"trafficPeriodOut":0}}"""),
            null, null, Instant.parse("2026-12-26T12:00:00Z"),
        )
        assertEquals("Region A", regional.location)
        assertEquals("2027-01-26", info.dueDate)
        assertEquals(31, info.daysRemaining)
        assertEquals(0.0012, info.trafficUsedTb!!, 0.0000001)
        assertEquals(3.0, info.trafficLimitTb)
        assertEquals("2027-01-26", info.trafficReset)
        assertFalse(info.overQuota)
        assertEquals(1000, info.portMbps)
        assertEquals(false, info.shaperActive)
        assertEquals("Active", info.rentalStatus)
        assertEquals("10.00 EUR", info.monthlyTariff)
        assertEquals(listOf("203.0.113.10", "203.0.113.11"), HostkeyClient.ipsOf(show))
        val nested = obj("""{"server_data":{"IP":"203.0.113.30","additional_ips":["203.0.113.31"],"ip_list":[{"ip":"203.0.113.32"}]}}""")
        assertEquals(listOf("203.0.113.30", "203.0.113.31", "203.0.113.32"), HostkeyClient.ipsOf(nested))
    }

    @Test fun `zero outgoing traffic still reports the plan quota`() {
        val show = obj("""{"server_data":{"status":"rent","limit_traffic":3,"trafficPeriodIn":1.4,"trafficPeriodOut":0}}""")
        val info = HostkeyClient.hostingOf(show, null, null, Instant.parse("2026-12-26T12:00:00Z"))
        assertEquals(0.0, info.trafficUsedTb)
        assertEquals(3.0, info.trafficLimitTb)
        assertFalse(info.overQuota)
    }

    @Test fun `quota uses outgoing traffic, not incoming plus outgoing`() {
        val show = obj(
            """{"server_data":{"status":"rent","limit_traffic":3,"trafficPeriodIn":6450,"trafficPeriodOut":6792.95}}""",
        )
        val info = HostkeyClient.hostingOf(show, null, null, Instant.parse("2026-12-26T12:00:00Z"))
        assertEquals(6.79295, info.trafficUsedTb!!, 0.0000001)
        assertEquals(3.0, info.trafficLimitTb)
        assertTrue(info.overQuota)
        val smaller = HostkeyClient.hostingOf(
            obj("""{"server_data":{"limit_traffic":3,"trafficPeriodOutBilling":825.87}}"""),
            null, null, Instant.parse("2026-12-26T12:00:00Z"),
        )
        assertEquals(0.82587, smaller.trafficUsedTb!!, 0.0000001)
        val limitGb = HostkeyClient.hostingOf(
            obj("""{"server_data":{"limit_traffic":3000,"trafficPeriodOut":0}}"""),
            null, null, Instant.parse("2026-12-26T12:00:00Z"),
        )
        assertEquals(3.0, limitGb.trafficLimitTb)
    }

    @Test fun `hourly billing keeps the rate and the account credit`() {
        val show = obj("""{"server_data":{"status":"rent","limit_traffic":3},"IP":[{"IP":"203.0.113.20"}]}""")
        val billing = obj("""{"billing_status":"Suspended","billing_cycle":"Hourly","billing_reccuring":"0.02","currencysuffix":"EUR","suspend_reason":"unpaid"}""")
        val info = HostkeyClient.hostingOf(show, billing, "12.50", Instant.parse("2026-12-26T12:00:00Z"))
        assertEquals("0.02 EUR", info.hourlyRate)
        assertEquals("12.50", info.credit)
        assertEquals("unpaid", info.suspendReason)
        assertEquals("Suspended", info.rentalStatus)
    }

    @Test fun `list answers with ids or objects`() {
        assertEquals(listOf(1, 2), HostkeyClient.serverIds(obj("""{"servers":[1,2]}""")))
        assertEquals(listOf(9), HostkeyClient.serverIds(obj("""{"servers":[{"id":9}]}""")))
    }

    @Test fun `unset key skips the hoster`() = harness {
        assertTrue(services.hostkey.byIp().isEmpty())
        assertFalse(services.hostkey.enabled)
    }

    @Test fun `caches inventory and matches additional addresses`() = harness(mapOf("HOSTKEY_API_KEY" to "k", "HOSTKEY_CACHE_SECONDS" to "90")) {
        var calls = 0
        val order = mutableListOf<String>()
        val client = HostkeyClient(ctx) { path, form ->
            calls++
            form["action"]?.let { order += it }
            when (form["action"]) {
                "login" -> obj("""{"result":{"token":"t","token_expire":2000000000}}""")
                "update_servers" -> obj("""{"result":"OK"}""")
                "list" -> obj("""{"servers":[7]}""")
                "show" -> obj("""{"server_data":{"status":"rent","limit_traffic":3,"limit_bands":1000,"due_date":"2027-01-26","days_left":10,"trafficPeriodIn":0,"trafficPeriodOut":0},"location":{"dc_location":"DC1"},"IP":[{"IP":"203.0.113.10"},{"IP":"203.0.113.11"}],"shape":{"active":true}}""")
                "get_billing_data" -> obj("""{"billing_status":"Active","billing_cycle":"Monthly","billing_reccuring":"9","currencysuffix":"EUR","next_due_date":"2027-01-26","days_left":10}""")
                "get_client" -> obj("""{"credit":"1.00"}""")
                else -> JsonObject(emptyMap())
            }
        }
        val first = client.byIp()
        assertTrue(order.indexOf("update_servers") in 0 until order.indexOf("list"), order.joinToString())
        assertEquals("DC1", first.getValue("203.0.113.11").location)
        assertEquals(true, first.getValue("203.0.113.10").shaperActive)
        val n = calls
        client.byIp()
        assertEquals(n, calls, "the second read stays in memory")
    }

    @Test fun `a partial hoster refresh keeps previously known servers`() = harness(mapOf("HOSTKEY_API_KEY" to "k", "HOSTKEY_CACHE_SECONDS" to "60")) {
        var listBody = """{"servers":[7,8]}"""
        val client = HostkeyClient(ctx) { _, form ->
            when (form["action"]) {
                "login" -> obj("""{"result":{"token":"t","token_expire":2000000000}}""")
                "update_servers" -> obj("""{"result":"OK"}""")
                "list" -> obj(listBody)
                "show" -> {
                    val id = form["id"]
                    val ip = if (id == "8") "203.0.113.18" else "203.0.113.17"
                    obj("""{"server_data":{"status":"rent","limit_traffic":3,"hostname":"exit-$id","due_date":"2027-01-26","days_left":10,"trafficPeriodOut":0},"location":{"dc_location":"DC1"},"IP":[{"IP":"$ip"}]}""")
                }
                "get_billing_data" -> obj("""{"billing_status":"Active","billing_cycle":"Monthly","billing_reccuring":"9","currencysuffix":"EUR","next_due_date":"2027-01-26","days_left":10}""")
                "get_client" -> obj("""{"credit":"1.00"}""")
                else -> JsonObject(emptyMap())
            }
        }
        val first = client.byIp()
        assertEquals(3.0, first.getValue("203.0.113.17").trafficLimitTb)
        assertEquals(3.0, first.getValue("203.0.113.18").trafficLimitTb)
        clock = clock.plusSeconds(61)
        listBody = """{"servers":[7]}"""
        client.byIp()
        client.awaitRefresh()
        val partial = client.byIp()
        assertEquals(3.0, partial.getValue("203.0.113.17").trafficLimitTb)
        assertEquals(3.0, partial.getValue("203.0.113.18").trafficLimitTb)
        clock = clock.plusSeconds(61 * 60)
        client.byIp()
        client.awaitRefresh()
        val expired = client.byIp()
        assertEquals(3.0, expired.getValue("203.0.113.17").trafficLimitTb)
        assertTrue("203.0.113.18" !in expired)
    }

    @Test fun `expired hoster cache returns stale inventory without waiting for a slow refresh`() = harness(mapOf("HOSTKEY_API_KEY" to "k", "HOSTKEY_CACHE_SECONDS" to "60")) {
        var listBody = """{"servers":[7]}"""
        var slow = false
        val client = HostkeyClient(ctx) { _, form ->
            if (slow && form["action"] == "list") kotlinx.coroutines.delay(4_000)
            when (form["action"]) {
                "login" -> obj("""{"result":{"token":"t","token_expire":2000000000}}""")
                "update_servers" -> obj("""{"result":"OK"}""")
                "list" -> obj(listBody)
                "show" -> {
                    val id = form["id"]
                    val ip = if (id == "8") "203.0.113.28" else "203.0.113.27"
                    obj("""{"server_data":{"status":"rent","limit_traffic":3,"hostname":"exit-$id","due_date":"2027-01-26","days_left":10,"trafficPeriodOut":0},"location":{"dc_location":"DC1"},"IP":[{"IP":"$ip"}]}""")
                }
                "get_billing_data" -> obj("""{"billing_status":"Active","billing_cycle":"Monthly","billing_reccuring":"9","currencysuffix":"EUR","next_due_date":"2027-01-26","days_left":10}""")
                "get_client" -> obj("""{"credit":"1.00"}""")
                else -> JsonObject(emptyMap())
            }
        }
        val first = client.byIp()
        assertEquals(3.0, first.getValue("203.0.113.27").trafficLimitTb)
        clock = clock.plusSeconds(61)
        listBody = """{"servers":[7,8]}"""
        slow = true
        val started = System.nanoTime()
        val stale = client.byIp()
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(waitedMs < 1_000, "stale cache returned in ${waitedMs}ms")
        assertEquals(3.0, stale.getValue("203.0.113.27").trafficLimitTb)
        assertTrue("203.0.113.28" !in stale)
        client.awaitRefresh()
        val fresh = client.byIp()
        assertEquals(3.0, fresh.getValue("203.0.113.28").trafficLimitTb)
    }
}
