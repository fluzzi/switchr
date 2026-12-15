package com.switchr.app.iconpack

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.switchr.app.model.AppProfileKey
import com.switchr.app.mru.AndroidHomePackageResolver
import com.switchr.app.mru.AndroidUserHandleBridge
import com.switchr.app.service.SwitchrAccessibilityService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/**
 * Process-wide singleton providing the single Icon Pack DataStore and [IconPackRepository].
 * Publishes snapshots unidirectionally to [SwitchrAccessibilityService.iconPackRuntimeHub]
 * so the service companion graph never retains Context, Bitmap, Drawable, or repository references.
 */
object SwitchrIconPackStoreProvider {
    private const val TAG = "SwitchrIconPackStore"
    private const val DATASTORE_DIR = "datastore"
    private const val DATASTORE_FILE_NAME = "switchr_icon_packs.preferences_pb"
    private const val DISK_CACHE_DIR_NAME = "icon_pack_cache_v1"

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var sharedDataStore: DataStore<Preferences>? = null

    @Volatile
    private var sharedRepository: IconPackRepository<Bitmap>? = null

    fun getOrCreateRepository(context: Context): IconPackRepository<Bitmap> {
        sharedRepository?.let { return it }
        return synchronized(this) {
            sharedRepository?.let { return it }
            val appContext = context.applicationContext ?: context
            val ownPackage = runCatching { appContext.packageName }
                .getOrDefault(IconPackRepository.DEFAULT_OWN_PACKAGE_NAME)
            val dataStoreFile = File(File(appContext.filesDir, DATASTORE_DIR), DATASTORE_FILE_NAME)
            val dataStore = sharedDataStore ?: createFileBackedIconPackDataStore(
                file = dataStoreFile,
                scope = repoScope,
            ).also { sharedDataStore = it }

            val homeResolver = AndroidHomePackageResolver(appContext, ownPackage)
            val codec = AndroidBitmapPngCodec()
            val diskCache = FileIconDiskCache(
                cacheBaseDir = File(appContext.cacheDir, DISK_CACHE_DIR_NAME),
                bitmapCodec = codec,
                onErrorLogger = { message, error -> Log.e(TAG, message, error) },
            )

            val repository = IconPackRepository(
                ownPackageName = ownPackage,
                packGateway = AndroidExternalIconPackGateway(appContext, homeResolver, ownPackage),
                systemGateway = AndroidSystemAppIconGateway(appContext),
                bitmapCodec = codec,
                iconCompositor = AndroidCanvasIconCompositor(),
                persistence = DataStoreIconPackPersistence(dataStore),
                diskCache = diskCache,
                homePackagesProvider = { homeResolver.queryHomePackages() },
                calendarDayProvider = CalendarDayProvider.SystemCalendarDayProvider,
                mainThreadCheck = MainThreadCheck { Looper.myLooper() == Looper.getMainLooper() },
                repositoryScope = repoScope,
                ioDispatcher = Dispatchers.IO,
                computeDispatcher = Dispatchers.Default,
                onSnapshotPublished = { snapshot ->
                    SwitchrAccessibilityService.iconPackRuntimeHub.publishSnapshot(snapshot)
                },
                onErrorLogger = { message, error -> Log.e(TAG, message, error) },
            )
            sharedRepository = repository
            repository
        }
    }
}

internal class AndroidXmlPullTagReader(
    private val openParser: () -> XmlResourceParser?,
) : AppFilterTagReader {

    override fun forEachStartTag(consumer: (AppFilterTagEvent) -> Unit) {
        val parser = openParser() ?: return
        var pendingScale: AppFilterTagEvent? = null
        try {
            var eventType = parser.eventType
            var emittedTags = 0
            while (eventType != XmlPullParser.END_DOCUMENT &&
                emittedTags < LenientRawXmlTagReader.MAX_TAG_COUNT
            ) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        pendingScale?.let { scaleEv ->
                            emittedTags++
                            consumer(scaleEv)
                            pendingScale = null
                        }
                        val rawName = parser.name
                        if (rawName != null &&
                            rawName.length <= LenientRawXmlTagReader.MAX_ATTRIBUTE_CHARS
                        ) {
                            val attrCount = parser.attributeCount.coerceAtLeast(0)
                            val attrs = LinkedHashMap<String, String>(attrCount)
                            for (i in 0 until attrCount) {
                                val attrName = parser.getAttributeName(i) ?: continue
                                val attrVal = parser.getAttributeValue(i) ?: continue
                                if (attrName.length <= LenientRawXmlTagReader.MAX_ATTRIBUTE_CHARS &&
                                    attrVal.length <= LenientRawXmlTagReader.MAX_ATTRIBUTE_CHARS
                                ) {
                                    attrs[asciiLowercase(attrName)] = attrVal
                                }
                            }
                            if (asciiLowercase(rawName) == "scale" &&
                                !attrs.containsKey("factor") &&
                                !attrs.containsKey("value")
                            ) {
                                pendingScale = AppFilterTagEvent(
                                    name = rawName,
                                    attributes = attrs,
                                    inlineText = null,
                                )
                            } else {
                                emittedTags++
                                consumer(AppFilterTagEvent(name = rawName, attributes = attrs))
                            }
                        }
                    }

                    XmlPullParser.TEXT -> {
                        val scale = pendingScale
                        if (scale != null) {
                            val text = parser.text
                            if (text != null && text.length <= LenientRawXmlTagReader.MAX_ATTRIBUTE_CHARS) {
                                val trimmed = text.trim()
                                if (trimmed.isNotEmpty()) {
                                    pendingScale = scale.copy(inlineText = trimmed)
                                }
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        val scale = pendingScale
                        if (scale != null) {
                            emittedTags++
                            consumer(scale)
                            pendingScale = null
                        }
                    }
                }
                eventType = try {
                    parser.next()
                } catch (_: XmlPullParserException) {
                    break
                } catch (_: IOException) {
                    break
                }
            }
            pendingScale?.let { scaleEv ->
                if (emittedTags < LenientRawXmlTagReader.MAX_TAG_COUNT) {
                    consumer(scaleEv)
                }
            }
        } catch (_: XmlPullParserException) {
            // Preserve valid tags read before AXML failure
        } catch (_: IOException) {
            // Preserve valid tags read before AXML failure
        } finally {
            runCatching { parser.close() }
        }
    }
}

internal object AndroidDrawableRasterizer {
    fun rasterize(
        drawable: Drawable,
        targetSizePx: Int,
    ): RawBitmapData<Bitmap>? {
        if (targetSizePx <= 0) return null
        val bitmap = Bitmap.createBitmap(targetSizePx, targetSizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val working = drawable.constantState?.newDrawable()?.mutate() ?: drawable.mutate()
        working.setBounds(0, 0, targetSizePx, targetSizePx)
        working.draw(canvas)
        val pixels = IntArray(targetSizePx * targetSizePx)
        bitmap.getPixels(pixels, 0, targetSizePx, 0, 0, targetSizePx, targetSizePx)
        return RawBitmapData(
            bitmap = bitmap,
            widthPx = targetSizePx,
            heightPx = targetSizePx,
            argbPixels = pixels,
        )
    }
}

internal class AndroidBitmapPngCodec : BitmapCodecPort<Bitmap> {
    override fun decodeFromBytes(
        bytes: ByteArray,
        expectedWidthPx: Int,
        expectedHeightPx: Int,
    ): RawBitmapData<Bitmap>? {
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val bitmap = if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            val converted = decoded.copy(Bitmap.Config.ARGB_8888, false)
            decoded.recycle()
            converted ?: return null
        }
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) {
            bitmap.recycle()
            return null
        }
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return RawBitmapData(
            bitmap = bitmap,
            widthPx = w,
            heightPx = h,
            argbPixels = pixels,
        )
    }

    override fun encodeToBytes(bitmap: Bitmap): ByteArray? =
        ByteArrayOutputStream(8192).use { out ->
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                out.toByteArray()
            } else {
                null
            }
        }

    override fun estimateByteSize(
        bitmap: Bitmap,
        widthPx: Int,
        heightPx: Int,
    ): Long {
        val alloc = runCatching { bitmap.allocationByteCount.toLong() }.getOrDefault(0L)
        return maxOf(alloc, widthPx.toLong() * heightPx.toLong() * 4L)
    }
}

internal class AndroidCanvasIconCompositor : IconCompositorPort<Bitmap> {
    override fun compose(
        plan: IconCompositionPlan,
        baseIcon: RawBitmapData<Bitmap>,
        iconBack: RawBitmapData<Bitmap>?,
        iconMask: RawBitmapData<Bitmap>?,
        iconUpon: RawBitmapData<Bitmap>?,
    ): RawBitmapData<Bitmap> {
        val size = plan.targetSizePx
        val outBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        var layerSaveCount: Int? = null
        val dstRect = Rect()

        for (step in plan.steps) {
            when (step) {
                is IconCompositionStep.DrawIconBack -> {
                    iconBack?.let {
                        dstRect.set(step.bounds.left, step.bounds.top, step.bounds.right, step.bounds.bottom)
                        canvas.drawBitmap(it.bitmap, null, dstRect, paint)
                    }
                }

                IconCompositionStep.BeginIsolatedLayer -> {
                    layerSaveCount = canvas.saveLayer(0f, 0f, size.toFloat(), size.toFloat(), null)
                }

                is IconCompositionStep.DrawBaseApp -> {
                    dstRect.set(step.bounds.left, step.bounds.top, step.bounds.right, step.bounds.bottom)
                    canvas.drawBitmap(baseIcon.bitmap, null, dstRect, paint)
                }

                is IconCompositionStep.ApplyIconMask -> {
                    iconMask?.let {
                        maskPaint.xfermode = PorterDuffXfermode(
                            when (step.blendOp) {
                                MaskBlendOp.DST_OUT -> PorterDuff.Mode.DST_OUT
                                MaskBlendOp.DST_IN -> PorterDuff.Mode.DST_IN
                            },
                        )
                        dstRect.set(step.bounds.left, step.bounds.top, step.bounds.right, step.bounds.bottom)
                        canvas.drawBitmap(it.bitmap, null, dstRect, maskPaint)
                        maskPaint.xfermode = null
                    }
                }

                IconCompositionStep.EndIsolatedLayer -> {
                    layerSaveCount?.let { count ->
                        canvas.restoreToCount(count)
                        layerSaveCount = null
                    }
                }

                is IconCompositionStep.DrawIconUpon -> {
                    iconUpon?.let {
                        dstRect.set(step.bounds.left, step.bounds.top, step.bounds.right, step.bounds.bottom)
                        canvas.drawBitmap(it.bitmap, null, dstRect, paint)
                    }
                }
            }
        }
        layerSaveCount?.let { canvas.restoreToCount(it) }

        val pixels = IntArray(size * size)
        outBitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        return RawBitmapData(
            bitmap = outBitmap,
            widthPx = size,
            heightPx = size,
            argbPixels = pixels,
        )
    }
}

internal class AndroidExternalIconPackGateway(
    private val appContext: Context,
    private val homeResolver: AndroidHomePackageResolver,
    private val ownPackageName: String,
) : ExternalIconPackGateway<Bitmap> {

    override fun discoverInstalledIconPacks(): List<IconPackInfo> {
        val pm = runCatching { appContext.packageManager }.getOrNull() ?: return emptyList()
        val excludedHome = runCatching { homeResolver.queryHomePackages() }.getOrDefault(emptySet())
        val discovered = LinkedHashMap<String, IconPackInfo>()

        val queries = ArrayList<Intent>(ICON_PACK_QUERY_TOKENS.size * 2)
        for (token in ICON_PACK_QUERY_TOKENS) {
            queries += Intent(token)
            queries += Intent(Intent.ACTION_MAIN).addCategory(token)
        }

        for (intent in queries) {
            val resolveInfos: List<ResolveInfo> = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(
                        intent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                }
            }.getOrDefault(emptyList())

            for (info in resolveInfos) {
                runCatching {
                    val pkg = info.activityInfo?.packageName?.trim()?.takeIf { it.isNotEmpty() }
                        ?: return@runCatching
                    if (pkg == ownPackageName || pkg in excludedHome || pkg in discovered) {
                        return@runCatching
                    }
                    val label = runCatching { info.loadLabel(pm)?.toString()?.trim() }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?: pkg
                    val versionCode = getPackVersionCode(pkg) ?: 0L
                    discovered[pkg] = IconPackInfo(
                        packageName = pkg,
                        label = label,
                        versionCode = versionCode,
                    )
                }
            }
        }

        return discovered.values.sortedWith(
            compareBy<IconPackInfo> { asciiLowercase(it.label) }.thenBy { it.packageName },
        )
    }

    override fun getPackVersionCode(packPackageName: String): Long? = runCatching {
        val pm = appContext.packageManager ?: return@runCatching null
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packPackageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packPackageName, 0)
        }
        info.longVersionCode
    }.getOrNull()

    override fun loadAppFilter(packPackageName: String): AppFilterDefinition {
        val res = getPackResources(packPackageName) ?: return AppFilterDefinition.EMPTY

        val resXmlId = runCatching {
            res.getIdentifier("appfilter", "xml", packPackageName)
        }.getOrDefault(0)
        val primary = if (resXmlId != 0) {
            runCatching {
                AppFilterParser.parseAppFilter(
                    reader = AndroidXmlPullTagReader { res.getXml(resXmlId) },
                    xmlOrigin = AppFilterXmlOrigin.RES_XML,
                )
            }.getOrDefault(AppFilterDefinition.EMPTY)
        } else {
            AppFilterDefinition.EMPTY
        }

        val supplemental = runCatching {
            res.assets.open("appfilter.xml").use { stream ->
                AppFilterParser.parseAppFilter(
                    reader = LenientRawXmlTagReader(stream),
                    xmlOrigin = AppFilterXmlOrigin.ASSETS_XML,
                )
            }
        }.getOrDefault(AppFilterDefinition.EMPTY)

        return AppFilterParser.mergeSupplemental(primary, supplemental)
    }

    override fun loadSearchableDrawableCatalog(
        packPackageName: String,
        appFilter: AppFilterDefinition,
    ): Set<String> {
        val result = LinkedHashSet<String>(appFilter.referencedDrawables)
        val res = getPackResources(packPackageName) ?: return java.util.Set.copyOf(result)

        val resXmlId = runCatching {
            res.getIdentifier("drawable", "xml", packPackageName)
        }.getOrDefault(0)
        if (resXmlId != 0) {
            runCatching {
                AppFilterParser.parseDrawableCatalog(AndroidXmlPullTagReader { res.getXml(resXmlId) })
            }.getOrNull()?.let(result::addAll)
        }

        runCatching {
            res.assets.open("drawable.xml").use { stream ->
                AppFilterParser.parseDrawableCatalog(LenientRawXmlTagReader(stream))
            }
        }.getOrNull()?.let(result::addAll)

        return java.util.Set.copyOf(result)
    }

    override fun hasPackDrawable(
        packPackageName: String,
        drawableName: String,
    ): Boolean {
        val safeName = ComponentInfoParser.normalizeDrawableIdentifier(drawableName) ?: return false
        val res = getPackResources(packPackageName) ?: return false
        return resolveDrawableId(res, packPackageName, safeName) != 0
    }

    override fun loadPackDrawable(
        packPackageName: String,
        drawableName: String,
        targetSizePx: Int,
    ): RawBitmapData<Bitmap>? {
        val safeName = ComponentInfoParser.normalizeDrawableIdentifier(drawableName) ?: return null
        val res = getPackResources(packPackageName) ?: return null
        val resId = resolveDrawableId(res, packPackageName, safeName)
        if (resId == 0) return null

        val drawable = runCatching {
            res.getDrawableForDensity(resId, DisplayMetrics.DENSITY_XXXHIGH, null)
                ?: res.getDrawable(resId, null)
        }.getOrNull() ?: return null

        return AndroidDrawableRasterizer.rasterize(drawable, targetSizePx)
    }

    private fun getPackResources(packPackageName: String): Resources? = runCatching {
        appContext.packageManager?.getResourcesForApplication(packPackageName)
    }.getOrNull()

    private fun resolveDrawableId(
        res: Resources,
        packPackageName: String,
        safeName: String,
    ): Int {
        val drawableId = runCatching {
            res.getIdentifier(safeName, "drawable", packPackageName)
        }.getOrDefault(0)
        if (drawableId != 0) return drawableId

        return runCatching {
            res.getIdentifier(safeName, "mipmap", packPackageName)
        }.getOrDefault(0)
    }
}

internal class AndroidSystemAppIconGateway(
    private val appContext: Context,
) : SystemAppIconGateway<Bitmap> {

    override fun getInstalledAppVersionCode(packageName: String): Long? = runCatching {
        val pm = appContext.packageManager ?: return@runCatching null
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, 0)
        }
        info.longVersionCode
    }.getOrNull()

    override fun resolveMonochromePalette(): MonochromePalette {
        val isNight = isSystemInNightMode()
        return if (isNight) {
            val bg = runCatching {
                appContext.getColor(android.R.color.system_accent1_800)
            }.getOrDefault(MonochromePalette.DEFAULT_DARK_BG_ARGB) or OPAQUE_ALPHA_MASK
            val fg = runCatching {
                appContext.getColor(android.R.color.system_accent1_200)
            }.getOrDefault(MonochromePalette.DEFAULT_DARK_FG_ARGB) or OPAQUE_ALPHA_MASK
            MonochromePalette(backgroundArgb = bg, foregroundArgb = fg)
        } else {
            val bg = runCatching {
                appContext.getColor(android.R.color.system_accent1_100)
            }.getOrDefault(MonochromePalette.DEFAULT_LIGHT_BG_ARGB) or OPAQUE_ALPHA_MASK
            val fg = runCatching {
                appContext.getColor(android.R.color.system_accent1_700)
            }.getOrDefault(MonochromePalette.DEFAULT_LIGHT_FG_ARGB) or OPAQUE_ALPHA_MASK
            MonochromePalette(backgroundArgb = bg, foregroundArgb = fg)
        }
    }

    override fun loadSystemAppIcon(
        packageName: String,
        activityName: String?,
        targetSizePx: Int,
        preferMonochrome: Boolean,
        monochromePalette: MonochromePalette?,
    ): RawBitmapData<Bitmap>? = loadSystemAppIcon(
        packageName = packageName,
        activityName = activityName,
        targetSizePx = targetSizePx,
        preferMonochrome = preferMonochrome,
        monochromePalette = monochromePalette,
        userId = AndroidUserHandleBridge.myUserId(),
    )

    override fun loadSystemAppIcon(
        packageName: String,
        activityName: String?,
        targetSizePx: Int,
        preferMonochrome: Boolean,
        monochromePalette: MonochromePalette?,
        userId: Int,
    ): RawBitmapData<Bitmap>? {
        val pm = runCatching { appContext.packageManager }.getOrNull() ?: return null
        val normComp = ComponentInfoParser.normalizeComponentOrNull(packageName, activityName)
        val myUserId = AndroidUserHandleBridge.myUserId()

        if (userId != myUserId) {
            val targetHandle = AndroidUserHandleBridge.findUserHandle(appContext, userId) ?: return null
            val launcherApps = runCatching {
                appContext.getSystemService(LauncherApps::class.java)
            }.getOrNull() ?: return null
            val activities = runCatching {
                launcherApps.getActivityList(packageName, targetHandle)
            }.getOrNull().orEmpty()
            val chosen = if (normComp != null) {
                activities.firstOrNull { it.componentName.className == normComp.className }
                    ?: activities.firstOrNull()
            } else {
                activities.firstOrNull()
            } ?: return null

            val unbadged = runCatching { chosen.getIcon(DisplayMetrics.DENSITY_XXXHIGH) }.getOrNull()
            val drawable = if (unbadged != null) {
                val styled = maybeApplyMonochrome(unbadged, preferMonochrome, monochromePalette)
                runCatching { pm.getUserBadgedIcon(styled, targetHandle) }.getOrNull()
                    ?: runCatching { chosen.getBadgedIcon(DisplayMetrics.DENSITY_XXXHIGH) }.getOrNull()
                    ?: styled
            } else {
                runCatching { chosen.getBadgedIcon(DisplayMetrics.DENSITY_XXXHIGH) }.getOrNull() ?: return null
            }
            return AndroidDrawableRasterizer.rasterize(drawable, targetSizePx)
        }

        val rawDrawable: Drawable = runCatching {
            if (normComp != null) {
                pm.getActivityIcon(ComponentName(normComp.packageName, normComp.className))
            } else {
                pm.getApplicationIcon(packageName)
            }
        }.getOrElse {
            runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
        } ?: return null

        val themedOrBaseDrawable = maybeApplyMonochrome(rawDrawable, preferMonochrome, monochromePalette)
        return AndroidDrawableRasterizer.rasterize(themedOrBaseDrawable, targetSizePx)
    }

    override fun applyUserBadgeIfNeeded(
        raw: RawBitmapData<Bitmap>,
        userId: Int,
    ): RawBitmapData<Bitmap> {
        val myUserId = AndroidUserHandleBridge.myUserId()
        if (userId < 0 || userId == AppProfileKey.PERSONAL_USER_ID || userId == myUserId) {
            return raw
        }
        val targetHandle = AndroidUserHandleBridge.findUserHandle(appContext, userId) ?: return raw
        val pm = runCatching { appContext.packageManager }.getOrNull() ?: return raw
        val baseDrawable = BitmapDrawable(appContext.resources, raw.bitmap)
        val badgedDrawable = runCatching { pm.getUserBadgedIcon(baseDrawable, targetHandle) }.getOrNull()
            ?: return raw
        return AndroidDrawableRasterizer.rasterize(
            badgedDrawable,
            raw.widthPx.coerceAtLeast(raw.heightPx),
        ) ?: raw
    }

    private fun maybeApplyMonochrome(
        rawDrawable: Drawable,
        preferMonochrome: Boolean,
        monochromePalette: MonochromePalette?,
    ): Drawable = if (preferMonochrome &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        rawDrawable is AdaptiveIconDrawable
    ) {
        val mono = rawDrawable.monochrome
        if (mono != null) {
            val palette = monochromePalette ?: resolveMonochromePalette()
            val tintedFg = mono.constantState?.newDrawable()?.mutate() ?: mono.mutate()
            tintedFg.setTint(palette.foregroundArgb)
            AdaptiveIconDrawable(ColorDrawable(palette.backgroundArgb), tintedFg)
        } else {
            rawDrawable
        }
    } else {
        rawDrawable
    }

    private fun isSystemInNightMode(): Boolean {
        val appNight = runCatching {
            appContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }.getOrNull()
        if (appNight == Configuration.UI_MODE_NIGHT_YES) return true
        if (appNight == Configuration.UI_MODE_NIGHT_NO) return false

        val sysNight = runCatching {
            Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }.getOrNull()
        return sysNight == Configuration.UI_MODE_NIGHT_YES
    }

    private companion object {
        const val OPAQUE_ALPHA_MASK: Int = 0xFF000000.toInt()
    }
}
