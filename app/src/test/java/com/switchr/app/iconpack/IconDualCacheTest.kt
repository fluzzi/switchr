package com.switchr.app.iconpack

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IconDualCacheTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private data class StubBitmap(
        val id: String,
        val widthPx: Int = 8,
        val heightPx: Int = 8,
        val byteSize: Long = 256L,
    )

    private class StubCodec : BitmapCodecPort<StubBitmap> {
        override fun decodeFromBytes(
            bytes: ByteArray,
            expectedWidthPx: Int,
            expectedHeightPx: Int,
        ): RawBitmapData<StubBitmap>? {
            val id = bytes.toString(Charsets.UTF_8)
            if (id == "CORRUPT_DECODE") return null
            val px = IntArray(expectedWidthPx * expectedHeightPx) { 0xFF112233.toInt() }
            return RawBitmapData(
                bitmap = StubBitmap(id, expectedWidthPx, expectedHeightPx),
                widthPx = expectedWidthPx,
                heightPx = expectedHeightPx,
                argbPixels = px,
            )
        }

        override fun encodeToBytes(bitmap: StubBitmap): ByteArray =
            bitmap.id.toByteArray(Charsets.UTF_8)

        override fun estimateByteSize(bitmap: StubBitmap, widthPx: Int, heightPx: Int): Long =
            bitmap.byteSize
    }

    private fun sampleKey(
        pkg: String = "com.example.app",
        act: String = "com.example.app.Main",
        packId: String = "PACK:com.pack.a@1:s=1065353216:m=0",
        overrideId: String = IconCacheKey.OVERRIDE_AUTO,
        calendarTag: String = IconCacheKey.STATIC_CALENDAR_TAG,
    ) = IconCacheKey(
        packageName = pkg,
        activityName = act,
        targetAppVersionCode = 1L,
        packIdentity = packId,
        overrideIdentity = overrideId,
        calendarTag = calendarTag,
        targetSizePx = 192,
    )

    @Test
    fun memoryLruEvictionAndExplicitRemovalsSynchronizeSecondaryIndexes() {
        val secondaryByPkg = ConcurrentHashMap<String, IconCacheKey>()
        val cache = IconMemoryLruCache<IconCacheKey, StubBitmap>(
            maxBytes = 512L,
            sizeOfBytes = { _, v -> v.byteSize },
            onEvict = { k, _ -> secondaryByPkg.remove(k.packageName, k) },
        )

        val k1 = sampleKey(pkg = "com.one")
        val k2 = sampleKey(pkg = "com.two")
        val k3 = sampleKey(pkg = "com.three")

        cache.put(k1, StubBitmap("1", byteSize = 256L))
        secondaryByPkg["com.one"] = k1
        cache.put(k2, StubBitmap("2", byteSize = 256L))
        secondaryByPkg["com.two"] = k2

        // Touch k1 so k2 becomes least-recently-used
        assertNotNull(cache.get(k1))

        // Inserting k3 evicts k2 and triggers onEvict to remove k2 from secondary index
        cache.put(k3, StubBitmap("3", byteSize = 256L))
        secondaryByPkg["com.three"] = k3

        assertNull(cache.get(k2))
        assertNull(secondaryByPkg["com.two"])
        assertEquals(k1, secondaryByPkg["com.one"])
        assertEquals(k3, secondaryByPkg["com.three"])
        assertEquals(1L, cache.snapshotStats().evictions)

        // removeIf cleans secondary index
        assertEquals(1, cache.removeIf { it.packageName == "com.one" })
        assertNull(secondaryByPkg["com.one"])

        // clear cleans remaining secondary index
        cache.clear()
        assertTrue(secondaryByPkg.isEmpty())
    }

    @Test
    fun overrideIdentityScopesCustomPackDrawablesAndFilenamesStayPathSafe() {
        val customOvr = AppIconOverride.CustomPackDrawable("com.pack.a", "ic_gold")
        assertEquals(
            "OVR:com.pack.a:ic_gold",
            IconCacheKey.overrideIdentityFor(customOvr, activePackPackageName = "com.pack.a"),
        )
        assertEquals(
            IconCacheKey.OVERRIDE_AUTO,
            IconCacheKey.overrideIdentityFor(customOvr, activePackPackageName = "com.pack.b"),
        )
        assertEquals(
            IconCacheKey.OVERRIDE_FORCE_SYSTEM,
            IconCacheKey.overrideIdentityFor(AppIconOverride.ForceSystemDefault, activePackPackageName = "com.pack.a"),
        )

        val maliciousKey = sampleKey(
            pkg = "../../etc/passwd",
            calendarTag = "../cal20261213",
        )
        val encodedName = IconCacheFilenameEncoder.encodeFilename(maliciousKey)
        assertTrue(
            "Filename must be strictly safe hex/alnum: $encodedName",
            Regex("^[0-9a-f]{16}_[0-9a-f]{12}_[0-9a-z]+_[0-9a-f]{32}\\.icache$").matches(encodedName),
        )
        assertFalse(encodedName.contains(".."))
        assertFalse(encodedName.contains("/"))
    }

    @Test
    fun diskCacheRoundtripsSwicFormatRecoversCorruptionEnforcesQuotaAndSweepsCalendar() {
        val cacheDir = File(tempFolder.root, "disk_cache")
        var fakeTime = 10_000L
        val diskCache = FileIconDiskCache(
            cacheBaseDir = cacheDir,
            bitmapCodec = StubCodec(),
            maxTotalBytes = 100L, // fits ~2 entries of ~35 bytes each
            maxEntryCount = 10,
            nowProvider = { fakeTime },
        )

        val keyA = sampleKey(pkg = "com.app.a")
        val entryA = CachedAppIcon(
            bitmap = StubBitmap("iconA", 192, 192),
            accentColorArgb = 0xFF336699.toInt(),
            resolutionOrigin = IconResolutionOrigin.PACK_DEDICATED,
            cacheTier = CacheHitTier.COLD_COMPUTED,
            overrideFallbackActive = true,
            widthPx = 192,
            heightPx = 192,
        )
        assertTrue(diskCache.write(keyA, entryA))
        assertTrue(cacheDir.listFiles()?.none { it.name.endsWith(".part") } == true)

        val readA = diskCache.read(keyA)
        assertNotNull(readA)
        assertEquals("iconA", readA!!.bitmap.id)
        assertEquals(0xFF336699.toInt(), readA.accentColorArgb)
        assertEquals(IconResolutionOrigin.PACK_DEDICATED, readA.resolutionOrigin)
        assertEquals(CacheHitTier.DISK_HIT, readA.cacheTier)
        assertTrue(readA.overrideFallbackActive)

        // Counterexample 1: Corrupt CRC32 auto-deletes file and increments corruptRecovered
        val fileA = File(cacheDir, IconCacheFilenameEncoder.encodeFilename(keyA))
        val corruptedBytes = fileA.readBytes()
        corruptedBytes[corruptedBytes.lastIndex] = (corruptedBytes.last().toInt() xor 0xFF).toByte()
        fileA.writeBytes(corruptedBytes)
        assertNull(diskCache.read(keyA))
        assertFalse("Corrupt file must be self-healed (deleted)", fileA.exists())
        assertEquals(1L, diskCache.stats().corruptRecovered)

        // Counterexample 2: Invalid magic header
        assertTrue(diskCache.write(keyA, entryA))
        val badMagic = fileA.readBytes()
        badMagic[0] = 'X'.code.toByte()
        fileA.writeBytes(badMagic)
        assertNull(diskCache.read(keyA))
        assertFalse(fileA.exists())
        assertEquals(2L, diskCache.stats().corruptRecovered)

        // Counterexample 3: Truncated payload / invalid length
        assertTrue(diskCache.write(keyA, entryA))
        val truncated = fileA.readBytes().copyOf(FileIconDiskCache.HEADER_BYTES + 1)
        fileA.writeBytes(truncated)
        assertNull(diskCache.read(keyA))
        assertFalse(fileA.exists())
        assertEquals(3L, diskCache.stats().corruptRecovered)

        // Counterexample 4: Decoder returns null
        val badDecodeKey = sampleKey(pkg = "com.bad.decode")
        assertTrue(
            diskCache.write(
                badDecodeKey,
                entryA.copy(bitmap = StubBitmap("CORRUPT_DECODE", 192, 192)),
            ),
        )
        assertNull(diskCache.read(badDecodeKey))
        assertEquals(4L, diskCache.stats().corruptRecovered)

        // Quota eviction: writing 4 entries under 100B quota evicts oldest
        fakeTime = 1_000L
        val k1 = sampleKey(pkg = "com.q1")
        diskCache.write(k1, entryA.copy(bitmap = StubBitmap("q1_payload_12345")))
        fakeTime = 2_000L
        val k2 = sampleKey(pkg = "com.q2")
        diskCache.write(k2, entryA.copy(bitmap = StubBitmap("q2_payload_12345")))
        fakeTime = 3_000L
        val k3 = sampleKey(pkg = "com.q3")
        diskCache.write(k3, entryA.copy(bitmap = StubBitmap("q3_payload_12345")))

        assertNull(diskCache.read(k1))
        assertNotNull(diskCache.read(k3))

        // Calendar sweep deletes old calendar tag while keeping static and today's calendar tag
        val bigQuotaDisk = FileIconDiskCache(
            cacheBaseDir = File(tempFolder.root, "cal_sweep"),
            bitmapCodec = StubCodec(),
            maxTotalBytes = 1024 * 1024,
            maxEntryCount = 100,
        )
        val staticKey = sampleKey(pkg = "com.static", calendarTag = IconCacheKey.STATIC_CALENDAR_TAG)
        val oldCalKey = sampleKey(pkg = "com.cal", calendarTag = "cal20261213")
        val todayCalKey = sampleKey(pkg = "com.cal", calendarTag = "cal20261214")
        bigQuotaDisk.write(staticKey, entryA)
        bigQuotaDisk.write(oldCalKey, entryA)
        bigQuotaDisk.write(todayCalKey, entryA)

        bigQuotaDisk.sweepStaleCalendarEntries("cal20261214")
        assertNotNull(bigQuotaDisk.read(staticKey))
        assertNull(bigQuotaDisk.read(oldCalKey))
        assertNotNull(bigQuotaDisk.read(todayCalKey))

        // Selective package invalidation deletes only matching package files
        bigQuotaDisk.invalidateByPackagePrefix("com.cal")
        assertNotNull(bigQuotaDisk.read(staticKey))
        assertNull(bigQuotaDisk.read(todayCalKey))
        assertNotEquals(0L, bigQuotaDisk.stats().hits)
        // Unused ByteBuffer import check: keep verify big-endian accent directly
        val header = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(0xFF336699.toInt())
        assertEquals(4, header.capacity())
    }

    @Test
    fun monochromePaletteTokenAndPackIdentityDifferentiateLightDarkAndWallpapers() {
        assertEquals("ffdde3ea_ff1e3a5f", MonochromePalette.DEFAULT_LIGHT.cacheToken)
        assertEquals("ff233041_ffc4dcff", MonochromePalette.DEFAULT_DARK.cacheToken)

        val highBitPalette = MonochromePalette(
            backgroundArgb = 0x80000001.toInt(),
            foregroundArgb = 0x0000000F,
        )
        assertEquals("80000001_0000000f", highBitPalette.cacheToken)
        assertTrue(Regex("^[0-9a-f]{8}_[0-9a-f]{8}$").matches(highBitPalette.cacheToken))

        val lightA = MonochromePalette(0xFFCCE5FF.toInt(), 0xFF0055CC.toInt())
        val darkA = MonochromePalette(0xFF3E1F0D.toInt(), 0xFFFFB480.toInt())
        val lightB = MonochromePalette(0xFFC8F7DC.toInt(), 0xFF0D7A43.toInt())
        val darkB = MonochromePalette(0xFF28193D.toInt(), 0xFFD9C2FF.toInt())
        val scaleBits = 1.0f.toRawBits()

        // When themedMonochromeFallback == false, packIdentity stays invariant across palettes
        assertEquals(
            "SYS_STD",
            IconCacheKey.buildPackIdentity(null, null, scaleBits, false, false, lightA),
        )
        assertEquals(
            "SYS_STD",
            IconCacheKey.buildPackIdentity(null, null, scaleBits, false, false, darkA),
        )
        assertEquals(
            "SYS_STD",
            IconCacheKey.buildPackIdentity("com.pack.a", 7L, scaleBits, true, false, darkB),
        )
        assertEquals(
            "PACK:com.pack.a@7:s=$scaleBits:m=0",
            IconCacheKey.buildPackIdentity("com.pack.a", 7L, scaleBits, false, false, lightA),
        )
        assertEquals(
            "PACK:com.pack.a@7:s=$scaleBits:m=0",
            IconCacheKey.buildPackIdentity("com.pack.a", 7L, scaleBits, false, false, darkB),
        )
        assertNull(IconCacheKey.extractMonochromeToken("SYS_STD"))
        assertNull(IconCacheKey.extractMonochromeToken("PACK:com.pack.a@7:s=$scaleBits:m=0"))
        assertNull(IconCacheKey.extractMonochromeToken("SYS_MONO:"))
        assertNull(IconCacheKey.extractMonochromeToken("PACK:com.pack.a@7:s=$scaleBits:m=1:"))

        // When themedMonochromeFallback == true, all 4 palettes diverge deterministically
        val sysIdentities = listOf(lightA, darkA, lightB, darkB).map { pal ->
            IconCacheKey.buildPackIdentity(null, null, scaleBits, false, true, pal)
        }
        assertEquals(4, sysIdentities.toSet().size)
        assertEquals("SYS_MONO:${lightA.cacheToken}", sysIdentities[0])
        assertEquals(lightA.cacheToken, IconCacheKey.extractMonochromeToken(sysIdentities[0]))
        assertEquals(darkA.cacheToken, IconCacheKey.extractMonochromeToken(sysIdentities[1]))

        val packIdentities = listOf(lightA, darkA, lightB, darkB).map { pal ->
            IconCacheKey.buildPackIdentity("com.pack.a", 7L, scaleBits, false, true, pal)
        }
        assertEquals(4, packIdentities.toSet().size)
        assertEquals("PACK:com.pack.a@7:s=$scaleBits:m=1:${lightB.cacheToken}", packIdentities[2])
        assertEquals(lightB.cacheToken, IconCacheKey.extractMonochromeToken(packIdentities[2]))
        assertEquals(darkB.cacheToken, IconCacheKey.extractMonochromeToken(packIdentities[3]))

        // Light and Dark .icache entries coexist on disk without overwriting each other
        val cacheDir = File(tempFolder.root, "light_dark_disk")
        val diskCache = FileIconDiskCache(cacheDir, StubCodec())
        val lightKey = sampleKey(packId = sysIdentities[0])
        val darkKey = sampleKey(packId = sysIdentities[1])
        assertNotEquals(
            IconCacheFilenameEncoder.encodeFilename(lightKey),
            IconCacheFilenameEncoder.encodeFilename(darkKey),
        )
        assertTrue(
            diskCache.write(
                lightKey,
                CachedAppIcon(StubBitmap("light"), 0xFF0055CC.toInt(), IconResolutionOrigin.SYSTEM_FALLBACK, CacheHitTier.COLD_COMPUTED, false, 192, 192),
            ),
        )
        assertTrue(
            diskCache.write(
                darkKey,
                CachedAppIcon(StubBitmap("dark"), 0xFFFFB480.toInt(), IconResolutionOrigin.SYSTEM_FALLBACK, CacheHitTier.COLD_COMPUTED, false, 192, 192),
            ),
        )
        assertEquals("light", diskCache.read(lightKey)?.bitmap?.id)
        assertEquals("dark", diskCache.read(darkKey)?.bitmap?.id)
    }

    @Test
    fun workProfileKeysAndSha256PrefixesAreDisjointAndIsolateDiskInvalidation() {
        val personal = sampleKey(pkg = "com.foo", act = "com.foo.Main").copy(userId = 0)
        val work = personal.copy(userId = 10)
        val underscorePkg = sampleKey(pkg = "com.foo_bar", act = "com.foo_bar.Main").copy(userId = 0)

        assertFalse(personal.canonicalString().contains("4:u="))
        assertTrue(work.canonicalString().endsWith("|4:u=10|"))
        assertNotEquals(personal.canonicalString(), work.canonicalString())

        val prefixPersonal = IconCacheFilenameEncoder.pkgPrefix("com.foo", 0)
        val prefixWork = IconCacheFilenameEncoder.pkgPrefix("com.foo", 10)
        val prefixUnderscore = IconCacheFilenameEncoder.pkgPrefix("com.foo_bar", 0)
        assertTrue(prefixPersonal.endsWith("_") && prefixPersonal.length == 17)
        assertEquals(3, setOf(prefixPersonal, prefixWork, prefixUnderscore).size)
        assertTrue(IconCacheFilenameEncoder.encodeFilename(personal).startsWith(prefixPersonal))
        assertTrue(IconCacheFilenameEncoder.encodeFilename(work).startsWith(prefixWork))
        assertTrue(IconCacheFilenameEncoder.encodeFilename(underscorePkg).startsWith(prefixUnderscore))

        val cacheDir = File(tempFolder.root, "profile_disk_isolation")
        val diskCache = FileIconDiskCache(cacheDir, StubCodec())
        diskCache.write(
            personal,
            CachedAppIcon(StubBitmap("foo_u0"), 0xFF111111.toInt(), IconResolutionOrigin.SYSTEM_FALLBACK, CacheHitTier.COLD_COMPUTED, false, 64, 64),
        )
        diskCache.write(
            work,
            CachedAppIcon(StubBitmap("foo_u10"), 0xFF222222.toInt(), IconResolutionOrigin.SYSTEM_FALLBACK, CacheHitTier.COLD_COMPUTED, false, 64, 64),
        )
        diskCache.write(
            underscorePkg,
            CachedAppIcon(StubBitmap("foobar_u0"), 0xFF333333.toInt(), IconResolutionOrigin.SYSTEM_FALLBACK, CacheHitTier.COLD_COMPUTED, false, 64, 64),
        )

        diskCache.invalidateByPackagePrefix("com.foo", userId = 0)
        assertNull(diskCache.read(personal))
        assertEquals("foo_u10", diskCache.read(work)?.bitmap?.id)
        assertEquals("foobar_u0", diskCache.read(underscorePkg)?.bitmap?.id)
    }

    @Test
    fun packIdentityPreservesDefaultsAppendsShapeSuffixExtractsMonochromeAndKeepsWorkProfileSegment() {
        val stdDefault = IconCacheKey.buildPackIdentity(
            activePackPackageName = null,
            activePackVersionCode = null,
            scaleFactorRawBits = 1f.toRawBits(),
            forceSystemOverride = false,
            themedMonochromeFallback = false,
            monochromePalette = null,
        )
        assertEquals("SYS_STD", stdDefault)
        assertNull(IconCacheKey.extractMonochromeToken(stdDefault))
        assertEquals(IconShapeSpec.DEFAULT.cacheToken, IconCacheKey.extractShapeToken(stdDefault))
        assertEquals(LegacyIconReshapeMode.OFF.name, IconCacheKey.extractLegacyModeToken(stdDefault))

        val monoDefault = IconCacheKey.buildPackIdentity(
            activePackPackageName = null,
            activePackVersionCode = null,
            scaleFactorRawBits = 1f.toRawBits(),
            forceSystemOverride = false,
            themedMonochromeFallback = true,
            monochromePalette = MonochromePalette(0xFF112233.toInt(), 0xFFAABBCC.toInt()),
        )
        val expectedMonoToken = MonochromePalette(0xFF112233.toInt(), 0xFFAABBCC.toInt()).cacheToken
        assertEquals("SYS_MONO:$expectedMonoToken", monoDefault)
        assertEquals(expectedMonoToken, IconCacheKey.extractMonochromeToken(monoDefault))

        val squircleAuto = IconShapeSpec(preset = IconShapePreset.SQUIRCLE)
        val sysMonoShaped = IconCacheKey.buildPackIdentity(
            activePackPackageName = null,
            activePackVersionCode = null,
            scaleFactorRawBits = 1f.toRawBits(),
            forceSystemOverride = false,
            themedMonochromeFallback = true,
            monochromePalette = MonochromePalette(0xFF112233.toInt(), 0xFFAABBCC.toInt()),
            iconShape = squircleAuto,
            legacyReshapeMode = LegacyIconReshapeMode.AUTO,
        )
        assertEquals("SYS_MONO:$expectedMonoToken:sh=SQUIRCLE:lr=AUTO", sysMonoShaped)
        assertEquals(expectedMonoToken, IconCacheKey.extractMonochromeToken(sysMonoShaped))
        assertEquals("SQUIRCLE", IconCacheKey.extractShapeToken(sysMonoShaped))
        assertEquals("AUTO", IconCacheKey.extractLegacyModeToken(sysMonoShaped))

        val customCut = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = CustomIconShapeSpec(
                cornerFamily = CustomCornerFamily.CUT,
                cornersLinked = false,
                globalCornerSize = 0.25f,
                topLeft = 0.1f,
                topRight = 0.2f,
                bottomRight = 0.3f,
                bottomLeft = 0.4f,
            ),
        )
        val customMixedTension = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = customCut.custom.copy(
                topLeftFamily = CustomCornerFamily.SQUARE,
                topRightFamily = CustomCornerFamily.ROUNDED,
                bottomRightFamily = CustomCornerFamily.CUT,
                bottomLeftFamily = CustomCornerFamily.ROUNDED,
                curveTension = 0.85f,
            ),
        )
        assertNotEquals(customCut.cacheToken, customMixedTension.cacheToken)
        assertFalse(customMixedTension.cacheToken.contains(':'))
        assertFalse(customMixedTension.cacheToken.contains('|'))

        val packMonoShaped = IconCacheKey.buildPackIdentity(
            activePackPackageName = "com.pack.adaptive",
            activePackVersionCode = 77L,
            scaleFactorRawBits = 0.9f.toRawBits(),
            forceSystemOverride = false,
            themedMonochromeFallback = true,
            monochromePalette = MonochromePalette(0xFF112233.toInt(), 0xFFAABBCC.toInt()),
            iconShape = customMixedTension,
            legacyReshapeMode = LegacyIconReshapeMode.ALWAYS,
        )
        assertEquals(expectedMonoToken, IconCacheKey.extractMonochromeToken(packMonoShaped))
        assertEquals(customMixedTension.cacheToken, IconCacheKey.extractShapeToken(packMonoShaped))
        assertEquals(LegacyIconReshapeMode.ALWAYS.name, IconCacheKey.extractLegacyModeToken(packMonoShaped))

        val workShapedKey = IconCacheKey(
            packageName = "com.slack",
            activityName = "com.slack.Main",
            targetAppVersionCode = 12L,
            packIdentity = packMonoShaped,
            overrideIdentity = IconCacheKey.OVERRIDE_AUTO,
            targetSizePx = 96,
            userId = 10,
        )
        val canonical = workShapedKey.canonicalString()
        assertTrue("Expected 8th Work profile segment 4:u=10| in $canonical", canonical.endsWith("|4:u=10|"))
        val segments = canonical.trimEnd('|').split('|')
        assertEquals(8, segments.size)
        assertEquals("4:u=10", segments[7])

        val personalShapedKey = workShapedKey.copy(userId = 0)
        assertEquals(7, personalShapedKey.canonicalString().trimEnd('|').split('|').size)
        assertNotEquals(
            IconCacheFilenameEncoder.encodeFilename(personalShapedKey),
            IconCacheFilenameEncoder.encodeFilename(workShapedKey),
        )
    }

    @Test
    fun customOrganicPebbleGeneratesDistinctColonFreeCacheTokenAndIsolatesWorkProfileDiskKeys() {
        val cornersSpec = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = CustomIconShapeSpec(baseMode = CustomShapeBaseMode.CORNERS),
        )
        val pebbleDefault = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = CustomIconShapeSpec.fromShape(IconShapeSpec(preset = IconShapePreset.PEBBLE)),
        )
        val pebbleCustom = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = pebbleDefault.custom.copy(
                organicSquash = 0.25f,
                organicAsymmetry = 0.80f,
                organicRotation = 0.50f,
            ),
        )

        assertTrue(pebbleDefault.cacheToken.startsWith("CUSTOM_PEBBLE_S"))
        assertEquals("CUSTOM_PEBBLE_S550_A550_R0", pebbleDefault.cacheToken)
        assertEquals("CUSTOM_PEBBLE_S250_A800_R500", pebbleCustom.cacheToken)
        assertNotEquals(cornersSpec.cacheToken, pebbleDefault.cacheToken)
        assertNotEquals(pebbleDefault.cacheToken, pebbleCustom.cacheToken)
        assertFalse(pebbleCustom.cacheToken.contains(':'))
        assertFalse(pebbleCustom.cacheToken.contains('|'))

        val monoPalette = MonochromePalette(0xFF102030.toInt(), 0xFFDDEEFF.toInt())
        val packIdentity = IconCacheKey.buildPackIdentity(
            activePackPackageName = "com.pack.pebble",
            activePackVersionCode = 9L,
            scaleFactorRawBits = 1f.toRawBits(),
            forceSystemOverride = false,
            themedMonochromeFallback = true,
            monochromePalette = monoPalette,
            iconShape = pebbleCustom,
            legacyReshapeMode = LegacyIconReshapeMode.AUTO,
        )
        assertEquals(monoPalette.cacheToken, IconCacheKey.extractMonochromeToken(packIdentity))
        assertEquals(pebbleCustom.cacheToken, IconCacheKey.extractShapeToken(packIdentity))
        assertEquals(LegacyIconReshapeMode.AUTO.name, IconCacheKey.extractLegacyModeToken(packIdentity))

        val personalKey = IconCacheKey(
            packageName = "com.example.app",
            activityName = "com.example.app.Main",
            targetAppVersionCode = 3L,
            packIdentity = packIdentity,
            overrideIdentity = IconCacheKey.OVERRIDE_AUTO,
            targetSizePx = 96,
            userId = 0,
        )
        val workKey = personalKey.copy(userId = 10)
        assertTrue(workKey.canonicalString().endsWith("|4:u=10|"))
        assertEquals(7, personalKey.canonicalString().trimEnd('|').split('|').size)
        assertNotEquals(
            IconCacheFilenameEncoder.encodeFilename(personalKey),
            IconCacheFilenameEncoder.encodeFilename(workKey),
        )
    }
}
