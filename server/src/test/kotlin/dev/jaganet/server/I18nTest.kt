package dev.jaganet.server

import dev.jaganet.api.i18n.I18n
import dev.jaganet.api.i18n.Lang
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every product's texts: each `t("…")` / `tp(n, "…")` in the apps, the server and the website
 * has Russian and German, and the house style holds (no dashes of any kind, no "·" separators,
 * at most one colon per text).
 */
class I18nTest {
    private val root = File("..").canonicalFile

    /** Kotlin of the apps, the server and the shared code, and the web interface (web/src, .ts and .tsx). */
    private val sources: List<File> = (listOf("composeApp/src", "server/src/main", "shared/src/commonMain").flatMap { files(it, KOTLIN) } + files("web/src", WEB))
        .filterNot { "/i18n/strings/" in it.invariantSeparatorsPath }
        // The web interface's tests use made-up texts on purpose.
        .filterNot { f -> f.invariantSeparatorsPath.let { "/web/src/" in it && ("/__tests__/" in it || "/web/src/test/" in it) } }

    private fun files(dir: String, extensions: Set<String>) =
        File(root, dir).walk().filter { f -> f.isFile && f.extension in extensions }.toList()

    @Test fun `the web interface is scanned and the old one is gone`() {
        val web = sources.filter { "/web/src/" in it.invariantSeparatorsPath }
        assertTrue(web.any { it.extension == "tsx" } && web.any { it.extension == "ts" }, "web/src has no .ts/.tsx files to check")
        assertTrue(sources.all { it.extension in KOTLIN + WEB }, "only .kt, .ts and .tsx are scanned")
        // The old website's scripts (resources/web, removed in W-11, #128) must not come back: the texts live in web/src.
        // The server keeps one script, to-main.js (the preview addresses' redirect), and it has no texts.
        val serverJs = File(root, "server/src/main").walk().filter { it.isFile && it.extension == "js" }.toList()
        assertEquals(listOf("to-main.js"), serverJs.map { it.name }, "Scripts in server/src/main (the web interface lives in web/)")
        assertTrue(serverJs.none { keyCall.containsMatchIn(it.readText()) })
        // The key regex finds calls in TSX, including inside JSX braces.
        assertEquals(listOf("Sign in", "{n} day|{n} days"), keyCall.findAll("""<a>{t("Sign in")}</a>{tp(n, "{n} day|{n} days")}""").map { it.groupValues[1] }.toList())
        assertTrue(web.flatMap { keysIn(it) }.contains("Why this status"))
    }

    /** t("…"), tp(n, "…"), and server errors: notFound("…"), badRequest("…"), AppError(…, "…"), translate(…, "…"). */
    private val keyCall = Regex(
        """\b(?:t\(|tp\([^,()]+,\s*|notFound\(|badRequest\(|AppError\(\d+,\s*ErrorCode\.\w+,\s*|translate\([^,()]+(?:\([^)]*\))?,\s*|HealthCheck\("\w+",\s*[^",]+?,\s*)"((?:[^"\\]|\\.)*)"""",
    )

    private fun keysIn(f: File): List<String> = keyCall.findAll(f.readText())
        .map { it.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n") }.toList()

    @Test fun `topology texts have Russian and do not fall back to the English key`() {
        val dir = File(root, "web/src/features/status/topology")
        val keys = dir.walk().filter { it.extension in WEB }.flatMap { keysIn(it) }.distinct().toList()
        assertTrue(keys.isNotEmpty(), "topology sources have no texts")
        val known = I18n.all.associate { it.en to it.ru }
        val bad = keys.mapNotNull { key ->
            val ru = known[key]
            when {
                ru == null -> "$key has no Russian text"
                ru == key && key != "steal" -> "$key stays English"
                "short" in ru -> "$key still says short: $ru"
                else -> null
            }
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
        assertEquals("Точка входа", I18n.tr(Lang.RU, "Entry point"))
        assertEquals("46 польз.", I18n.tr(Lang.RU, "{n} users short", "n" to 46))
        assertEquals("20 Мбит/с", I18n.tr(Lang.RU, "{n} Mbit/s short", "n" to 20))
        assertEquals("Нажмите для деталей", I18n.tr(Lang.RU, "Click for details"))
        assertEquals("Свернуть детали", I18n.tr(Lang.RU, "Hide details"))
        assertEquals("Выходной сервер", I18n.tr(Lang.RU, "Exit server"))
        assertEquals("Таймлайн инцидентов за 24 часа", I18n.tr(Lang.RU, "Incident timeline for 24 hours"))
        assertEquals("Сейчас", I18n.tr(Lang.RU, "Now"))
        assertEquals("Показать список аварий (2)", I18n.tr(Lang.RU, "Show incident list ({n})", "n" to 2))
        assertEquals("Скрыть список аварий", I18n.tr(Lang.RU, "Hide incident list"))
    }

    @Test fun `every text in the code has Russian and German`() {
        val known = I18n.all.map { it.en }.toSet()
        val missing = sources.flatMap { f -> keysIn(f).filter { it !in known }.map { "${f.relativeTo(root)}: \"$it\"" } }.distinct()
        assertTrue(missing.isEmpty(), "Untranslated (add them to shared/.../i18n/strings):\n" + missing.joinToString("\n"))
        val templated = sources.flatMap { f -> keysIn(f).filter { '$' in it }.map { "${f.relativeTo(root)}: \"$it\"" } }
        assertTrue(templated.isEmpty(), "Use {placeholders}, not \$templates, inside t(): \n" + templated.joinToString("\n"))
    }

    @Test fun `translations are consistent`() {
        val dup = I18n.all.groupBy { it.en }.filter { (_, v) -> v.map { it.ru to it.de }.distinct().size > 1 }.keys
        assertTrue(dup.isEmpty(), "Same English text with different translations: $dup")
        val ph = Regex("""\{[a-zA-Z]+}""")
        for (s in I18n.all) {
            val want = ph.findAll(s.en).map { it.value }.toSet()
            assertEquals(want, ph.findAll(s.ru).map { it.value }.toSet(), "placeholders in RU of \"${s.en}\"")
            assertEquals(want, ph.findAll(s.de).map { it.value }.toSet(), "placeholders in DE of \"${s.en}\"")
            if ('|' in s.en) {
                assertEquals(3, s.ru.split('|').size, "Russian needs 3 plural forms: \"${s.en}\"")
                assertEquals(2, s.de.split('|').size, "German needs 2 plural forms: \"${s.en}\"")
            }
        }
    }

    @Test fun `house style has no long dashes, dot separators or several colons`() {
        val bad = I18n.all.flatMap { listOf(it.en, it.ru, it.de) }.filter { styleProblem(it) != null }.map { "\"$it\": ${styleProblem(it)}" }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
        // Hard-coded strings in the UI code too.
        val literal = Regex(""""((?:[^"\\]|\\.)*)"""")
        val inCode = sources.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                val code = line.substringBefore("//").trim()
                if (code.startsWith("*") || code.startsWith("/*")) return@mapIndexedNotNull null
                literal.findAll(code).map { it.groupValues[1] }.firstOrNull { it.any { c -> c in BANNED } }
                    ?.let { "${f.relativeTo(root)}:${i + 1}: \"$it\"" }
            }
        }
        assertTrue(inCode.isEmpty(), "Long dash or · in UI strings:\n" + inCode.joinToString("\n"))
    }

    @Test fun `Russian is the default`() = assertEquals(Lang.RU, Lang.DEFAULT)

    private companion object {
        const val BANNED = "—–·"
        val KOTLIN = setOf("kt")
        val WEB = setOf("ts", "tsx")
        fun styleProblem(s: String): String? = when {
            s.any { it in BANNED } -> "long dash or ·"
            " - " in s -> "a hyphen used as a dash"
            s.count { it == ':' } > 1 -> "more than one colon"
            else -> null
        }
    }
}
