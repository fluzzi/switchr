package com.switchr.app.iconpack

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppFilterParserTest {

    @Test
    fun parsesAllStandardComponentInfoVariantsCalendarsMasksAndScales() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!-- Sample appfilter -->
            <resources>
                <iconback img="back_default" img2="back_two" img1="back_one" img10="back_ten" />
                <iconmask img1="mask_circle" />
                <iconupon img1="upon_gloss" />
                <scale factor="0.78" />
                <item component="ComponentInfo{com.example.one/com.example.one.MainActivity}" drawable="ic_one" />
                <item component="ComponentInfo{com.example.two/.MainActivity}" drawable="@drawable/ic_two" />
                <item component="com.example.three/com.example.three.Entry" drawable="drawable/ic_three" />
                <item component="com.example.four/.Entry" drawable="ic_four" />
                <item component="ComponentInfo{com.example.wild/*}" drawable="ic_wild" />
                <item component="ComponentInfo{com.example.one/com.example.one.MainActivity}" drawable="ic_one_duplicate" />
                <calendar component="ComponentInfo{com.google.android.calendar/com.android.calendar.AllInOneActivity}" prefix="calendar_" />
                <calendar component="ComponentInfo{com.example.cal/*}" prefix="cal_day_" />
            </resources>
        """.trimIndent()

        val parsed = AppFilterParser.parseAppFilter(
            reader = LenientRawXmlTagReader(xml),
            xmlOrigin = AppFilterXmlOrigin.ASSETS_XML,
        )

        assertEquals(AppFilterXmlOrigin.ASSETS_XML, parsed.xmlOrigin)
        assertEquals(0.78f, parsed.scaleFactor, 0.0001f)
        assertEquals(listOf("back_default", "back_one", "back_two", "back_ten"), parsed.iconBacks)
        assertEquals(listOf("mask_circle"), parsed.iconMasks)
        assertEquals(listOf("upon_gloss"), parsed.iconUpons)

        // First occurrence wins for duplicates; all ComponentInfo variants normalize properly
        assertEquals(
            "ic_one",
            parsed.resolveDedicatedDrawable("com.example.one", "com.example.one.MainActivity"),
        )
        assertEquals(
            "ic_two",
            parsed.resolveDedicatedDrawable("com.example.two", ".MainActivity"),
        )
        assertEquals(
            "ic_three",
            parsed.resolveDedicatedDrawable("com.example.three", "com.example.three.Entry"),
        )
        assertEquals(
            "ic_four",
            parsed.resolveDedicatedDrawable("com.example.four", "com.example.four.Entry"),
        )
        assertEquals(
            "ic_wild",
            parsed.resolveDedicatedDrawable("com.example.wild", "com.example.wild.AnyActivity"),
        )
        assertEquals(
            CalendarIconRule("calendar_"),
            parsed.matchesCalendar("com.google.android.calendar", "com.android.calendar.AllInOneActivity"),
        )
        assertEquals(
            CalendarIconRule("cal_day_"),
            parsed.matchesCalendar("com.example.cal", null),
        )
        assertTrue(parsed.hasCompositionLayers)
    }

    @Test
    fun rejectsMalformedComponentInfoAndPathTraversalIdentifiers() {
        // Missing closing brace, bad dot prefixes, path traversal
        assertNull(ComponentInfoParser.parse("ComponentInfo{com.app/.Main"))
        assertNull(ComponentInfoParser.parse("ComponentInfo{com.app/.Main}}"))
        assertNull(ComponentInfoParser.parse("com.app/."))
        assertNull(ComponentInfoParser.parse(".bad.pkg/Main"))
        assertNull(ComponentInfoParser.parse(":bad/Main"))
        assertNull(ComponentInfoParser.parse("com..evil/Main"))
        assertNull(ComponentInfoParser.parse("com.app/com.app..Evil"))
        assertNull(ComponentInfoParser.parse("no_slash"))
        assertNull(ComponentInfoParser.parse("   "))
        assertNull(ComponentInfoParser.parse(null))

        assertEquals(
            ParsedComponentTarget.PackageWildcard("com.app"),
            ComponentInfoParser.parse("ComponentInfo{com.app/}"),
        )
        assertEquals(
            ParsedComponentTarget.Exact(NormalizedComponent("com.app", "com.app.Main")),
            ComponentInfoParser.parse("  componentinfo{ com.app / .Main }  "),
        )

        // Hardened drawable identifier normalization
        assertNull(ComponentInfoParser.normalizeDrawableIdentifier("../evil"))
        assertNull(ComponentInfoParser.normalizeDrawableIdentifier("foo..bar"))
        assertNull(ComponentInfoParser.normalizeDrawableIdentifier(".hidden"))
        assertNull(ComponentInfoParser.normalizeDrawableIdentifier("\$secret"))
        assertNull(ComponentInfoParser.normalizeDrawableIdentifier("sub/path_icon"))
        assertNull(ComponentInfoParser.normalizeDrawableIdentifier("has spaces"))
        assertNull(ComponentInfoParser.normalizeDrawableIdentifier("a".repeat(129)))
        assertEquals("ic_valid_1.0\$alt", ComponentInfoParser.normalizeDrawableIdentifier("@drawable/ic_valid_1.0\$alt"))
    }

    @Test
    fun lenientReaderToleratesMalformedXmlUnescapedAmpersandsBomAndEofTruncation() {
        val body = """
            <resources>
                <scale>0.68</scale>
                <item component="ComponentInfo{com.ok.first/.Main}" drawable="ic_first" />
                <item component="ComponentInfo{com.unescaped/.Main}" title="AT&T & Rock&amp;Roll" drawable="ic_amp" />
                <item component="ComponentInfo{com.broken.unclosed/.Main}" drawable="ic_broken"
                <item component="ComponentInfo{com.unclosed.quote/.Main}" drawable="unclosed_val
                <item component="ComponentInfo{com.ok.after/.Main}" drawable="ic_after" />
                <item component="ComponentInfo{com.eof.truncated/.Main}" drawable="trunc
        """.trimIndent()

        // Prepend UTF-8 BOM
        val utf8BomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            body.toByteArray(StandardCharsets.UTF_8)

        val parsed = AppFilterParser.parseAppFilter(
            reader = LenientRawXmlTagReader(ByteArrayInputStream(utf8BomBytes)),
            xmlOrigin = AppFilterXmlOrigin.ASSETS_XML,
        )
        assertEquals(0.68f, parsed.scaleFactor, 0.0001f)
        assertEquals("ic_first", parsed.resolveDedicatedDrawable("com.ok.first", ".Main"))
        assertEquals("ic_amp", parsed.resolveDedicatedDrawable("com.unescaped", ".Main"))
        assertEquals("ic_after", parsed.resolveDedicatedDrawable("com.ok.after", ".Main"))
        assertNull(parsed.resolveDedicatedDrawable("com.eof.truncated", ".Main"))

        // UTF-16LE BOM support
        val utf16Body = """<resources><item component="ComponentInfo{com.utf16/.Main}" drawable="ic_utf16"/></resources>"""
        val utf16Bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            utf16Body.toByteArray(StandardCharsets.UTF_16LE)
        val parsedUtf16 = AppFilterParser.parseAppFilter(
            reader = LenientRawXmlTagReader(ByteArrayInputStream(utf16Bytes)),
            xmlOrigin = AppFilterXmlOrigin.ASSETS_XML,
        )
        assertEquals("ic_utf16", parsedUtf16.resolveDedicatedDrawable("com.utf16", ".Main"))
    }

    @Test
    fun enforcesAntiDosBoundsAndMergesSupplementalWithoutOverwritingPrimary() {
        // 1. Oversized attribute > MAX_ATTRIBUTE_CHARS is dropped while neighboring valid items survive
        val hugeDrawable = "x".repeat(LenientRawXmlTagReader.MAX_ATTRIBUTE_CHARS + 50)
        val oversizedXml = """
            <resources>
                <item component="ComponentInfo{com.huge/.Main}" drawable="$hugeDrawable" />
                <item component="ComponentInfo{com.normal/.Main}" drawable="ic_normal" />
            </resources>
        """.trimIndent()
        val parsedOversized = AppFilterParser.parseAppFilter(
            reader = LenientRawXmlTagReader(oversizedXml),
            xmlOrigin = AppFilterXmlOrigin.ASSETS_XML,
        )
        assertNull(parsedOversized.resolveDedicatedDrawable("com.huge", ".Main"))
        assertEquals("ic_normal", parsedOversized.resolveDedicatedDrawable("com.normal", ".Main"))

        // 2. Bounded byte limit stops infinite / huge stream cleanly
        val infiniteStream = object : InputStream() {
            private val chunk = """<item component="ComponentInfo{com.loop/.Main}" drawable="ic_loop" />"""
                .toByteArray(StandardCharsets.UTF_8)
            private var pos = 0
            override fun read(): Int {
                val b = chunk[pos % chunk.size].toInt() and 0xFF
                pos++
                return b
            }
        }
        var seenCount = 0
        LenientRawXmlTagReader(
            inputStreamFactory = { infiniteStream },
            maxRawBytes = 4096L,
            maxTagCount = 10_000,
        ).forEachStartTag { seenCount++ }
        assertTrue("Expected bounded reader to stop within byte cap, saw=$seenCount", seenCount in 1..100)

        // 3. maxTagCount cap stops cleanly
        val manyTagsXml = buildString {
            append("<resources>")
            repeat(50) { idx ->
                append("""<item component="ComponentInfo{com.app$idx/.Main}" drawable="ic_$idx"/>""")
            }
            append("</resources>")
        }
        var tagCapSeen = 0
        LenientRawXmlTagReader(
            rawXmlText = manyTagsXml,
            maxTagCount = 5,
        ).forEachStartTag { tagCapSeen++ }
        assertEquals(5, tagCapSeen)

        // 4. Supplemental merge preserves primary mapping and adds missing ones + drawable.xml catalog
        val primary = AppFilterParser.parseAppFilter(
            reader = LenientRawXmlTagReader("""<resources><scale value="0.80"/><item component="com.a/.Main" drawable="ic_primary"/></resources>"""),
            xmlOrigin = AppFilterXmlOrigin.RES_XML,
        )
        val supplemental = AppFilterParser.parseAppFilter(
            reader = LenientRawXmlTagReader(
                """<resources><scale factor="0.50"/><item component="com.a/.Main" drawable="ic_override_attempt"/><item component="com.b/.Main" drawable="ic_b"/></resources>""",
            ),
            xmlOrigin = AppFilterXmlOrigin.ASSETS_XML,
        )
        val merged = AppFilterParser.mergeSupplemental(primary, supplemental)
        assertEquals(AppFilterXmlOrigin.MERGED_RES_AND_ASSETS, merged.xmlOrigin)
        assertEquals("ic_primary", merged.resolveDedicatedDrawable("com.a", ".Main"))
        assertEquals("ic_b", merged.resolveDedicatedDrawable("com.b", ".Main"))
        assertEquals(0.80f, merged.scaleFactor, 0.0001f)

        val catalog = AppFilterParser.parseDrawableCatalog(
            LenientRawXmlTagReader("""<resources><item drawable="alt_one"/><item name="alt_two"/><item drawable="../bad"/></resources>"""),
        )
        assertEquals(setOf("alt_one", "alt_two"), catalog)
        assertFalse(merged.isEmpty)
        assertNotNull(merged)
    }
}
