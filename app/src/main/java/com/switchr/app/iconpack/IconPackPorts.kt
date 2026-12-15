package com.switchr.app.iconpack

import com.switchr.app.model.AppProfileKey

import java.time.LocalDate
import java.util.Locale

interface CalendarDayProvider {
    fun currentDayOfMonth(): Int

    fun currentCalendarTag(): String

    object SystemCalendarDayProvider : CalendarDayProvider {
        override fun currentDayOfMonth(): Int = LocalDate.now().dayOfMonth

        override fun currentCalendarTag(): String {
            val today = LocalDate.now()
            return String.format(
                Locale.US,
                "cal%04d%02d%02d",
                today.year,
                today.monthValue,
                today.dayOfMonth,
            )
        }
    }
}

fun interface IconClock {
    fun nowEpochMs(): Long
}

fun interface MainThreadCheck {
    fun isMainThread(): Boolean
}

class RawBitmapData<TBitmap>(
    val bitmap: TBitmap,
    val widthPx: Int,
    val heightPx: Int,
    val argbPixels: IntArray,
) {
    init {
        require(widthPx > 0 && heightPx > 0) {
            "Bitmap dimensions must be > 0: ${widthPx}x$heightPx"
        }
        require(argbPixels.size == widthPx * heightPx) {
            "argbPixels length (${argbPixels.size}) must equal width*height (${widthPx * heightPx})"
        }
    }
}

interface BitmapCodecPort<TBitmap> {
    fun decodeFromBytes(
        bytes: ByteArray,
        expectedWidthPx: Int,
        expectedHeightPx: Int,
    ): RawBitmapData<TBitmap>?

    fun encodeToBytes(bitmap: TBitmap): ByteArray?

    fun estimateByteSize(bitmap: TBitmap, widthPx: Int, heightPx: Int): Long
}

interface IconCompositorPort<TBitmap> {
    fun compose(
        plan: IconCompositionPlan,
        baseIcon: RawBitmapData<TBitmap>,
        iconBack: RawBitmapData<TBitmap>?,
        iconMask: RawBitmapData<TBitmap>?,
        iconUpon: RawBitmapData<TBitmap>?,
    ): RawBitmapData<TBitmap>
}

interface ExternalIconPackGateway<TBitmap> {
    fun discoverInstalledIconPacks(): List<IconPackInfo>

    fun getPackVersionCode(packPackageName: String): Long?

    fun loadAppFilter(packPackageName: String): AppFilterDefinition

    fun loadSearchableDrawableCatalog(
        packPackageName: String,
        appFilter: AppFilterDefinition,
    ): Set<String>

    fun hasPackDrawable(packPackageName: String, drawableName: String): Boolean

    fun loadPackDrawable(
        packPackageName: String,
        drawableName: String,
        targetSizePx: Int,
    ): RawBitmapData<TBitmap>?

    fun loadPackDrawable(
        packPackageName: String,
        drawableName: String,
        targetSizePx: Int,
        iconShape: IconShapeSpec,
        legacyReshapeMode: LegacyIconReshapeMode,
    ): RawBitmapData<TBitmap>? = loadPackDrawable(
        packPackageName = packPackageName,
        drawableName = drawableName,
        targetSizePx = targetSizePx,
    )
}

interface SystemAppIconGateway<TBitmap> {
    fun getInstalledAppVersionCode(packageName: String): Long?

    fun resolveMonochromePalette(): MonochromePalette = MonochromePalette.DEFAULT_LIGHT

    fun loadSystemAppIcon(
        packageName: String,
        activityName: String?,
        targetSizePx: Int,
        preferMonochrome: Boolean,
        monochromePalette: MonochromePalette? = null,
    ): RawBitmapData<TBitmap>?

    fun loadSystemAppIcon(
        packageName: String,
        activityName: String?,
        targetSizePx: Int,
        preferMonochrome: Boolean,
        monochromePalette: MonochromePalette? = null,
        userId: Int,
    ): RawBitmapData<TBitmap>? = if (userId == AppProfileKey.PERSONAL_USER_ID) {
        loadSystemAppIcon(packageName, activityName, targetSizePx, preferMonochrome, monochromePalette)
    } else {
        null
    }

    fun loadSystemAppIcon(
        packageName: String,
        activityName: String?,
        targetSizePx: Int,
        preferMonochrome: Boolean,
        monochromePalette: MonochromePalette?,
        userId: Int,
        iconShape: IconShapeSpec,
        legacyReshapeMode: LegacyIconReshapeMode,
        applyIconShape: Boolean,
        applyUserBadge: Boolean,
    ): RawBitmapData<TBitmap>? = loadSystemAppIcon(
        packageName = packageName,
        activityName = activityName,
        targetSizePx = targetSizePx,
        preferMonochrome = preferMonochrome,
        monochromePalette = monochromePalette,
        userId = userId,
    )

    fun applyUserBadgeIfNeeded(
        raw: RawBitmapData<TBitmap>,
        userId: Int,
    ): RawBitmapData<TBitmap> = raw

    fun reshapePackComposedIcon(
        raw: RawBitmapData<TBitmap>,
        iconShape: IconShapeSpec,
        legacyReshapeMode: LegacyIconReshapeMode,
    ): RawBitmapData<TBitmap> = raw
}

interface IconPackPersistenceStore {
    suspend fun readConfig(): IconPackPersistedConfig

    suspend fun writeConfig(config: IconPackPersistedConfig)
}

data class IconDiskCacheStats(
    val hits: Long = 0L,
    val misses: Long = 0L,
    val writes: Long = 0L,
    val corruptRecovered: Long = 0L,
)

interface IconDiskCachePort<TBitmap> {
    fun read(key: IconCacheKey): CachedAppIcon<TBitmap>?

    fun write(key: IconCacheKey, entry: CachedAppIcon<TBitmap>): Boolean

    fun remove(key: IconCacheKey)

    fun invalidateByPackagePrefix(packageName: String)

    fun invalidateByPackagePrefix(
        packageName: String,
        userId: Int,
    ) {
        if (userId == AppProfileKey.PERSONAL_USER_ID) {
            invalidateByPackagePrefix(packageName)
        }
    }

    fun invalidateAll()

    fun sweepStaleCalendarEntries(currentCalendarTag: String)

    fun stats(): IconDiskCacheStats
}
