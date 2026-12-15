package com.switchr.app.iconpack

import com.switchr.app.model.AppProfileKey

val ICON_PACK_QUERY_TOKENS: List<String> = java.util.List.of(
    "org.adw.launcher.THEMES",
    "com.novalauncher.THEME",
    "com.anddoes.launcher.THEME",
    "com.teslacoilsw.launcher.THEME",
    "com.fede.launcher.THEME_ICONPACK",
)

internal fun asciiLowercase(value: String): String {
    var hasUpper = false
    for (i in value.indices) {
        val c = value[i]
        if (c in 'A'..'Z') {
            hasUpper = true
            break
        }
    }
    if (!hasUpper) return value
    val out = StringBuilder(value.length)
    for (i in value.indices) {
        val c = value[i]
        out.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
    }
    return out.toString()
}

data class NormalizedComponent(
    val packageName: String,
    val className: String,
) {
    init {
        require(packageName.isNotBlank() && packageName == packageName.trim()) {
            "packageName must be non-blank and trimmed: '$packageName'"
        }
        require(!packageName.any { it.isWhitespace() || it == '/' }) {
            "packageName must not contain whitespace or '/': '$packageName'"
        }
        require(className.isNotBlank() && className == className.trim()) {
            "className must be non-blank and trimmed: '$className'"
        }
        require(!className.any { it.isWhitespace() || it == '/' }) {
            "className must not contain whitespace or '/': '$className'"
        }
    }

    val flattened: String
        get() = "$packageName/$className"
}

sealed interface ParsedComponentTarget {
    data class Exact(val component: NormalizedComponent) : ParsedComponentTarget
    data class PackageWildcard(val packageName: String) : ParsedComponentTarget
}

object ComponentInfoParser {
    private const val COMPONENT_INFO_PREFIX = "componentinfo{"
    private const val MAX_DRAWABLE_ID_LENGTH = 128
    private val DRAWABLE_ID_REGEX = Regex("^[A-Za-z0-9_][A-Za-z0-9_.\$]*$")

    fun parse(raw: String?): ParsedComponentTarget? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        val inner = if (asciiLowercase(trimmed).startsWith(COMPONENT_INFO_PREFIX)) {
            if (!trimmed.endsWith("}")) return null
            val body = trimmed.substring(COMPONENT_INFO_PREFIX.length, trimmed.length - 1).trim()
            if (body.contains('{') || body.contains('}')) return null
            body
        } else {
            if (trimmed.contains('{') || trimmed.contains('}')) return null
            trimmed
        }

        val slashIdx = inner.indexOf('/')
        if (slashIdx <= 0) return null
        if (inner.indexOf('/', slashIdx + 1) >= 0) return null

        val rawPkg = inner.substring(0, slashIdx).trim()
        if (rawPkg.isEmpty() ||
            rawPkg.startsWith(':') ||
            rawPkg.startsWith('.') ||
            rawPkg.contains("..") ||
            rawPkg.any { it.isWhitespace() || it == '{' || it == '}' || it == '/' }
        ) {
            return null
        }

        val rawCls = inner.substring(slashIdx + 1).trim()
        if (rawCls.isEmpty() || rawCls == "*") {
            return ParsedComponentTarget.PackageWildcard(rawPkg)
        }

        val expandedCls = if (rawCls.startsWith(".")) {
            if (rawCls.length == 1) return null
            "$rawPkg$rawCls"
        } else {
            rawCls
        }

        if (expandedCls.contains("..") ||
            expandedCls.any { it.isWhitespace() || it == '{' || it == '}' || it == '/' }
        ) {
            return null
        }

        return ParsedComponentTarget.Exact(
            NormalizedComponent(
                packageName = rawPkg,
                className = expandedCls,
            ),
        )
    }

    fun normalizeComponentOrNull(packageName: String, activityName: String?): NormalizedComponent? {
        val pkg = packageName.trim()
        val act = activityName?.trim().orEmpty()
        if (pkg.isEmpty() || act.isEmpty()) return null
        return (parse("$pkg/$act") as? ParsedComponentTarget.Exact)?.component
    }

    fun normalizeDrawableIdentifier(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        val lower = asciiLowercase(trimmed)
        val cleaned = when {
            lower.startsWith("@drawable/") -> trimmed.substring("@drawable/".length)
            lower.startsWith("drawable/") -> trimmed.substring("drawable/".length)
            lower.startsWith("@mipmap/") -> trimmed.substring("@mipmap/".length)
            lower.startsWith("mipmap/") -> trimmed.substring("mipmap/".length)
            else -> trimmed
        }.trim()

        if (cleaned.length !in 1..MAX_DRAWABLE_ID_LENGTH) return null
        if (cleaned.contains("..")) return null
        if (!DRAWABLE_ID_REGEX.matches(cleaned)) return null
        return cleaned
    }
}

data class IconPackInfo(
    val packageName: String,
    val label: String,
    val versionCode: Long = 0L,
) {
    init {
        require(packageName.isNotBlank() && packageName == packageName.trim()) {
            "packageName must be non-blank and trimmed: '$packageName'"
        }
        require(label.isNotBlank()) { "label must not be blank" }
        require(versionCode >= 0L) { "versionCode ($versionCode) must be >= 0" }
    }
}

enum class AppFilterXmlOrigin {
    NONE,
    RES_XML,
    ASSETS_XML,
    MERGED_RES_AND_ASSETS,
}

data class CalendarIconRule(
    val prefix: String,
) {
    init {
        require(ComponentInfoParser.normalizeDrawableIdentifier(prefix) == prefix) {
            "Calendar prefix must be a valid normalized drawable identifier: '$prefix'"
        }
    }
}

class AppFilterDefinition private constructor(
    val xmlOrigin: AppFilterXmlOrigin,
    val exactItems: Map<NormalizedComponent, String>,
    val wildcardPackageItems: Map<String, String>,
    val firstItemByPackage: Map<String, String>,
    val exactCalendars: Map<NormalizedComponent, CalendarIconRule>,
    val packageCalendars: Map<String, CalendarIconRule>,
    val iconBacks: List<String>,
    val iconMasks: List<String>,
    val iconUpons: List<String>,
    val scaleFactor: Float,
    val referencedDrawables: Set<String>,
) {
    init {
        require(scaleFactor.isFinite() && scaleFactor in MIN_SCALE_FACTOR..MAX_SCALE_FACTOR) {
            "scaleFactor ($scaleFactor) must be finite and in $MIN_SCALE_FACTOR..$MAX_SCALE_FACTOR"
        }
    }

    val hasCompositionLayers: Boolean
        get() = iconBacks.isNotEmpty() || iconMasks.isNotEmpty() || iconUpons.isNotEmpty()

    val isEmpty: Boolean
        get() = exactItems.isEmpty() &&
            wildcardPackageItems.isEmpty() &&
            exactCalendars.isEmpty() &&
            packageCalendars.isEmpty() &&
            !hasCompositionLayers

    fun matchesCalendar(packageName: String, activityName: String?): CalendarIconRule? {
        val norm = ComponentInfoParser.normalizeComponentOrNull(packageName, activityName)
        if (norm != null) {
            exactCalendars[norm]?.let { return it }
        }
        return packageCalendars[packageName.trim()]
    }

    fun resolveDedicatedDrawable(packageName: String, activityName: String?): String? {
        val norm = ComponentInfoParser.normalizeComponentOrNull(packageName, activityName)
        if (norm != null) {
            exactItems[norm]?.let { return it }
        }
        val pkg = packageName.trim()
        wildcardPackageItems[pkg]?.let { return it }
        return firstItemByPackage[pkg]
    }

    fun copy(
        xmlOrigin: AppFilterXmlOrigin = this.xmlOrigin,
        exactItems: Map<NormalizedComponent, String> = this.exactItems,
        wildcardPackageItems: Map<String, String> = this.wildcardPackageItems,
        firstItemByPackage: Map<String, String> = this.firstItemByPackage,
        exactCalendars: Map<NormalizedComponent, CalendarIconRule> = this.exactCalendars,
        packageCalendars: Map<String, CalendarIconRule> = this.packageCalendars,
        iconBacks: List<String> = this.iconBacks,
        iconMasks: List<String> = this.iconMasks,
        iconUpons: List<String> = this.iconUpons,
        scaleFactor: Float = this.scaleFactor,
        referencedDrawables: Set<String> = this.referencedDrawables,
    ): AppFilterDefinition = invoke(
        xmlOrigin = xmlOrigin,
        exactItems = exactItems,
        wildcardPackageItems = wildcardPackageItems,
        firstItemByPackage = firstItemByPackage,
        exactCalendars = exactCalendars,
        packageCalendars = packageCalendars,
        iconBacks = iconBacks,
        iconMasks = iconMasks,
        iconUpons = iconUpons,
        scaleFactor = scaleFactor,
        referencedDrawables = referencedDrawables,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AppFilterDefinition) return false
        return xmlOrigin == other.xmlOrigin &&
            exactItems == other.exactItems &&
            wildcardPackageItems == other.wildcardPackageItems &&
            firstItemByPackage == other.firstItemByPackage &&
            exactCalendars == other.exactCalendars &&
            packageCalendars == other.packageCalendars &&
            iconBacks == other.iconBacks &&
            iconMasks == other.iconMasks &&
            iconUpons == other.iconUpons &&
            scaleFactor == other.scaleFactor &&
            referencedDrawables == other.referencedDrawables
    }

    override fun hashCode(): Int {
        var result = xmlOrigin.hashCode()
        result = 31 * result + exactItems.hashCode()
        result = 31 * result + wildcardPackageItems.hashCode()
        result = 31 * result + firstItemByPackage.hashCode()
        result = 31 * result + exactCalendars.hashCode()
        result = 31 * result + packageCalendars.hashCode()
        result = 31 * result + iconBacks.hashCode()
        result = 31 * result + iconMasks.hashCode()
        result = 31 * result + iconUpons.hashCode()
        result = 31 * result + scaleFactor.hashCode()
        result = 31 * result + referencedDrawables.hashCode()
        return result
    }

    override fun toString(): String =
        "AppFilterDefinition(xmlOrigin=$xmlOrigin, exactItems=${exactItems.size}, " +
            "wildcardPackageItems=${wildcardPackageItems.size}, calendars=${exactCalendars.size + packageCalendars.size}, " +
            "iconBacks=${iconBacks.size}, iconMasks=${iconMasks.size}, iconUpons=${iconUpons.size}, " +
            "scaleFactor=$scaleFactor)"

    companion object {
        const val MIN_SCALE_FACTOR: Float = 0.10f
        const val MAX_SCALE_FACTOR: Float = 2.00f
        const val DEFAULT_SCALE_FACTOR: Float = 1.00f

        val EMPTY: AppFilterDefinition = invoke()

        operator fun invoke(
            xmlOrigin: AppFilterXmlOrigin = AppFilterXmlOrigin.NONE,
            exactItems: Map<NormalizedComponent, String> = emptyMap(),
            wildcardPackageItems: Map<String, String> = emptyMap(),
            firstItemByPackage: Map<String, String> = emptyMap(),
            exactCalendars: Map<NormalizedComponent, CalendarIconRule> = emptyMap(),
            packageCalendars: Map<String, CalendarIconRule> = emptyMap(),
            iconBacks: List<String> = emptyList(),
            iconMasks: List<String> = emptyList(),
            iconUpons: List<String> = emptyList(),
            scaleFactor: Float = DEFAULT_SCALE_FACTOR,
            referencedDrawables: Set<String> = emptySet(),
        ): AppFilterDefinition = AppFilterDefinition(
            xmlOrigin = xmlOrigin,
            exactItems = java.util.Map.copyOf(exactItems),
            wildcardPackageItems = java.util.Map.copyOf(wildcardPackageItems),
            firstItemByPackage = java.util.Map.copyOf(firstItemByPackage),
            exactCalendars = java.util.Map.copyOf(exactCalendars),
            packageCalendars = java.util.Map.copyOf(packageCalendars),
            iconBacks = java.util.List.copyOf(iconBacks),
            iconMasks = java.util.List.copyOf(iconMasks),
            iconUpons = java.util.List.copyOf(iconUpons),
            scaleFactor = scaleFactor,
            referencedDrawables = java.util.Set.copyOf(referencedDrawables),
        )
    }
}

sealed interface AppIconOverride {
    data class CustomPackDrawable(
        val packPackageName: String,
        val drawableName: String,
    ) : AppIconOverride {
        init {
            require(packPackageName.isNotBlank() && packPackageName == packPackageName.trim()) {
                "packPackageName must be non-blank and trimmed: '$packPackageName'"
            }
            require(ComponentInfoParser.normalizeDrawableIdentifier(drawableName) == drawableName) {
                "drawableName must be normalized: '$drawableName'"
            }
        }
    }

    data object ForceSystemDefault : AppIconOverride
}

class IconPackPersistedConfig private constructor(
    val activePackPackageName: String?,
    val themedMonochromeFallback: Boolean,
    val overrides: Map<NormalizedComponent, AppIconOverride>,
    val iconShape: IconShapeSpec,
    val legacyReshapeMode: LegacyIconReshapeMode,
) {
    init {
        require(
            activePackPackageName == null ||
                (activePackPackageName.isNotBlank() && activePackPackageName == activePackPackageName.trim()),
        ) {
            "activePackPackageName must be null or non-blank and trimmed"
        }
    }

    fun copy(
        activePackPackageName: String? = this.activePackPackageName,
        themedMonochromeFallback: Boolean = this.themedMonochromeFallback,
        overrides: Map<NormalizedComponent, AppIconOverride> = this.overrides,
        iconShape: IconShapeSpec = this.iconShape,
        legacyReshapeMode: LegacyIconReshapeMode = this.legacyReshapeMode,
    ): IconPackPersistedConfig = invoke(
        activePackPackageName = activePackPackageName,
        themedMonochromeFallback = themedMonochromeFallback,
        overrides = overrides,
        iconShape = iconShape,
        legacyReshapeMode = legacyReshapeMode,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IconPackPersistedConfig) return false
        return activePackPackageName == other.activePackPackageName &&
            themedMonochromeFallback == other.themedMonochromeFallback &&
            overrides == other.overrides &&
            iconShape == other.iconShape &&
            legacyReshapeMode == other.legacyReshapeMode
    }

    override fun hashCode(): Int {
        var result = activePackPackageName?.hashCode() ?: 0
        result = 31 * result + themedMonochromeFallback.hashCode()
        result = 31 * result + overrides.hashCode()
        result = 31 * result + iconShape.hashCode()
        result = 31 * result + legacyReshapeMode.hashCode()
        return result
    }

    override fun toString(): String =
        "IconPackPersistedConfig(activePackPackageName=$activePackPackageName, " +
            "themedMonochromeFallback=$themedMonochromeFallback, overrides=$overrides, " +
            "iconShape=${iconShape.cacheToken}, legacyReshapeMode=$legacyReshapeMode)"

    companion object {
        operator fun invoke(
            activePackPackageName: String? = null,
            themedMonochromeFallback: Boolean = false,
            overrides: Map<NormalizedComponent, AppIconOverride> = emptyMap(),
            iconShape: IconShapeSpec = IconShapeSpec.DEFAULT,
            legacyReshapeMode: LegacyIconReshapeMode = LegacyIconReshapeMode.OFF,
        ): IconPackPersistedConfig = IconPackPersistedConfig(
            activePackPackageName = activePackPackageName,
            themedMonochromeFallback = themedMonochromeFallback,
            overrides = java.util.Map.copyOf(overrides),
            iconShape = iconShape,
            legacyReshapeMode = legacyReshapeMode,
        )
    }
}

sealed interface IconPackMutationResult {
    data object Committed : IconPackMutationResult
    data class ValidationRejected(val reason: String) : IconPackMutationResult
    data class PersistenceFailed(val reason: String) : IconPackMutationResult
}

enum class IconResolutionOrigin {
    OVERRIDE_PACK_DRAWABLE,
    OVERRIDE_SYSTEM,
    PACK_CALENDAR,
    PACK_DEDICATED,
    PACK_MASK_COMPOSED,
    SYSTEM_FALLBACK,
}

enum class CacheHitTier {
    RAM_HIT,
    DISK_HIT,
    COLD_COMPUTED,
}

data class CachedAppIcon<TBitmap>(
    val bitmap: TBitmap,
    val accentColorArgb: Int,
    val resolutionOrigin: IconResolutionOrigin,
    val cacheTier: CacheHitTier,
    val overrideFallbackActive: Boolean = false,
    val widthPx: Int,
    val heightPx: Int,
) {
    init {
        require(widthPx > 0 && heightPx > 0) {
            "CachedAppIcon dimensions must be > 0: ${widthPx}x$heightPx"
        }
    }
}

data class MonochromePalette(
    val backgroundArgb: Int,
    val foregroundArgb: Int,
) {
    val cacheToken: String = formatPaletteHexToken(backgroundArgb, foregroundArgb)

    companion object {
        const val DEFAULT_LIGHT_BG_ARGB: Int = 0xFFDDE3EA.toInt()
        const val DEFAULT_LIGHT_FG_ARGB: Int = 0xFF1E3A5F.toInt()
        const val DEFAULT_DARK_BG_ARGB: Int = 0xFF233041.toInt()
        const val DEFAULT_DARK_FG_ARGB: Int = 0xFFC4DCFF.toInt()

        val DEFAULT_LIGHT: MonochromePalette = MonochromePalette(
            backgroundArgb = DEFAULT_LIGHT_BG_ARGB,
            foregroundArgb = DEFAULT_LIGHT_FG_ARGB,
        )

        val DEFAULT_DARK: MonochromePalette = MonochromePalette(
            backgroundArgb = DEFAULT_DARK_BG_ARGB,
            foregroundArgb = DEFAULT_DARK_FG_ARGB,
        )

        private fun formatPaletteHexToken(bg: Int, fg: Int): String {
            val digits = "0123456789abcdef"
            val out = CharArray(17)
            for (i in 0 until 8) {
                val shift = (7 - i) * 4
                out[i] = digits[(bg ushr shift) and 0x0F]
                out[9 + i] = digits[(fg ushr shift) and 0x0F]
            }
            out[8] = '_'
            return String(out)
        }
    }
}

data class IconResolveRequest(
    val packageName: String,
    val activityName: String? = null,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
) {
    init {
        require(userId >= 0) { "userId must be >= 0" }
    }
}

class PrewarmStructuralKey private constructor(
    val targets: Set<IconResolveRequest>,
    val activePackPackageName: String?,
    val activePackVersionCode: Long?,
    val themedMonochromeFallback: Boolean,
    val overrides: Map<NormalizedComponent, AppIconOverride>,
    val calendarTag: String,
    val activeMonochromePalette: MonochromePalette?,
    val iconShape: IconShapeSpec,
    val legacyReshapeMode: LegacyIconReshapeMode,
) {
    fun copy(
        targets: Set<IconResolveRequest> = this.targets,
        activePackPackageName: String? = this.activePackPackageName,
        activePackVersionCode: Long? = this.activePackVersionCode,
        themedMonochromeFallback: Boolean = this.themedMonochromeFallback,
        overrides: Map<NormalizedComponent, AppIconOverride> = this.overrides,
        calendarTag: String = this.calendarTag,
        activeMonochromePalette: MonochromePalette? = this.activeMonochromePalette,
        iconShape: IconShapeSpec = this.iconShape,
        legacyReshapeMode: LegacyIconReshapeMode = this.legacyReshapeMode,
    ): PrewarmStructuralKey = invoke(
        targets = targets,
        activePackPackageName = activePackPackageName,
        activePackVersionCode = activePackVersionCode,
        themedMonochromeFallback = themedMonochromeFallback,
        overrides = overrides,
        calendarTag = calendarTag,
        activeMonochromePalette = activeMonochromePalette,
        iconShape = iconShape,
        legacyReshapeMode = legacyReshapeMode,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PrewarmStructuralKey) return false
        return targets == other.targets &&
            activePackPackageName == other.activePackPackageName &&
            activePackVersionCode == other.activePackVersionCode &&
            themedMonochromeFallback == other.themedMonochromeFallback &&
            overrides == other.overrides &&
            calendarTag == other.calendarTag &&
            activeMonochromePalette == other.activeMonochromePalette &&
            iconShape == other.iconShape &&
            legacyReshapeMode == other.legacyReshapeMode
    }

    override fun hashCode(): Int {
        var result = targets.hashCode()
        result = 31 * result + (activePackPackageName?.hashCode() ?: 0)
        result = 31 * result + (activePackVersionCode?.hashCode() ?: 0)
        result = 31 * result + themedMonochromeFallback.hashCode()
        result = 31 * result + overrides.hashCode()
        result = 31 * result + calendarTag.hashCode()
        result = 31 * result + (activeMonochromePalette?.hashCode() ?: 0)
        result = 31 * result + iconShape.hashCode()
        result = 31 * result + legacyReshapeMode.hashCode()
        return result
    }

    override fun toString(): String =
        "PrewarmStructuralKey(targets=${targets.size}, activePack=$activePackPackageName, " +
            "ver=$activePackVersionCode, mono=$themedMonochromeFallback, overrides=${overrides.size}, " +
            "calendarTag=$calendarTag, palette=${activeMonochromePalette?.cacheToken}, " +
            "shape=${iconShape.cacheToken}, legacy=$legacyReshapeMode)"

    companion object {
        operator fun invoke(
            targets: Set<IconResolveRequest>,
            activePackPackageName: String?,
            activePackVersionCode: Long?,
            themedMonochromeFallback: Boolean,
            overrides: Map<NormalizedComponent, AppIconOverride>,
            calendarTag: String,
            activeMonochromePalette: MonochromePalette? = null,
            iconShape: IconShapeSpec = IconShapeSpec.DEFAULT,
            legacyReshapeMode: LegacyIconReshapeMode = LegacyIconReshapeMode.OFF,
        ): PrewarmStructuralKey = PrewarmStructuralKey(
            targets = java.util.Set.copyOf(targets),
            activePackPackageName = activePackPackageName,
            activePackVersionCode = activePackVersionCode,
            themedMonochromeFallback = themedMonochromeFallback,
            overrides = java.util.Map.copyOf(overrides),
            calendarTag = calendarTag,
            activeMonochromePalette = activeMonochromePalette,
            iconShape = iconShape,
            legacyReshapeMode = legacyReshapeMode,
        )
    }
}

data class IconCacheMetrics(
    val ramHits: Long = 0L,
    val ramMisses: Long = 0L,
    val ramEvictions: Long = 0L,
    val ramEntries: Int = 0,
    val ramBytes: Long = 0L,
    val diskHits: Long = 0L,
    val diskMisses: Long = 0L,
    val diskWrites: Long = 0L,
    val diskCorruptRecovered: Long = 0L,
    val uiThreadIoViolations: Long = 0L,
)

class IconPackRuntimeSnapshot private constructor(
    val isHydrated: Boolean,
    val isPersistenceDegraded: Boolean,
    val activePackPackageName: String?,
    val activePackInfo: IconPackInfo?,
    val installedPacks: List<IconPackInfo>,
    val themedMonochromeFallback: Boolean,
    val activeFilterXmlOrigin: AppFilterXmlOrigin,
    val activeFilterItemCount: Int,
    val activeFilterCalendarCount: Int,
    val activeFilterBackCount: Int,
    val hasActiveMask: Boolean,
    val hasActiveUpon: Boolean,
    val activeScaleFactor: Float,
    val searchableDrawableCount: Int,
    val overrides: Map<NormalizedComponent, AppIconOverride>,
    val resolvedAccentsByPackage: Map<String, Int>,
    val cacheMetrics: IconCacheMetrics,
    val generation: Long,
    val activeMonochromePalette: MonochromePalette?,
    val resolvedAccentsByApp: Map<AppProfileKey, Int>,
    val iconShape: IconShapeSpec,
    val legacyReshapeMode: LegacyIconReshapeMode,
) {
    fun copy(
        isHydrated: Boolean = this.isHydrated,
        isPersistenceDegraded: Boolean = this.isPersistenceDegraded,
        activePackPackageName: String? = this.activePackPackageName,
        activePackInfo: IconPackInfo? = this.activePackInfo,
        installedPacks: List<IconPackInfo> = this.installedPacks,
        themedMonochromeFallback: Boolean = this.themedMonochromeFallback,
        activeFilterXmlOrigin: AppFilterXmlOrigin = this.activeFilterXmlOrigin,
        activeFilterItemCount: Int = this.activeFilterItemCount,
        activeFilterCalendarCount: Int = this.activeFilterCalendarCount,
        activeFilterBackCount: Int = this.activeFilterBackCount,
        hasActiveMask: Boolean = this.hasActiveMask,
        hasActiveUpon: Boolean = this.hasActiveUpon,
        activeScaleFactor: Float = this.activeScaleFactor,
        searchableDrawableCount: Int = this.searchableDrawableCount,
        overrides: Map<NormalizedComponent, AppIconOverride> = this.overrides,
        resolvedAccentsByPackage: Map<String, Int> = this.resolvedAccentsByPackage,
        cacheMetrics: IconCacheMetrics = this.cacheMetrics,
        generation: Long = this.generation,
        activeMonochromePalette: MonochromePalette? = this.activeMonochromePalette,
        resolvedAccentsByApp: Map<AppProfileKey, Int> = this.resolvedAccentsByApp,
        iconShape: IconShapeSpec = this.iconShape,
        legacyReshapeMode: LegacyIconReshapeMode = this.legacyReshapeMode,
    ): IconPackRuntimeSnapshot = invoke(
        isHydrated = isHydrated,
        isPersistenceDegraded = isPersistenceDegraded,
        activePackPackageName = activePackPackageName,
        activePackInfo = activePackInfo,
        installedPacks = installedPacks,
        themedMonochromeFallback = themedMonochromeFallback,
        activeFilterXmlOrigin = activeFilterXmlOrigin,
        activeFilterItemCount = activeFilterItemCount,
        activeFilterCalendarCount = activeFilterCalendarCount,
        activeFilterBackCount = activeFilterBackCount,
        hasActiveMask = hasActiveMask,
        hasActiveUpon = hasActiveUpon,
        activeScaleFactor = activeScaleFactor,
        searchableDrawableCount = searchableDrawableCount,
        overrides = overrides,
        resolvedAccentsByPackage = resolvedAccentsByPackage,
        cacheMetrics = cacheMetrics,
        generation = generation,
        activeMonochromePalette = activeMonochromePalette,
        resolvedAccentsByApp = resolvedAccentsByApp,
        iconShape = iconShape,
        legacyReshapeMode = legacyReshapeMode,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IconPackRuntimeSnapshot) return false
        return isHydrated == other.isHydrated &&
            isPersistenceDegraded == other.isPersistenceDegraded &&
            activePackPackageName == other.activePackPackageName &&
            activePackInfo == other.activePackInfo &&
            installedPacks == other.installedPacks &&
            themedMonochromeFallback == other.themedMonochromeFallback &&
            activeFilterXmlOrigin == other.activeFilterXmlOrigin &&
            activeFilterItemCount == other.activeFilterItemCount &&
            activeFilterCalendarCount == other.activeFilterCalendarCount &&
            activeFilterBackCount == other.activeFilterBackCount &&
            hasActiveMask == other.hasActiveMask &&
            hasActiveUpon == other.hasActiveUpon &&
            activeScaleFactor == other.activeScaleFactor &&
            searchableDrawableCount == other.searchableDrawableCount &&
            overrides == other.overrides &&
            resolvedAccentsByPackage == other.resolvedAccentsByPackage &&
            resolvedAccentsByApp == other.resolvedAccentsByApp &&
            cacheMetrics == other.cacheMetrics &&
            generation == other.generation &&
            activeMonochromePalette == other.activeMonochromePalette &&
            iconShape == other.iconShape &&
            legacyReshapeMode == other.legacyReshapeMode
    }

    override fun hashCode(): Int {
        var result = isHydrated.hashCode()
        result = 31 * result + isPersistenceDegraded.hashCode()
        result = 31 * result + (activePackPackageName?.hashCode() ?: 0)
        result = 31 * result + (activePackInfo?.hashCode() ?: 0)
        result = 31 * result + installedPacks.hashCode()
        result = 31 * result + themedMonochromeFallback.hashCode()
        result = 31 * result + activeFilterXmlOrigin.hashCode()
        result = 31 * result + activeFilterItemCount
        result = 31 * result + activeFilterCalendarCount
        result = 31 * result + activeFilterBackCount
        result = 31 * result + hasActiveMask.hashCode()
        result = 31 * result + hasActiveUpon.hashCode()
        result = 31 * result + activeScaleFactor.hashCode()
        result = 31 * result + searchableDrawableCount
        result = 31 * result + overrides.hashCode()
        result = 31 * result + resolvedAccentsByPackage.hashCode()
        result = 31 * result + resolvedAccentsByApp.hashCode()
        result = 31 * result + cacheMetrics.hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + (activeMonochromePalette?.hashCode() ?: 0)
        result = 31 * result + iconShape.hashCode()
        result = 31 * result + legacyReshapeMode.hashCode()
        return result
    }

    override fun toString(): String =
        "IconPackRuntimeSnapshot(isHydrated=$isHydrated, activePack=$activePackPackageName, " +
            "installedPacks=${installedPacks.size}, overrides=${overrides.size}, " +
            "accents=${resolvedAccentsByApp.size}, palette=${activeMonochromePalette?.cacheToken}, " +
            "shape=${iconShape.cacheToken}, legacy=$legacyReshapeMode, generation=$generation)"

    companion object {
        operator fun invoke(
            isHydrated: Boolean = false,
            isPersistenceDegraded: Boolean = false,
            activePackPackageName: String? = null,
            activePackInfo: IconPackInfo? = null,
            installedPacks: List<IconPackInfo> = emptyList(),
            themedMonochromeFallback: Boolean = false,
            activeFilterXmlOrigin: AppFilterXmlOrigin = AppFilterXmlOrigin.NONE,
            activeFilterItemCount: Int = 0,
            activeFilterCalendarCount: Int = 0,
            activeFilterBackCount: Int = 0,
            hasActiveMask: Boolean = false,
            hasActiveUpon: Boolean = false,
            activeScaleFactor: Float = AppFilterDefinition.DEFAULT_SCALE_FACTOR,
            searchableDrawableCount: Int = 0,
            overrides: Map<NormalizedComponent, AppIconOverride> = emptyMap(),
            resolvedAccentsByPackage: Map<String, Int> = emptyMap(),
            cacheMetrics: IconCacheMetrics = IconCacheMetrics(),
            generation: Long = 0L,
            activeMonochromePalette: MonochromePalette? = null,
            resolvedAccentsByApp: Map<AppProfileKey, Int> = emptyMap(),
            iconShape: IconShapeSpec = IconShapeSpec.DEFAULT,
            legacyReshapeMode: LegacyIconReshapeMode = LegacyIconReshapeMode.OFF,
        ): IconPackRuntimeSnapshot = IconPackRuntimeSnapshot(
            isHydrated = isHydrated,
            isPersistenceDegraded = isPersistenceDegraded,
            activePackPackageName = activePackPackageName,
            activePackInfo = activePackInfo,
            installedPacks = java.util.List.copyOf(installedPacks),
            themedMonochromeFallback = themedMonochromeFallback,
            activeFilterXmlOrigin = activeFilterXmlOrigin,
            activeFilterItemCount = activeFilterItemCount,
            activeFilterCalendarCount = activeFilterCalendarCount,
            activeFilterBackCount = activeFilterBackCount,
            hasActiveMask = hasActiveMask,
            hasActiveUpon = hasActiveUpon,
            activeScaleFactor = activeScaleFactor,
            searchableDrawableCount = searchableDrawableCount,
            overrides = java.util.Map.copyOf(overrides),
            resolvedAccentsByPackage = java.util.Map.copyOf(resolvedAccentsByPackage),
            cacheMetrics = cacheMetrics,
            generation = generation,
            activeMonochromePalette = activeMonochromePalette,
            resolvedAccentsByApp = java.util.Map.copyOf(resolvedAccentsByApp),
            iconShape = iconShape,
            legacyReshapeMode = legacyReshapeMode,
        )
    }
}
