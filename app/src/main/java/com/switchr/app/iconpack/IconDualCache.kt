package com.switchr.app.iconpack

import com.switchr.app.model.AppProfileKey
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.CRC32

data class IconCacheKey(
    val packageName: String,
    val activityName: String = "",
    val targetAppVersionCode: Long,
    val packIdentity: String,
    val overrideIdentity: String,
    val calendarTag: String = STATIC_CALENDAR_TAG,
    val targetSizePx: Int,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
) {
    init {
        require(packageName.isNotBlank()) { "packageName must not be blank" }
        require(targetAppVersionCode >= 0L) { "targetAppVersionCode must be >= 0" }
        require(packIdentity.isNotBlank()) { "packIdentity must not be blank" }
        require(overrideIdentity.isNotBlank()) { "overrideIdentity must not be blank" }
        require(calendarTag.isNotBlank()) { "calendarTag must not be blank" }
        require(targetSizePx > 0) { "targetSizePx must be > 0" }
        require(userId >= 0) { "userId must be >= 0" }
    }

    fun canonicalString(): String = buildString(128) {
        appendSegment(packageName)
        appendSegment(activityName)
        appendSegment(targetAppVersionCode.toString())
        appendSegment(packIdentity)
        appendSegment(overrideIdentity)
        appendSegment(calendarTag)
        appendSegment(targetSizePx.toString())
        if (userId > AppProfileKey.PERSONAL_USER_ID) {
            appendSegment("u=$userId")
        }
    }

    private fun StringBuilder.appendSegment(segment: String) {
        append(segment.length)
        append(':')
        append(segment)
        append('|')
    }

    companion object {
        const val STATIC_CALENDAR_TAG: String = "static"
        const val OVERRIDE_AUTO: String = "AUTO"
        const val OVERRIDE_FORCE_SYSTEM: String = "FORCE_SYS"

        fun overrideIdentityFor(
            applicableOverride: AppIconOverride?,
            activePackPackageName: String?,
        ): String = when (applicableOverride) {
            null -> OVERRIDE_AUTO
            is AppIconOverride.ForceSystemDefault -> OVERRIDE_FORCE_SYSTEM
            is AppIconOverride.CustomPackDrawable -> {
                if (activePackPackageName != null &&
                    applicableOverride.packPackageName == activePackPackageName
                ) {
                    "OVR:${applicableOverride.packPackageName}:${applicableOverride.drawableName}"
                } else {
                    OVERRIDE_AUTO
                }
            }
        }

        fun buildPackIdentity(
            activePackPackageName: String?,
            activePackVersionCode: Long?,
            scaleFactorRawBits: Int,
            forceSystemOverride: Boolean,
            themedMonochromeFallback: Boolean,
            monochromePalette: MonochromePalette?,
            iconShape: IconShapeSpec = IconShapeSpec.DEFAULT,
            legacyReshapeMode: LegacyIconReshapeMode = LegacyIconReshapeMode.OFF,
        ): String {
            val base = if (activePackPackageName == null || forceSystemOverride) {
                if (themedMonochromeFallback) {
                    val token = (monochromePalette ?: MonochromePalette.DEFAULT_LIGHT).cacheToken
                    "SYS_MONO:$token"
                } else {
                    "SYS_STD"
                }
            } else {
                if (themedMonochromeFallback) {
                    val token = (monochromePalette ?: MonochromePalette.DEFAULT_LIGHT).cacheToken
                    "PACK:$activePackPackageName@${activePackVersionCode ?: 0L}:s=$scaleFactorRawBits:m=1:$token"
                } else {
                    "PACK:$activePackPackageName@${activePackVersionCode ?: 0L}:s=$scaleFactorRawBits:m=0"
                }
            }
            return if (iconShape == IconShapeSpec.DEFAULT && legacyReshapeMode == LegacyIconReshapeMode.OFF) {
                base
            } else {
                "$base:sh=${iconShape.cacheToken}:lr=${legacyReshapeMode.name}"
            }
        }

        fun extractMonochromeToken(packIdentity: String): String? {
            if (packIdentity.startsWith("SYS_MONO:")) {
                return packIdentity
                    .substring("SYS_MONO:".length)
                    .substringBefore(':')
                    .takeIf { it.isNotEmpty() }
            }
            if (packIdentity.startsWith("PACK:")) {
                val marker = ":m=1:"
                val idx = packIdentity.indexOf(marker)
                if (idx >= 0) {
                    return packIdentity
                        .substring(idx + marker.length)
                        .substringBefore(':')
                        .takeIf { it.isNotEmpty() }
                }
            }
            return null
        }

        fun extractShapeToken(packIdentity: String): String {
            val idx = packIdentity.indexOf(":sh=")
            if (idx < 0) return IconShapeSpec.DEFAULT.cacheToken
            return packIdentity.substring(idx + ":sh=".length).substringBefore(":lr=")
        }

        fun extractLegacyModeToken(packIdentity: String): String {
            val idx = packIdentity.indexOf(":lr=")
            if (idx < 0) return LegacyIconReshapeMode.OFF.name
            return packIdentity.substring(idx + ":lr=".length)
        }
    }
}

object IconCacheFilenameEncoder {
    private const val FILE_EXTENSION = ".icache"

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    fun sanitizeCalendarTag(tag: String): String {
        val sb = StringBuilder(tag.length)
        for (ch in tag) {
            val lower = if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
            if (lower in '0'..'9' || lower in 'a'..'z') {
                sb.append(lower)
            }
        }
        val cleaned = sb.toString()
        return cleaned.ifEmpty { IconCacheKey.STATIC_CALENDAR_TAG }
    }

    fun pkgIdentity(
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): String = if (userId == AppProfileKey.PERSONAL_USER_ID) {
        packageName
    } else {
        "$packageName@$userId"
    }

    fun pkgPrefix(
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): String = "${sha256Hex(pkgIdentity(packageName, userId)).substring(0, 16)}_"

    fun encodeFilename(key: IconCacheKey): String {
        val pkgSha16 = sha256Hex(pkgIdentity(key.packageName, key.userId)).substring(0, 16)
        val packSha12 = sha256Hex(key.packIdentity).substring(0, 12)
        val calTag = sanitizeCalendarTag(key.calendarTag)
        val fullKeySha32 = sha256Hex(key.canonicalString()).substring(0, 32)
        return "${pkgSha16}_${packSha12}_${calTag}_$fullKeySha32$FILE_EXTENSION"
    }

    fun extractCalendarTag(filename: String): String? {
        if (!filename.endsWith(FILE_EXTENSION)) return null
        val stem = filename.substring(0, filename.length - FILE_EXTENSION.length)
        val parts = stem.split('_')
        if (parts.size != 4) return null
        return parts[2].takeIf { it.isNotEmpty() }
    }
}

data class MemoryCacheStats(
    val hits: Long,
    val misses: Long,
    val evictions: Long,
    val entries: Int,
    val bytes: Long,
)

class IconMemoryLruCache<K : Any, V : Any>(
    private val maxBytes: Long,
    private val sizeOfBytes: (K, V) -> Long,
    private val onEvict: (K, V) -> Unit = { _, _ -> },
) {
    init {
        require(maxBytes > 0L) { "maxBytes ($maxBytes) must be > 0" }
    }

    private val lock = Any()
    private val map = LinkedHashMap<K, V>(32, 0.75f, true)
    private var currentBytes: Long = 0L
    private var hitCount: Long = 0L
    private var missCount: Long = 0L
    private var evictionCount: Long = 0L

    fun get(key: K): V? = synchronized(lock) {
        val existing = map[key]
        if (existing != null) {
            hitCount++
        } else {
            missCount++
        }
        existing
    }

    fun containsKey(key: K): Boolean = synchronized(lock) {
        map.containsKey(key)
    }

    fun snapshotKeys(): List<K> = synchronized(lock) {
        java.util.List.copyOf(map.keys)
    }

    fun put(key: K, value: V) {
        synchronized(lock) {
            val newSize = sizeOfBytes(key, value).coerceAtLeast(1L)
            val previous = map.remove(key)
            if (previous != null) {
                currentBytes -= sizeOfBytes(key, previous).coerceAtLeast(1L)
                onEvict(key, previous)
            }
            if (newSize > maxBytes) {
                trimToSizeLocked(maxBytes)
                return
            }
            map[key] = value
            currentBytes += newSize
            trimToSizeLocked(maxBytes)
        }
    }

    fun remove(key: K): V? = synchronized(lock) {
        val removed = map.remove(key)
        if (removed != null) {
            currentBytes -= sizeOfBytes(key, removed).coerceAtLeast(1L)
            onEvict(key, removed)
        }
        removed
    }

    fun removeIf(predicate: (K) -> Boolean): Int = synchronized(lock) {
        var count = 0
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (predicate(entry.key)) {
                iter.remove()
                currentBytes -= sizeOfBytes(entry.key, entry.value).coerceAtLeast(1L)
                onEvict(entry.key, entry.value)
                count++
            }
        }
        count
    }

    fun clear() {
        synchronized(lock) {
            if (map.isEmpty()) return
            val snapshot = map.entries.toList()
            map.clear()
            currentBytes = 0L
            for ((k, v) in snapshot) {
                onEvict(k, v)
            }
        }
    }

    fun snapshotStats(): MemoryCacheStats = synchronized(lock) {
        MemoryCacheStats(
            hits = hitCount,
            misses = missCount,
            evictions = evictionCount,
            entries = map.size,
            bytes = currentBytes,
        )
    }

    private fun trimToSizeLocked(limitBytes: Long) {
        val iter = map.entries.iterator()
        while (currentBytes > limitBytes && iter.hasNext()) {
            val eldest = iter.next()
            iter.remove()
            currentBytes -= sizeOfBytes(eldest.key, eldest.value).coerceAtLeast(1L)
            evictionCount++
            onEvict(eldest.key, eldest.value)
        }
        if (currentBytes < 0L) currentBytes = 0L
    }
}

class FileIconDiskCache<TBitmap>(
    private val cacheBaseDir: File,
    private val bitmapCodec: BitmapCodecPort<TBitmap>,
    private val maxTotalBytes: Long = DEFAULT_MAX_DISK_BYTES,
    private val maxEntryCount: Int = DEFAULT_MAX_DISK_ENTRIES,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) : IconDiskCachePort<TBitmap> {

    init {
        require(maxTotalBytes > 0L) { "maxTotalBytes ($maxTotalBytes) must be > 0" }
        require(maxEntryCount > 0) { "maxEntryCount ($maxEntryCount) must be > 0" }
    }

    private val quotaLock = Any()
    private var hitCount: Long = 0L
    private var missCount: Long = 0L
    private var writeCount: Long = 0L
    private var corruptRecoveredCount: Long = 0L

    override fun read(key: IconCacheKey): CachedAppIcon<TBitmap>? {
        val filename = IconCacheFilenameEncoder.encodeFilename(key)
        val file = File(cacheBaseDir, filename)
        if (!file.isFile) {
            synchronized(quotaLock) { missCount++ }
            return null
        }

        val fileLen = file.length()
        if (fileLen < HEADER_BYTES || fileLen > HEADER_BYTES + MAX_SINGLE_ENTRY_PAYLOAD_BYTES) {
            deleteCorruptFile(file)
            return null
        }

        val allBytes = try {
            file.readBytes()
        } catch (e: Exception) {
            onErrorLogger("Failed reading disk icon cache file ${file.name}", e)
            deleteCorruptFile(file)
            return null
        }

        if (allBytes.size < HEADER_BYTES) {
            deleteCorruptFile(file)
            return null
        }

        val buf = ByteBuffer.wrap(allBytes).order(ByteOrder.BIG_ENDIAN)
        if (buf.get(0) != MAGIC_0 ||
            buf.get(1) != MAGIC_1 ||
            buf.get(2) != MAGIC_2 ||
            buf.get(3) != MAGIC_3
        ) {
            deleteCorruptFile(file)
            return null
        }

        val schemaVersion = buf.get(4).toInt() and 0xFF
        val originOrdinal = buf.get(5).toInt() and 0xFF
        val flags = buf.get(6).toInt() and 0xFF
        val accentColorArgb = buf.getInt(8)
        val widthPx = buf.getInt(12)
        val heightPx = buf.getInt(16)
        val payloadLength = buf.getInt(20)
        val storedCrc = buf.getInt(24)

        val origins = IconResolutionOrigin.entries
        if (schemaVersion != SCHEMA_VERSION ||
            originOrdinal !in origins.indices ||
            widthPx !in 1..MAX_DIMENSION_PX ||
            heightPx !in 1..MAX_DIMENSION_PX ||
            payloadLength !in 1..MAX_SINGLE_ENTRY_PAYLOAD_BYTES ||
            allBytes.size != HEADER_BYTES + payloadLength
        ) {
            deleteCorruptFile(file)
            return null
        }

        val crc = CRC32()
        crc.update(allBytes, 4, 20)
        crc.update(allBytes, HEADER_BYTES, payloadLength)
        if (crc.value.toInt() != storedCrc) {
            deleteCorruptFile(file)
            return null
        }

        val payload = allBytes.copyOfRange(HEADER_BYTES, HEADER_BYTES + payloadLength)
        val decoded = try {
            bitmapCodec.decodeFromBytes(payload, widthPx, heightPx)
        } catch (e: Exception) {
            onErrorLogger("Bitmap decode failed for disk cache ${file.name}", e)
            null
        }
        if (decoded == null) {
            deleteCorruptFile(file)
            return null
        }

        runCatching { file.setLastModified(nowProvider()) }
        synchronized(quotaLock) { hitCount++ }

        return CachedAppIcon(
            bitmap = decoded.bitmap,
            accentColorArgb = accentColorArgb,
            resolutionOrigin = origins[originOrdinal],
            cacheTier = CacheHitTier.DISK_HIT,
            overrideFallbackActive = (flags and FLAG_OVERRIDE_FALLBACK) != 0,
            widthPx = decoded.widthPx,
            heightPx = decoded.heightPx,
        )
    }

    override fun write(key: IconCacheKey, entry: CachedAppIcon<TBitmap>): Boolean {
        val payload = try {
            bitmapCodec.encodeToBytes(entry.bitmap)
        } catch (e: Exception) {
            onErrorLogger("Bitmap encode failed for ${key.packageName}", e)
            null
        } ?: return false

        if (payload.isEmpty() || payload.size > MAX_SINGLE_ENTRY_PAYLOAD_BYTES) {
            return false
        }

        if (!cacheBaseDir.exists() && !cacheBaseDir.mkdirs() && !cacheBaseDir.isDirectory) {
            return false
        }

        val header = ByteArray(HEADER_BYTES)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        buf.put(0, MAGIC_0)
        buf.put(1, MAGIC_1)
        buf.put(2, MAGIC_2)
        buf.put(3, MAGIC_3)
        buf.put(4, SCHEMA_VERSION.toByte())
        buf.put(5, entry.resolutionOrigin.ordinal.toByte())
        val flags = if (entry.overrideFallbackActive) FLAG_OVERRIDE_FALLBACK else 0
        buf.put(6, flags.toByte())
        buf.put(7, 0.toByte())
        buf.putInt(8, entry.accentColorArgb)
        buf.putInt(12, entry.widthPx)
        buf.putInt(16, entry.heightPx)
        buf.putInt(20, payload.size)

        val crc = CRC32()
        crc.update(header, 4, 20)
        crc.update(payload, 0, payload.size)
        buf.putInt(24, crc.value.toInt())

        val targetFile = File(cacheBaseDir, IconCacheFilenameEncoder.encodeFilename(key))
        var tmpFile: File? = null
        return try {
            val tmpPath = Files.createTempFile(cacheBaseDir.toPath(), "swic-", ".part")
            tmpFile = tmpPath.toFile()
            Files.newOutputStream(tmpPath).use { out ->
                out.write(header)
                out.write(payload)
                out.flush()
            }
            try {
                Files.move(
                    tmpPath,
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpPath,
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            runCatching { targetFile.setLastModified(nowProvider()) }
            synchronized(quotaLock) {
                writeCount++
                enforceQuotaLocked()
            }
            true
        } catch (e: Exception) {
            onErrorLogger("Failed writing disk cache file ${targetFile.name}", e)
            false
        } finally {
            tmpFile?.let { residual ->
                if (residual.exists()) {
                    runCatching { residual.delete() }
                }
            }
        }
    }

    override fun remove(key: IconCacheKey) {
        val file = File(cacheBaseDir, IconCacheFilenameEncoder.encodeFilename(key))
        if (file.exists()) {
            runCatching { file.delete() }
        }
    }

    override fun invalidateByPackagePrefix(packageName: String) {
        invalidateByPackagePrefix(packageName, AppProfileKey.PERSONAL_USER_ID)
    }

    override fun invalidateByPackagePrefix(packageName: String, userId: Int) {
        if (!cacheBaseDir.isDirectory || userId < 0) return
        val prefix = IconCacheFilenameEncoder.pkgPrefix(packageName, userId)
        val files = cacheBaseDir.listFiles() ?: return
        for (file in files) {
            if (file.isFile && file.name.endsWith(".icache") && file.name.startsWith(prefix)) {
                runCatching { file.delete() }
            }
        }
    }

    override fun invalidateAll() {
        if (!cacheBaseDir.isDirectory) return
        val files = cacheBaseDir.listFiles() ?: return
        for (file in files) {
            if (file.isFile && (file.name.endsWith(".icache") || file.name.endsWith(".part"))) {
                runCatching { file.delete() }
            }
        }
    }

    override fun sweepStaleCalendarEntries(currentCalendarTag: String) {
        if (!cacheBaseDir.isDirectory) return
        val safeCurrent = IconCacheFilenameEncoder.sanitizeCalendarTag(currentCalendarTag)
        val files = cacheBaseDir.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            val tag = IconCacheFilenameEncoder.extractCalendarTag(file.name) ?: continue
            if (tag != IconCacheKey.STATIC_CALENDAR_TAG && tag != safeCurrent) {
                runCatching { file.delete() }
            }
        }
    }

    override fun stats(): IconDiskCacheStats = synchronized(quotaLock) {
        IconDiskCacheStats(
            hits = hitCount,
            misses = missCount,
            writes = writeCount,
            corruptRecovered = corruptRecoveredCount,
        )
    }

    private fun deleteCorruptFile(file: File) {
        runCatching { file.delete() }
        synchronized(quotaLock) {
            corruptRecoveredCount++
            missCount++
        }
    }

    private fun enforceQuotaLocked() {
        val files = cacheBaseDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".icache") }
            ?: return
        var totalBytes = 0L
        for (file in files) {
            totalBytes += file.length()
        }
        var count = files.size
        if (totalBytes <= maxTotalBytes && count <= maxEntryCount) return

        val oldestFirst = files.sortedWith(
            compareBy<File> { it.lastModified() }.thenBy { it.name },
        )
        for (file in oldestFirst) {
            if (totalBytes <= maxTotalBytes && count <= maxEntryCount) break
            val len = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                totalBytes = (totalBytes - len).coerceAtLeast(0L)
                count--
            }
        }
    }

    companion object {
        const val HEADER_BYTES: Int = 28
        const val SCHEMA_VERSION: Int = 1
        const val MAX_SINGLE_ENTRY_PAYLOAD_BYTES: Int = 2 * 1024 * 1024
        const val MAX_DIMENSION_PX: Int = 4096
        const val DEFAULT_MAX_DISK_BYTES: Long = 32L * 1024L * 1024L
        const val DEFAULT_MAX_DISK_ENTRIES: Int = 512

        private const val MAGIC_0: Byte = 'S'.code.toByte()
        private const val MAGIC_1: Byte = 'W'.code.toByte()
        private const val MAGIC_2: Byte = 'I'.code.toByte()
        private const val MAGIC_3: Byte = 'C'.code.toByte()
        private const val FLAG_OVERRIDE_FALLBACK: Int = 0x01
    }
}
