package dev.jaganet.server.telegram

import dev.jaganet.server.Ctx
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * The bot's pictures (issue #160): a banner per screen and the welcome animation, from
 * resources/telegram/banners. Each file goes to Telegram once; Telegram's file_id is kept in the
 * database (telegram_media, key: name and a hash of the bytes) and later messages carry only that id.
 * A missing file means the screen is text only: no error, no upload.
 */
class BotMedia(private val ctx: Ctx, private val load: (String) -> ByteArray? = ::resource) {
    private val log = LoggerFactory.getLogger("telegram")

    enum class Kind(val method: String, val field: String, val mediaType: String, val contentType: String) {
        PHOTO("sendPhoto", "photo", "photo", "image/jpeg"),
        ANIMATION("sendAnimation", "animation", "animation", "video/mp4"),
    }

    class Asset(val name: String, val kind: Kind, val bytes: ByteArray, val hash: String) {
        fun upload(field: String = kind.field) = Upload(field, name, kind.contentType, bytes)
    }

    /** An asset to send: by [fileId] when Telegram already has it, else as an upload. */
    class Ref(val asset: Asset, val fileId: String?)

    private val assets = ConcurrentHashMap<String, Asset>()
    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val ids = ConcurrentHashMap<String, String>()
    @Volatile private var loaded = false

    private fun asset(name: String): Asset? {
        assets[name]?.let { return it }
        if (name in missing) return null
        val bytes = runCatching { load(name) }.getOrNull()
        if (bytes == null || bytes.isEmpty()) { missing += name; return null }
        val kind = if (name.endsWith(".mp4")) Kind.ANIMATION else Kind.PHOTO
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
        return Asset(name, kind, bytes, hash).also { assets[name] = it }
    }

    private fun key(a: Asset) = "${a.name}:${a.hash}"

    /** [name] ready to send, or null when there is no such file (the screen goes as text). */
    suspend fun ref(name: String): Ref? {
        val a = asset(name) ?: return null
        if (!loaded) {
            runCatching {
                ctx.db.run { sql -> sql.query("SELECT asset, hash, file_id FROM telegram_media") }
                    .forEach { ids["${it.str("asset")}:${it.str("hash")}"] = it.str("file_id") }
                loaded = true
            }.onFailure { log.warn("telegram: media ids: ${it.message}") }
        }
        return Ref(a, ids[key(a)])
    }

    /** Keeps the file_id from Telegram's answer to an upload of [asset]. */
    suspend fun remember(asset: Asset, result: JsonElement) {
        val id = fileId(result, asset.kind) ?: return
        if (ids.put(key(asset), id) == id) return
        runCatching {
            ctx.db.run {
                it.exec(
                    "INSERT INTO telegram_media (asset, hash, file_id, updated_at) VALUES (?,?,?,?) ON CONFLICT (asset, hash) DO UPDATE SET file_id=EXCLUDED.file_id, updated_at=EXCLUDED.updated_at",
                    asset.name, asset.hash, id, ctx.now(),
                )
            }
        }.onFailure { log.warn("telegram: media id not saved: ${it.message}") }
    }

    /** Telegram refused the stored id: forget it, the next send uploads the file again. */
    suspend fun forget(asset: Asset) {
        ids.remove(key(asset))
        runCatching { ctx.db.run { it.exec("DELETE FROM telegram_media WHERE asset=? AND hash=?", asset.name, asset.hash) } }
    }

    companion object {
        const val DIR = "telegram/banners"
        const val WELCOME = "welcome.mp4"
        const val MENU = "menu.jpg"
        const val CONNECT = "connect.jpg"
        const val PAY = "pay.jpg"
        const val INVITE = "invite.jpg"
        const val SETTINGS = "settings.jpg"
        const val HELP = "help.jpg"
        val ALL = listOf(WELCOME, MENU, CONNECT, PAY, INVITE, SETTINGS, HELP)

        fun resource(name: String): ByteArray? =
            BotMedia::class.java.classLoader.getResourceAsStream("$DIR/$name")?.use { it.readBytes() }

        /** The file_id in a sent message: the largest photo size, or the animation. */
        fun fileId(result: JsonElement, kind: Kind): String? {
            val msg = result as? JsonObject ?: return null
            return when (kind) {
                Kind.PHOTO -> (msg["photo"] as? JsonArray)?.lastOrNull()?.jsonObject?.get("file_id")?.jsonPrimitive?.content
                Kind.ANIMATION -> (msg["animation"] ?: msg["video"] ?: msg["document"])?.jsonObject?.get("file_id")?.jsonPrimitive?.content
            }
        }

        /** Telegram's answer when a stored file_id no longer works. */
        fun badFileId(e: TelegramException): Boolean {
            val m = e.message.orEmpty().lowercase()
            return e.code == 400 && ("file identifier" in m || "file_id" in m || "file reference" in m || "wrong remote file" in m)
        }
    }
}
