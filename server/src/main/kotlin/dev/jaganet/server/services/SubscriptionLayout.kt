package dev.jaganet.server.services

import dev.jaganet.api.Entitlement
import dev.jaganet.api.PlanId
import dev.jaganet.api.Vless
import dev.jaganet.api.i18n.I18n
import dev.jaganet.api.i18n.Lang
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * How the subscription list is presented in Happ, v2RayTun and in the profiles (sing-box, Clash):
 * "Fastest" and a balancing entry get a leading check mark, then the other listed locations when
 * there is no entry, then the plan, remaining-days and Telegram info rows.
 *
 * When a balancing entry is listed, the other locations stay off the subscription: they used to
 * sit under a reserve divider. Placeholders are valid entries the apps can list, but they do not
 * carry a user's UUID or Reality keys, they point at 127.0.0.1:1, and they are left out of
 * urltest / leastPing so they cannot become the "Fastest" pick.
 */
object SubscriptionLayout {
    const val TELEGRAM_TEXT = "Наш ТГ @boop_vpn"
    /** Leading speech-balloon so Happ draws a chat icon instead of a globe; the text itself is unchanged. */
    const val TELEGRAM = "💬 $TELEGRAM_TEXT"
    const val PLAN_ICON = "💎"
    const val DAYS_ICON = "⏳"
    const val DUMMY_HOST = "127.0.0.1"
    const val DUMMY_PORT = 1
    const val DUMMY_UUID = "00000000-0000-0000-0000-000000000000"

    /** Info rows that do not depend on the account: the Telegram contact. */
    val STATIC_PLACEHOLDERS = listOf(TELEGRAM)

    const val HIGHLIGHT = "✅"

    /** The urltest / leastPing group: a leading check mark, then the translated "Fastest". */
    fun autoName(lang: Lang) = prefix(I18n.tr(lang, "Fastest"))

    /** A balancing entry's name in the subscription, with a leading check mark unless it already has one. */
    fun entryName(name: String): String = prefix(name)

    private fun prefix(name: String): String =
        if (name.startsWith(HIGHLIGHT)) name else "$HIGHLIGHT $name"

    /**
     * Locations the subscription lists. A balancing entry hides the other locations, which used
     * to appear under the reserve divider. Without an entry every listed location stays.
     */
    fun listed(locations: List<VlessLocation>): List<VlessLocation> {
        val entries = locations.filter { it.entry }
        return if (entries.isNotEmpty()) entries else locations
    }

    /** Plan and remaining-days rows, then the Telegram contact. */
    fun placeholders(entitlement: Entitlement, now: Instant, lang: Lang = Lang.DEFAULT): List<String> =
        infoRows(entitlement, now, lang) + STATIC_PLACEHOLDERS

    /** The account rows shown in the subscription list. */
    fun infoRows(entitlement: Entitlement, now: Instant, lang: Lang = Lang.DEFAULT): List<String> =
        listOf(planRow(entitlement, lang), daysRow(entitlement, now, lang))

    fun planRow(entitlement: Entitlement, lang: Lang = Lang.DEFAULT): String =
        "$PLAN_ICON " + I18n.tr(lang, "Plan: {plan}", "plan" to planName(entitlement, lang))

    fun daysRow(entitlement: Entitlement, now: Instant, lang: Lang = Lang.DEFAULT): String =
        "$DAYS_ICON " + daysText(entitlement, now, lang)

    internal fun planName(entitlement: Entitlement, lang: Lang): String = when {
        entitlement.plan == PlanId.FREE && entitlement.expiresAt != null -> I18n.tr(lang, "Trial")
        entitlement.plan == PlanId.FREE -> I18n.tr(lang, "Free plan")
        else -> entitlement.tariffName ?: I18n.tr(lang, "Pro")
    }

    internal fun daysText(entitlement: Entitlement, now: Instant, lang: Lang): String {
        if (entitlement.freeEnded) return I18n.tr(lang, "Subscription has ended")
        val expires = entitlement.expiresAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: return I18n.tr(lang, "No end date")
        if (expires <= now) return I18n.tr(lang, "Subscription has ended")
        val hours = ChronoUnit.HOURS.between(now, expires)
        val days = if (hours <= 0) 1 else ((hours + 23) / 24).toInt()
        return I18n.plural(lang, days.toLong(), "{n} day left|{n} days left")
    }

    /** One row of the subscription after the auto group, in the order the apps show it. */
    sealed class Item {
        data class Location(val uuid: String, val name: String, val variant: Vless.Variant) : Item()
        data class Placeholder(val name: String) : Item()
    }

    /**
     * Listed locations first, then the info rows. Empty when there are no locations (the key is off).
     */
    fun items(
        locations: List<VlessLocation>,
        lang: Lang = Lang.DEFAULT,
        info: List<String> = STATIC_PLACEHOLDERS,
    ): List<Item> {
        if (locations.isEmpty()) return emptyList()
        fun variants(list: List<VlessLocation>) = list.flatMap { l ->
            l.named(lang).map { (v, n) -> Item.Location(l.params.uuid, n, v) }
        }
        return variants(listed(locations)) + info.map { Item.Placeholder(it) }
    }

    /** A share link for a placeholder: valid enough to list, no user UUID, no Reality keys, no route. */
    fun dummyLink(name: String): String = buildString {
        append("vless://").append(DUMMY_UUID).append('@').append(DUMMY_HOST).append(':').append(DUMMY_PORT)
        append("?encryption=none&security=none&type=tcp")
        append('#').append(Vless.encode(name))
    }

    /** The base64 list's links, including placeholders, in display order. */
    fun links(
        locations: List<VlessLocation>,
        lang: Lang = Lang.DEFAULT,
        info: List<String> = STATIC_PLACEHOLDERS,
    ): List<String> =
        items(locations, lang, info).map {
            when (it) {
                is Item.Location -> Vless.link(it.uuid, it.variant, it.name)
                is Item.Placeholder -> dummyLink(it.name)
            }
        }

    fun isPlaceholderName(name: String, info: List<String> = STATIC_PLACEHOLDERS) = name in info

    fun isDummyHost(host: String) = host == DUMMY_HOST
}
