package ai.kwayri.stickers

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class HttpUrlConnectionTransport(
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int
) : HttpTransport {
    override fun get(url: String, headers: Map<String, String>): HttpResponse =
        get(url, headers, readTimeoutMs.toLong())

    /**
     * [timeoutMs] covers connecting, the headers and the whole body: a watchdog disconnects the request when the
     * time is up, so a body that stops halfway also ends (CACHE.md §3.3). gzip is accepted (the platform
     * decompresses it). The platform HTTP cache is bypassed — the client keeps its own cache and ETag.
     */
    override fun get(url: String, headers: Map<String, String>, timeoutMs: Long): HttpResponse {
        val limit = timeoutMs.coerceAtLeast(1L)
        val deadline = System.nanoTime() + limit * 1_000_000L
        var currentUrl = url
        var redirects = 0
        while (redirects < 5) {
            val remaining = (deadline - System.nanoTime()) / 1_000_000L
            if (remaining <= 0L) throw KwayriException(KwayriErrorCode.NETWORK, "Timed out requesting $url")
            val conn = try {
                (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = minOf(connectTimeoutMs.toLong(), remaining).toInt().coerceAtLeast(1)
                    readTimeout = remaining.toInt().coerceAtLeast(1)
                    instanceFollowRedirects = false
                    useCaches = false
                    for ((k, v) in headers) {
                        setRequestProperty(k, v)
                    }
                }
            } catch (e: Throwable) {
                throw KwayriException(KwayriErrorCode.NETWORK, "Network error requesting $currentUrl: ${e.message}", cause = e)
            }
            val timedOut = AtomicBoolean(false)
            val watchdog = WATCHDOG.schedule({
                timedOut.set(true)
                // disconnect() can block until the stream drains on some platforms: never on the shared timer thread.
                Thread({
                    try {
                        conn.disconnect()
                    } catch (_: Throwable) {
                    }
                }, "kwayri-cancel").apply { isDaemon = true }.start()
            }, remaining, TimeUnit.MILLISECONDS)
            try {
                val status = conn.responseCode
                if (status in 300..399 && status != 304) {
                    val location = conn.getHeaderField("Location")
                    if (!location.isNullOrBlank()) {
                        currentUrl = URL(URL(currentUrl), location).toString()
                        redirects++
                        continue
                    }
                }
                val body = if (status == 304 || status == 204) {
                    ByteArray(0)
                } else {
                    val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                    stream?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            // A body that keeps trickling never trips the per-read timeout: check the total limit too.
                            if (System.nanoTime() > deadline) throw IOException("timed out")
                        }
                        out.toByteArray()
                    } ?: ByteArray(0)
                }
                if (timedOut.get() || System.nanoTime() > deadline) throw IOException("timed out")
                val respHeaders = LinkedHashMap<String, String>()
                conn.headerFields?.forEach { (k, vals) ->
                    if (k != null && !vals.isNullOrEmpty()) {
                        respHeaders[k.lowercase(Locale.ROOT)] = vals.joinToString(", ")
                    }
                }
                return HttpResponse(status, body, respHeaders)
            } catch (e: Throwable) {
                if (e is KwayriException) throw e
                val why = if (timedOut.get() || System.nanoTime() > deadline) "timed out" else e.message
                throw KwayriException(KwayriErrorCode.NETWORK, "Network error requesting $currentUrl: $why", cause = e)
            } finally {
                watchdog.cancel(false)
                try {
                    conn.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
        throw KwayriException(KwayriErrorCode.NETWORK, "Too many redirects requesting $url")
    }

    companion object {
        private val WATCHDOG: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "kwayri-timeout").apply { isDaemon = true }
        }
    }
}

/**
 * Writes [bytes] to [target] through a temporary file and a rename. When the rename fails the existing [target]
 * is left untouched (never overwritten in place) and an IOException is thrown — the caller keeps the new copy in memory.
 */
internal fun replaceFileAtomically(
    target: File,
    bytes: ByteArray,
    rename: (File, File) -> Boolean = ::renameReplacing
) {
    val dir = target.parentFile
    if (dir != null && !dir.exists()) dir.mkdirs()
    val tmp = File(dir, "${target.name}.${TMP_SEQ.incrementAndGet()}-${System.nanoTime()}.tmp")
    try {
        tmp.writeBytes(bytes)
        if (!rename(tmp, target)) throw IOException("could not replace ${target.name}")
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}

private val TMP_SEQ = java.util.concurrent.atomic.AtomicLong()

/** rename(2) replaces the target atomically on Android; on hosts where renameTo refuses an existing target, use NIO. */
internal fun renameReplacing(from: File, to: File): Boolean {
    if (from.renameTo(to)) return true
    return try {
        java.nio.file.Files.move(
            from.toPath(),
            to.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE
        )
        true
    } catch (_: Throwable) {
        false
    }
}

internal class MemoryLruCache<K, V>(private val maxEntries: Int) {
    private val map = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
            return size > maxEntries
        }
    }

    @Synchronized
    fun get(key: K): V? = if (maxEntries <= 0) null else map[key]

    @Synchronized
    fun put(key: K, value: V) {
        if (maxEntries <= 0) return
        map[key] = value
    }

    @Synchronized
    fun remove(key: K): V? = map.remove(key)

    @Synchronized
    fun keys(): List<K> = ArrayList(map.keys)

    @Synchronized
    fun clear() = map.clear()

    @Synchronized
    fun size(): Int = map.size
}

/** One file per key. The directory is resolved lazily so building a client does no disk work on the calling thread. */
internal class FileKwayriStorage(
    private val dirOf: () -> File,
    internal var rename: (File, File) -> Boolean = ::renameReplacing
) : KwayriStorage {
    constructor(dir: File) : this({ dir })

    private val dir: File by lazy { dirOf() }

    private fun fileForKey(key: String): File {
        val safe = key.replace(Regex("[^a-zA-Z0-9._:-]"), "_")
            .replace(':', '_')
        val hash = sha256Hex(key).substring(0, 12)
        val trimmed = if (safe.length > 64) safe.substring(0, 64) else safe
        return File(dir, "${trimmed}_$hash.json")
    }

    @Synchronized
    override fun get(key: String): String? {
        return try {
            val f = fileForKey(key)
            if (f.isFile) f.readText(Charsets.UTF_8) else null
        } catch (_: Throwable) {
            null
        }
    }

    /** Throws when the file cannot be written; an existing value is then left as it was (CACHE.md §3 item 6). */
    @Synchronized
    override fun set(key: String, value: String) {
        replaceFileAtomically(fileForKey(key), value.toByteArray(Charsets.UTF_8), rename)
    }

    /** Removes files written under the old cache format (`kw1:` keys), which this version never reads. */
    @Synchronized
    fun deleteLegacy() {
        try {
            dir.listFiles()?.forEach { f ->
                if (f.name.startsWith("kw1_") || f.name.contains("_kw1_")) f.delete()
            }
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    override fun delete(key: String) {
        try {
            val f = fileForKey(key)
            if (f.exists()) f.delete()
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun clearAll() {
        try {
            dir.listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }
}

internal class PrefixKwayriStorage(
    private val delegate: KwayriStorage,
    private val prefix: String
) : KwayriStorage {
    override fun get(key: String): String? = delegate.get(prefix + key)
    override fun set(key: String, value: String) = delegate.set(prefix + key, value)
    override fun delete(key: String) = delegate.delete(prefix + key)

    fun clearIfFileBacked() {
        (delegate as? FileKwayriStorage)?.clearAll()
    }

    fun deleteLegacy() {
        (delegate as? FileKwayriStorage)?.deleteLegacy()
    }
}

internal class DiskMediaLruCache(
    private val dirOf: () -> File,
    private val maxBytes: Long
) {
    constructor(dir: File, maxBytes: Long) : this({ dir }, maxBytes)

    private val dir: File by lazy { dirOf() }

    private val accessOrder = LinkedHashMap<String, Long>(64, 0.75f, true)
    private var totalBytes: Long = 0L
    private var initialized = false

    @Synchronized
    private fun ensureInitialized() {
        if (initialized) return
        initialized = true
        try {
            if (!dir.exists()) dir.mkdirs()
            val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }
                ?.sortedBy { it.lastModified() }
                ?: emptyList()
            for (f in files) {
                val len = f.length()
                accessOrder[f.name] = len
                totalBytes += len
            }
            evictIfNeeded()
        } catch (_: Throwable) {
        }
    }

    private fun keyForUrl(url: String): String = sha256Hex(url) + ".bin"

    @Synchronized
    fun get(url: String): ByteArray? {
        if (maxBytes <= 0) return null
        ensureInitialized()
        val key = keyForUrl(url)
        val file = File(dir, key)
        if (!file.isFile) {
            accessOrder.remove(key)?.let { totalBytes = (totalBytes - it).coerceAtLeast(0L) }
            return null
        }
        return try {
            val bytes = file.readBytes()
            file.setLastModified(System.currentTimeMillis())
            // Refresh access order
            accessOrder[key] = bytes.size.toLong()
            bytes
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    fun put(url: String, bytes: ByteArray) {
        if (maxBytes <= 0 || bytes.size.toLong() > maxBytes) return
        ensureInitialized()
        val key = keyForUrl(url)
        try {
            val target = File(dir, key)
            replaceFileAtomically(target, bytes)
            target.setLastModified(System.currentTimeMillis())
            val prev = accessOrder.put(key, bytes.size.toLong())
            if (prev != null) totalBytes = (totalBytes - prev).coerceAtLeast(0L)
            totalBytes += bytes.size.toLong()
            evictIfNeeded()
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun delete(url: String) {
        ensureInitialized()
        val key = keyForUrl(url)
        try {
            File(dir, key).delete()
        } catch (_: Throwable) {
        }
        accessOrder.remove(key)?.let { totalBytes = (totalBytes - it).coerceAtLeast(0L) }
    }

    @Synchronized
    fun clear() {
        ensureInitialized()
        try {
            dir.listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
        accessOrder.clear()
        totalBytes = 0L
    }

    @Synchronized
    fun currentBytes(): Long {
        ensureInitialized()
        return totalBytes
    }

    @Synchronized
    fun contains(url: String): Boolean {
        ensureInitialized()
        val key = keyForUrl(url)
        return accessOrder.containsKey(key) && File(dir, key).isFile
    }

    private fun evictIfNeeded() {
        val it = accessOrder.entries.iterator()
        while (totalBytes > maxBytes && it.hasNext()) {
            val entry = it.next()
            try {
                File(dir, entry.key).delete()
            } catch (_: Throwable) {
            }
            totalBytes = (totalBytes - entry.value).coerceAtLeast(0L)
            it.remove()
        }
    }
}

sealed class DecodedStickerMedia {
    data class StaticBitmap(val bitmap: Bitmap) : DecodedStickerMedia()
    data class AnimatedWebP(val bytes: ByteArray, val firstFrame: Bitmap?) : DecodedStickerMedia()
}

internal object MediaDecoder {
    fun isAnimatedWebP(bytes: ByteArray): Boolean {
        if (bytes.size < 20) return false
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) return false
        if (bytes[8] != 'W'.code.toByte() || bytes[9] != 'E'.code.toByte() ||
            bytes[10] != 'B'.code.toByte() || bytes[11] != 'P'.code.toByte()
        ) return false

        var offset = 12
        while (offset + 8 <= bytes.size) {
            val c0 = bytes[offset].toInt().toChar()
            val c1 = bytes[offset + 1].toInt().toChar()
            val c2 = bytes[offset + 2].toInt().toChar()
            val c3 = bytes[offset + 3].toInt().toChar()
            val size = (bytes[offset + 4].toInt() and 0xFF) or
                ((bytes[offset + 5].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 6].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 7].toInt() and 0xFF) shl 24)
            if (size < 0) break

            if (c0 == 'V' && c1 == 'P' && c2 == '8' && c3 == 'X') {
                if (offset + 8 < bytes.size) {
                    val flags = bytes[offset + 8].toInt() and 0xFF
                    if ((flags and 0x02) != 0) return true
                }
            } else if (c0 == 'A' && c1 == 'N' && c2 == 'I' && c3 == 'M') {
                return true
            }

            val padded = size + (size and 1)
            if (offset + 8 + padded > bytes.size) break
            offset += 8 + padded
        }
        return false
    }

    fun decode(bytes: ByteArray, allowAnimation: Boolean): DecodedStickerMedia? {
        if (bytes.isEmpty()) return null
        val animated = allowAnimation && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isAnimatedWebP(bytes)
        if (animated) {
            val first = try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Throwable) {
                null
            }
            return DecodedStickerMedia.AnimatedWebP(bytes, first)
        }
        val bmp = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            null
        } ?: return null
        return DecodedStickerMedia.StaticBitmap(bmp)
    }

    fun createDrawable(
        media: DecodedStickerMedia,
        resources: Resources,
        repeatOnce: Boolean = false
    ): Drawable? {
        return when (media) {
            is DecodedStickerMedia.StaticBitmap -> BitmapDrawable(resources, media.bitmap)
            is DecodedStickerMedia.AnimatedWebP -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        val source = ImageDecoder.createSource(ByteBuffer.wrap(media.bytes))
                        val drawable = ImageDecoder.decodeDrawable(source)
                        if (drawable is AnimatedImageDrawable) {
                            drawable.repeatCount = if (repeatOnce) 0 else AnimatedImageDrawable.REPEAT_INFINITE
                        }
                        drawable
                    } catch (_: Throwable) {
                        media.firstFrame?.let { BitmapDrawable(resources, it) }
                    }
                } else {
                    media.firstFrame?.let { BitmapDrawable(resources, it) }
                }
            }
        }
    }
}

internal fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    val chars = CharArray(digest.size * 2)
    val hex = "0123456789abcdef"
    for (i in digest.indices) {
        val v = digest[i].toInt() and 0xFF
        chars[i * 2] = hex[v ushr 4]
        chars[i * 2 + 1] = hex[v and 0x0F]
    }
    return String(chars)
}
