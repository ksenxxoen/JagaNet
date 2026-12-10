package dev.jaganet.server.services

import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The two geo files a client downloads for `geoip:` / `geosite:` rules.
 * [geoipUrl] and [geositeUrl] are absolute file URLs. [lastUpdated] is unix seconds for Happ's
 * `LastUpdated`: it grows when the served files are newer and differs when the chosen URLs differ,
 * which is when Happ re-imports and downloads again.
 */
data class GeoMirror(val geoipUrl: String, val geositeUrl: String, val lastUpdated: Long)

/**
 * Which mirror a subscription names. Both base URLs set: [inHomeRegion] picks the home one, anything
 * else the other. One set: that one for every client. Neither set: null, and the profile stays as it was.
 */
fun SubscriptionOptions.geoMirror(inHomeRegion: Boolean): GeoMirror? {
    val base = when {
        geoUrlHome == null && geoUrlOther == null -> return null
        geoUrlHome != null && geoUrlOther != null -> if (inHomeRegion) geoUrlHome else geoUrlOther
        else -> geoUrlHome ?: geoUrlOther
    } ?: return null
    val root = if (base.endsWith("/")) base else "$base/"
    val geoip = root + "geoip.dat"
    val geosite = root + "geosite.dat"
    return GeoMirror(geoip, geosite, GeoFiles.lastUpdated(geoip, geosite, geoFilesDir?.let(::File)))
}

/**
 * `geoip.dat` and `geosite.dat` in [directory]. [refresh] runs only when a directory and a source
 * base URL are both set: it downloads both files, checks each against the published `.sha256sum`,
 * and replaces the previous files only after both checks pass (a temp file in the same directory,
 * then an atomic rename). Any failure leaves the previous files in place.
 */
class GeoFiles(
    private val directory: File?,
    private val sourceUrl: String?,
    private val download: suspend (String, Path) -> Unit = ::httpDownload,
) {
    private val log = LoggerFactory.getLogger("geo-files")

    /** True when both files were replaced. False when the refresh is not configured or anything failed. */
    suspend fun refresh(): Boolean {
        val dir = directory ?: return false
        val base = sourceUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.endsWith("/")) it else "$it/" } ?: return false
        if (!dir.isDirectory && !dir.mkdirs()) {
            log.warn("geo file directory is not available")
            return false
        }
        val temps = mutableListOf<File>()
        val staged = mutableListOf<Pair<File, File>>()
        try {
            for (name in NAMES) {
                val tmp = File.createTempFile(".$name.", ".part", dir).also { temps.add(it) }
                val sum = File.createTempFile(".$name.", ".sha", dir).also { temps.add(it) }
                try {
                    download(base + name, tmp.toPath())
                    download(base + name + SUM_SUFFIX, sum.toPath())
                } catch (e: Exception) {
                    log.warn("geo file {} refresh failed: {}", name, e.message)
                    return false
                }
                val expected = parseSha256Sum(sum.readText(Charsets.UTF_8), name)
                val actual = sha256(tmp)
                if (expected == null || expected != actual) {
                    log.warn("geo file {} checksum failed", name)
                    return false
                }
                tmp.setReadable(true, false)
                staged.add(tmp to File(dir, name))
            }
            for ((tmp, dest) in staged) publish(tmp, dest)
            log.info("geo files updated")
            return true
        } catch (e: Exception) {
            log.warn("geo file refresh failed: {}", e.message)
            return false
        } finally {
            for (f in temps) if (f.exists()) f.delete()
        }
    }

    companion object {
        val NAMES = listOf("geoip.dat", "geosite.dat")
        const val SUM_SUFFIX = ".sha256sum"
        /** How long to wait after a refresh: a week after success, an hour after a failure. */
        const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
        const val RETRY_MS = 60L * 60 * 1000
        /** Cache the served files for a day; ETag and Last-Modified still revalidate. */
        const val CACHE_CONTROL = "public, max-age=86400"

        private val HASH = Regex("^[0-9a-f]{64}$")
        private val HTTP_DATE = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)
        /** A stable floor so a stamp with no files yet is still a 10-digit unix time, below any real file time. */
        private const val STAMP_FLOOR = 1_600_000_000L

        fun delayAfter(ok: Boolean): Long = if (ok) WEEK_MS else RETRY_MS

        /**
         * Unix seconds. With files in [dir], the newer modification time plus a small mix of the URLs
         * (same length, so a newer file is greater as a number and as text). Without files, a stable
         * value derived from the URLs alone.
         */
        fun lastUpdated(geoipUrl: String, geositeUrl: String, dir: File?): Long {
            val mix = urlMix(geoipUrl, geositeUrl)
            val files = newestSeconds(dir)
            return if (files > 0) files + (mix % 1000) else STAMP_FLOOR + (mix % 100_000_000)
        }

        /** The file to serve for [name], or null when the directory is unset, the file is missing, or it is not inside the directory. */
        fun resolve(dir: String?, name: String): File? {
            if (name !in NAMES) return null
            val root = dir?.trim()?.takeIf { it.isNotEmpty() }?.let(::File) ?: return null
            val file = File(root, name)
            if (!file.isFile) return null
            val rootPath = root.canonicalFile.canonicalPath
            val canon = file.canonicalFile
            if (canon.parentFile?.canonicalPath != rootPath) return null
            return canon
        }

        fun etag(file: File): String = "\"${file.length().toString(16)}-${file.lastModified().toString(16)}\""

        fun httpDate(epochMillis: Long): String = HTTP_DATE.format(Instant.ofEpochMilli(epochMillis))

        /** The hash line of a `.sha256sum` file (`<hex>  <name>`, or a bare hex). Null when nothing matches [expectedName]. */
        internal fun parseSha256Sum(text: String, expectedName: String): String? {
            var bare: String? = null
            for (line in text.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty() || t.startsWith("#")) continue
                val parts = t.split(Regex("\\s+"))
                val hash = parts[0].lowercase()
                if (!HASH.matches(hash)) continue
                if (parts.size == 1) {
                    if (bare == null) bare = hash
                    continue
                }
                val named = parts[1].removePrefix("*").substringAfterLast('/').substringAfterLast('\\')
                if (named == expectedName) return hash
            }
            return bare
        }

        internal fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(1024 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** Replaces [dest] with [tmp] in one rename, so readers see the old file or the new one. */
        internal fun publish(tmp: File, dest: File) {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }

        private fun newestSeconds(dir: File?): Long {
            if (dir == null || !dir.isDirectory) return 0
            var newest = 0L
            for (name in NAMES) {
                val f = File(dir, name)
                if (f.isFile && f.lastModified() > newest) newest = f.lastModified()
            }
            return newest / 1000
        }

        private fun urlMix(geoipUrl: String, geositeUrl: String): Int {
            val d = MessageDigest.getInstance("SHA-256").digest("$geoipUrl\n$geositeUrl".toByteArray(Charsets.UTF_8))
            var v = 0
            for (i in 0..3) v = (v shl 8) or (d[i].toInt() and 0xFF)
            return v and 0x7fffffff
        }

        private val http by lazy {
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
        }

        internal suspend fun httpDownload(url: String, dest: Path) = withContext(Dispatchers.IO) {
            val req = HttpRequest.newBuilder(URI(url))
                .timeout(Duration.ofMinutes(3))
                .header("User-Agent", "geo-refresh")
                .GET()
                .build()
            val res = http.send(req, HttpResponse.BodyHandlers.ofFile(dest))
            if (res.statusCode() != 200) {
                Files.deleteIfExists(dest)
                error("HTTP ${res.statusCode()}")
            }
        }
    }
}
