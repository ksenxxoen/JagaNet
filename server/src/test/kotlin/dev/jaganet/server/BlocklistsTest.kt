package dev.jaganet.server

import dev.jaganet.server.services.Blocklists
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlocklistsTest {
    private val primary = "# comment\n78.47.126.0/24\n203.0.113.7\n2001:db8::/32\n"
    private val secondary = "provider,cidr,region\nhetzner,95.216.0.0/16,fi\nakamai,2.16.0.0/13,\nbad,line\n"

    @Test fun `addresses are matched against both lists`() = harness {
        val lists = Blocklists(ctx.let {
            Ctx(it.cfg.copy(monitor = it.cfg.monitor.copy(blocklistPrimaryUrl = "primary", blocklistSecondaryUrl = "secondary")), it.db, it.drivers, it.mailer, it.now)
        }) { url -> if (url == "primary") primary else secondary }
        assertFalse(lists.loaded)
        assertTrue(runBlocking { lists.refresh() })
        assertEquals(listOf("78.47.126.0/24"), lists.check("78.47.126.200").primarySubnets)
        assertEquals(listOf("203.0.113.7"), lists.check("203.0.113.7").primarySubnets)
        assertFalse(lists.check("203.0.113.8").listed)
        assertEquals(listOf("hetzner"), lists.check("95.216.10.1").providers)
        assertEquals(listOf("akamai"), lists.check("2.23.1.1").providers)
        assertEquals(listOf("2001:db8::/32"), lists.check("2001:db8:1::5").primarySubnets)
        assertFalse(lists.check("151.243.177.167").listed)
        assertFalse(lists.check("not-an-ip").listed)
    }

    @Test fun `a failed download keeps the lists it had`() = harness {
        var fail = false
        val lists = Blocklists(Ctx(cfg.copy(monitor = cfg.monitor.copy(blocklistPrimaryUrl = "primary", blocklistSecondaryUrl = "")), ctx.db, ctx.drivers, ctx.mailer, ctx.now)) {
            if (fail) error("offline") else primary
        }
        assertTrue(runBlocking { lists.refresh() })
        fail = true
        assertFalse(runBlocking { lists.refresh() })
        assertTrue(lists.check("78.47.126.1").listed)
    }

    @Test fun `a wide subnet alone is a subnet-only hit, an exact address is an alarm`() = harness {
        val text = "10.0.0.0/22\n203.0.113.7\n198.51.100.0/24\n"
        fun lists(warnPrefix: Int) = Blocklists(Ctx(cfg.copy(monitor = cfg.monitor.copy(blocklistPrimaryUrl = "primary", blocklistSecondaryUrl = "", blocklistSubnetWarnPrefix = warnPrefix)), ctx.db, ctx.drivers, ctx.mailer, ctx.now)) { text }
        val l = lists(32)
        runBlocking { l.refresh() }
        assertTrue(l.check("10.0.1.5").primarySubnetOnly)
        assertEquals(listOf("10.0.0.0/22"), l.check("10.0.1.5").primarySubnets)
        assertFalse(l.check("203.0.113.7").primarySubnetOnly)
        assertEquals(listOf("203.0.113.7"), l.check("203.0.113.7").primaryExact)
        assertFalse(l.check("192.0.2.1").listed)
        val l24 = lists(24)
        runBlocking { l24.refresh() }
        assertEquals(listOf("198.51.100.0/24"), l24.check("198.51.100.9").primaryExact)
        assertTrue(l24.check("10.0.1.5").primarySubnetOnly)
    }
}
