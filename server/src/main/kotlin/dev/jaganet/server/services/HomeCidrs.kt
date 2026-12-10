package dev.jaganet.server.services

import org.slf4j.LoggerFactory
import java.io.File
import java.math.BigInteger
import java.net.InetAddress

/**
 * The home region's addresses, from a text file of one CIDR per line (IPv4 and IPv6). A line
 * without a prefix is a single address. Blank lines and `#` comments are skipped. The file is
 * read again when its size or modification time changes. A missing file matches nothing.
 */
class HomeCidrs(private val file: File?) {
    private val log = LoggerFactory.getLogger("geo-files")
    private val lock = Any()
    @Volatile private var nets: List<Net> = emptyList()
    @Volatile private var seen: String? = null

    fun matches(ip: String?): Boolean {
        if (file == null || ip.isNullOrBlank()) return false
        reloadIfChanged()
        val addr = parseAddress(ip) ?: return false
        return nets.any { it.contains(addr) }
    }

    private fun reloadIfChanged() {
        val f = file ?: return
        val marker = marker(f)
        if (marker == seen) return
        synchronized(lock) {
            if (marker(f) == seen) return
            if (!f.isFile) {
                nets = emptyList()
                seen = marker(f)
                return
            }
            val text = f.readText(Charsets.UTF_8)
            var skipped = 0
            val parsed = ArrayList<Net>()
            for (line in text.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty() || t.startsWith("#")) continue
                val net = parseCidr(t)
                if (net == null) skipped++ else parsed.add(net)
            }
            nets = parsed
            seen = marker(f)
            if (skipped > 0) log.warn("home region list: {} lines skipped", skipped)
        }
    }

    private fun marker(f: File): String = if (f.isFile) "${f.lastModified()}:${f.length()}" else "missing"

    private class Net(val v6: Boolean, val base: BigInteger, val mask: BigInteger) {
        fun contains(addr: Addr): Boolean {
            val a = unwrap(addr)
            return a.v6 == v6 && a.value.and(mask) == base
        }
    }

    private data class Addr(val v6: Boolean, val value: BigInteger)

    companion object {
        /** A literal address, or null. Names are not resolved. An IPv4-mapped address is read as IPv4. */
        private fun parseAddress(raw: String): Addr? {
            var s = raw.trim().removePrefix("[").removeSuffix("]")
            val zone = s.indexOf('%')
            if (zone >= 0) s = s.substring(0, zone)
            if (s.startsWith("::ffff:") && '.' in s) s = s.removePrefix("::ffff:")
            if (s.isEmpty() || !(s.all { it.isDigit() || it == '.' } || ':' in s)) return null
            val bytes = runCatching { InetAddress.getByName(s).address }.getOrNull() ?: return null
            if ('.' in s && bytes.size != 4) return null
            if (':' in s && bytes.size != 16) return null
            return unwrap(Addr(bytes.size == 16, BigInteger(1, bytes)))
        }

        private fun unwrap(addr: Addr): Addr {
            if (!addr.v6) return addr
            if (addr.value.shiftRight(32) != BigInteger.valueOf(0xffff)) return addr
            return Addr(false, addr.value.and(BigInteger.valueOf(0xffffffffL)))
        }

        private fun parseCidr(cidr: String): Net? {
            val addrPart = cidr.substringBefore('/').trim()
            val bitsText = if ('/' in cidr) cidr.substringAfter('/').trim() else null
            val addr = parseAddress(addrPart) ?: return null
            val width = if (addr.v6) 128 else 32
            val bits = bitsText?.toIntOrNull() ?: width
            if (bits !in 0..width) return null
            val mask = if (bits == 0) BigInteger.ZERO
            else BigInteger.ONE.shiftLeft(width).subtract(BigInteger.ONE)
                .xor(BigInteger.ONE.shiftLeft(width - bits).subtract(BigInteger.ONE))
            return Net(addr.v6, addr.value.and(mask), mask)
        }
    }
}
