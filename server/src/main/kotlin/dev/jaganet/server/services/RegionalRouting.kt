package dev.jaganet.server.services

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Regional direct routing for the clients' split routing (flag `VLESS_SUB_REGIONAL_DIRECT`, off
 * by default). The lists themselves are not in git: production supplies a JSON file through
 * `REGIONAL_ROUTING_FILE`. When the variable is unset or the file is missing, routing is a no-op.
 *
 * Names are domain suffixes (Xray's `domain:` rules: the name and all its subdomains). The same
 * lists feed every format: Xray configs, the Happ and v2RayTun `routing` headers, sing-box and Clash.
 * The owner can still extend them without a release: `VLESS_SUB_REGIONAL_DIRECT_EXTRA` and
 * `VLESS_SUB_REGIONAL_PROXY_EXTRA`.
 */
@Serializable
data class RegionalProfile(
    /** Optional GeoIP country code (`zz`) or a full `geoip:zz` tag. */
    val geoip: String? = null,
    /** Optional TLD / zone list (`example`). */
    val tlds: List<String> = emptyList(),
    /** Domain suffixes that go direct. */
    val direct: List<String> = emptyList(),
    /** Domain suffixes forced through the tunnel; they win over every direct rule. */
    val proxied: List<String> = emptyList(),
) {
    val empty get() = geoip.isNullOrBlank() && tlds.isEmpty() && direct.isEmpty() && proxied.isEmpty()
}

object RegionalRouting {
    private val json = Json { ignoreUnknownKeys = true }
    private val NAME = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*$")
    private val GEOIP = Regex("^(geoip:)?[a-z]{2}$")

    /** A domain suffix from a list, trimmed and lowercase; fails on anything that is not a plain name. */
    fun parseName(raw: String, key: String): String {
        val n = raw.trim().lowercase().removePrefix("domain:").trimEnd('.')
        require(NAME.matches(n) && n.length <= 253) { "$key: \"$raw\" is not a domain name" }
        return n
    }

    fun parseGeoip(raw: String?, key: String = "geoip"): String? {
        val v = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        require(GEOIP.matches(v)) { "$key: \"$raw\" is not a GeoIP country code" }
        return if (v.startsWith("geoip:")) v else "geoip:$v"
    }

    /** Loads [path]; missing, blank or unreadable files yield an empty profile. */
    fun load(path: String?): RegionalProfile {
        val p = path?.trim()?.takeIf { it.isNotEmpty() } ?: return RegionalProfile()
        val file = File(p)
        if (!file.isFile) return RegionalProfile()
        val parsed = json.decodeFromString(RegionalProfile.serializer(), file.readText())
        return RegionalProfile(
            geoip = parseGeoip(parsed.geoip, p),
            tlds = parsed.tlds.map { parseName(it, p) },
            direct = parsed.direct.map { parseName(it, p) },
            proxied = parsed.proxied.map { parseName(it, p) },
        )
    }

    fun geoip(o: SubscriptionOptions): String? = o.regional.geoip

    fun geoipCode(o: SubscriptionOptions): String? = geoip(o)?.removePrefix("geoip:")?.uppercase()

    /** Domains that go direct: zones, the file's direct list, then the owner's own; none of the [proxied] ones. */
    fun direct(o: SubscriptionOptions): List<String> =
        (o.regional.tlds + o.regional.direct + o.regionalDirectExtra).distinct().filter { it !in proxied(o) }

    /** Domains forced through the tunnel. */
    fun proxied(o: SubscriptionOptions): List<String> = (o.regional.proxied + o.regionalProxyExtra).distinct()

    fun active(o: SubscriptionOptions): Boolean = o.regionalDirect && !o.regional.empty
}
