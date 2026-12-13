package com.switchr.app.iconpack

import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackInputStream
import java.io.Reader
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

data class AppFilterTagEvent(
    val name: String,
    val attributes: Map<String, String>,
    val inlineText: String? = null,
)

fun interface AppFilterTagReader {
    fun forEachStartTag(consumer: (AppFilterTagEvent) -> Unit)
}

/**
 * Bounded, streaming, crash-free XML reader for untrusted APK assets (`assets/appfilter.xml`,
 * `assets/drawable.xml`). Enforces hard memory/CPU caps (16 MiB, 100k tags, 512 chars/token),
 * handles UTF-8/UTF-16 BOM, tolerates unescaped '&', unclosed quotes/tags, and EOF truncation.
 */
class LenientRawXmlTagReader(
    private val inputStreamFactory: () -> InputStream,
    private val maxRawBytes: Long = MAX_RAW_XML_BYTES,
    private val maxTagCount: Int = MAX_TAG_COUNT,
    private val maxAttributeChars: Int = MAX_ATTRIBUTE_CHARS,
) : AppFilterTagReader {

    constructor(
        inputStream: InputStream,
        maxRawBytes: Long = MAX_RAW_XML_BYTES,
        maxTagCount: Int = MAX_TAG_COUNT,
        maxAttributeChars: Int = MAX_ATTRIBUTE_CHARS,
    ) : this(
        inputStreamFactory = { inputStream },
        maxRawBytes = maxRawBytes,
        maxTagCount = maxTagCount,
        maxAttributeChars = maxAttributeChars,
    )

    constructor(
        rawXmlText: String,
        maxRawBytes: Long = MAX_RAW_XML_BYTES,
        maxTagCount: Int = MAX_TAG_COUNT,
        maxAttributeChars: Int = MAX_ATTRIBUTE_CHARS,
    ) : this(
        inputStreamFactory = { ByteArrayInputStream(rawXmlText.toByteArray(StandardCharsets.UTF_8)) },
        maxRawBytes = maxRawBytes,
        maxTagCount = maxTagCount,
        maxAttributeChars = maxAttributeChars,
    )

    private class BoundedInputStream(
        delegate: InputStream,
        private val maxBytes: Long,
    ) : FilterInputStream(delegate) {
        private var bytesRead: Long = 0L

        override fun read(): Int {
            if (bytesRead >= maxBytes) return -1
            val b = super.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val remaining = maxBytes - bytesRead
            if (remaining <= 0L) return -1
            val capped = minOf(len.toLong(), remaining).toInt()
            val count = super.read(b, off, capped)
            if (count > 0) bytesRead += count
            return count
        }
    }

    private class CharCursor(private val reader: Reader) {
        private var hasPushback: Boolean = false
        private var pushbackValue: Int = -1

        fun next(): Int {
            if (hasPushback) {
                hasPushback = false
                return pushbackValue
            }
            return reader.read()
        }

        fun unread(ch: Int) {
            if (ch < 0) return
            hasPushback = true
            pushbackValue = ch
        }
    }

    override fun forEachStartTag(consumer: (AppFilterTagEvent) -> Unit) {
        inputStreamFactory().use { rawStream ->
            val bounded = BoundedInputStream(rawStream, maxRawBytes)
            val (streamAfterBom, charset) = detectBomAndCharset(bounded)
            BufferedReader(InputStreamReader(streamAfterBom, charset)).use { reader ->
                val cursor = CharCursor(reader)
                var emittedTags = 0

                while (emittedTags < maxTagCount) {
                    val lt = seekOpenAngle(cursor)
                    if (lt < 0) break

                    val first = cursor.next()
                    if (first < 0) break

                    when (first) {
                        '/'.code -> skipUntilTagEndOrNextOpen(cursor)
                        '?'.code -> skipProcessingInstruction(cursor)
                        '!'.code -> skipDeclarationOrComment(cursor)
                        '<'.code -> cursor.unread(first)
                        else -> {
                            val tagEvent = parseStartTag(cursor, first)
                            if (tagEvent != null) {
                                emittedTags++
                                consumer(tagEvent)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun detectBomAndCharset(stream: InputStream): Pair<InputStream, Charset> {
        val pb = PushbackInputStream(stream, 4)
        val header = ByteArray(4)
        var read = 0
        while (read < 3) {
            val n = pb.read(header, read, 3 - read)
            if (n <= 0) break
            read += n
        }

        return when {
            read >= 3 &&
                header[0] == 0xEF.toByte() &&
                header[1] == 0xBB.toByte() &&
                header[2] == 0xBF.toByte() -> {
                if (read > 3) pb.unread(header, 3, read - 3)
                pb to StandardCharsets.UTF_8
            }

            read >= 2 &&
                header[0] == 0xFE.toByte() &&
                header[1] == 0xFF.toByte() -> {
                if (read > 2) pb.unread(header, 2, read - 2)
                pb to StandardCharsets.UTF_16BE
            }

            read >= 2 &&
                header[0] == 0xFF.toByte() &&
                header[1] == 0xFE.toByte() -> {
                if (read > 2) pb.unread(header, 2, read - 2)
                pb to StandardCharsets.UTF_16LE
            }

            else -> {
                if (read > 0) pb.unread(header, 0, read)
                pb to StandardCharsets.UTF_8
            }
        }
    }

    private fun seekOpenAngle(cursor: CharCursor): Int {
        while (true) {
            val ch = cursor.next()
            if (ch < 0 || ch == '<'.code) return ch
        }
    }

    private fun skipUntilTagEndOrNextOpen(cursor: CharCursor) {
        while (true) {
            val ch = cursor.next()
            if (ch < 0 || ch == '>'.code) return
            if (ch == '<'.code) {
                cursor.unread(ch)
                return
            }
        }
    }

    private fun skipProcessingInstruction(cursor: CharCursor) {
        var prevWasQuestion = false
        while (true) {
            val ch = cursor.next()
            if (ch < 0) return
            if (prevWasQuestion && ch == '>'.code) return
            prevWasQuestion = ch == '?'.code
        }
    }

    private fun skipDeclarationOrComment(cursor: CharCursor) {
        val next = cursor.next()
        if (next < 0) return
        if (next == '-'.code) {
            val second = cursor.next()
            if (second == '-'.code) {
                var dashCount = 0
                while (true) {
                    val ch = cursor.next()
                    if (ch < 0) return
                    when (ch) {
                        '-'.code -> dashCount = (dashCount + 1).coerceAtMost(2)
                        '>'.code -> if (dashCount >= 2) return else dashCount = 0
                        else -> dashCount = 0
                    }
                }
            }
        } else if (next == '['.code) {
            var endMatch = 0
            while (true) {
                val ch = cursor.next()
                if (ch < 0) return
                endMatch = when {
                    ch == ']'.code -> (endMatch + 1).coerceAtMost(2)
                    ch == '>'.code && endMatch >= 2 -> return
                    else -> 0
                }
            }
        }

        var quote = 0
        while (true) {
            val ch = cursor.next()
            if (ch < 0) return
            if (quote != 0) {
                if (ch == quote) quote = 0
            } else {
                when (ch) {
                    '"'.code, '\''.code -> quote = ch
                    '>'.code -> return
                    '<'.code -> {
                        cursor.unread(ch)
                        return
                    }
                }
            }
        }
    }

    private fun parseStartTag(cursor: CharCursor, firstChar: Int): AppFilterTagEvent? {
        if (!isNameStartChar(firstChar)) {
            if (!isWhitespace(firstChar) && firstChar != '>'.code) {
                skipUntilTagEndOrNextOpen(cursor)
            }
            return null
        }

        val nameBuilder = StringBuilder(24)
        nameBuilder.append(firstChar.toChar())
        var tagNameOversized = false
        var endedChar = 0

        while (true) {
            val ch = cursor.next()
            if (ch < 0) {
                return null
            }
            if (isWhitespace(ch) || ch == '>'.code || ch == '/'.code || ch == '<'.code) {
                endedChar = ch
                break
            }
            if (!tagNameOversized) {
                if (nameBuilder.length < maxAttributeChars) {
                    nameBuilder.append(ch.toChar())
                } else {
                    tagNameOversized = true
                }
            }
        }

        if (endedChar == '<'.code) {
            cursor.unread(endedChar)
            return null
        }

        val attrs = LinkedHashMap<String, String>()
        var selfClosing = false
        var tagClosedNormally = false

        when (endedChar) {
            '>'.code -> tagClosedNormally = true
            '/'.code -> {
                val afterSlash = cursor.next()
                if (afterSlash == '>'.code) {
                    selfClosing = true
                    tagClosedNormally = true
                } else {
                    if (afterSlash == '<'.code) {
                        cursor.unread(afterSlash)
                        return null
                    }
                    val parsedOk = parseAttributesLoop(cursor, attrs) { closing ->
                        selfClosing = closing
                    }
                    tagClosedNormally = parsedOk
                }
            }
            else -> {
                tagClosedNormally = parseAttributesLoop(cursor, attrs) { closing ->
                    selfClosing = closing
                }
            }
        }

        if (!tagClosedNormally || tagNameOversized) {
            return null
        }

        val tagName = nameBuilder.toString()
        val inlineText = if (!selfClosing && asciiLowercase(tagName) == "scale") {
            readBoundedInlineText(cursor)
        } else {
            null
        }
        return AppFilterTagEvent(
            name = tagName,
            attributes = attrs,
            inlineText = inlineText,
        )
    }

    private inline fun parseAttributesLoop(
        cursor: CharCursor,
        attrs: MutableMap<String, String>,
        onSelfClosing: (Boolean) -> Unit,
    ): Boolean {
        while (true) {
            var ch = skipWhitespace(cursor)
            if (ch < 0) return false
            if (ch == '<'.code) {
                cursor.unread(ch)
                return false
            }
            if (ch == '>'.code) {
                onSelfClosing(false)
                return true
            }
            if (ch == '/'.code) {
                val next = cursor.next()
                if (next == '>'.code) {
                    onSelfClosing(true)
                    return true
                }
                if (next < 0) return false
                if (next == '<'.code) {
                    cursor.unread(next)
                    return false
                }
                continue
            }

            // Read attribute key
            val keyBuf = StringBuilder(24)
            var keyOversized = false
            var keyTerminator = ch
            while (true) {
                if (keyTerminator < 0) return false
                if (keyTerminator == '<'.code) {
                    cursor.unread(keyTerminator)
                    return false
                }
                if (keyTerminator == '='.code ||
                    keyTerminator == '>'.code ||
                    keyTerminator == '/'.code ||
                    isWhitespace(keyTerminator)
                ) {
                    break
                }
                if (!keyOversized) {
                    if (keyBuf.length < maxAttributeChars) {
                        keyBuf.append(keyTerminator.toChar())
                    } else {
                        keyOversized = true
                    }
                }
                keyTerminator = cursor.next()
            }

            val afterKey = if (isWhitespace(keyTerminator)) skipWhitespace(cursor) else keyTerminator
            if (afterKey != '='.code) {
                if (afterKey < 0) return false
                if (afterKey == '<'.code) {
                    cursor.unread(afterKey)
                    return false
                }
                if (afterKey == '>'.code) {
                    onSelfClosing(false)
                    return true
                }
                if (afterKey == '/'.code) {
                    cursor.unread(afterKey)
                }
                continue
            }

            ch = skipWhitespace(cursor)
            if (ch < 0) return false
            if (ch == '<'.code) {
                cursor.unread(ch)
                return false
            }

            if (ch == '"'.code || ch == '\''.code) {
                val quoteChar = ch
                val valBuf = StringBuilder(64)
                var valOversized = false
                var closedQuote = false

                while (true) {
                    val vc = cursor.next()
                    if (vc < 0) {
                        return false
                    }
                    if (vc == '<'.code) {
                        cursor.unread(vc)
                        return false
                    }
                    if (vc == quoteChar) {
                        closedQuote = true
                        break
                    }
                    if (vc == '&'.code) {
                        val decodedOrRaw = readEntityOrLiteralAmp(cursor)
                        appendBounded(valBuf, decodedOrRaw) { valOversized = true }
                    } else {
                        if (!valOversized) {
                            if (valBuf.length < maxAttributeChars) {
                                valBuf.append(vc.toChar())
                            } else {
                                valOversized = true
                            }
                        }
                    }
                }

                if (closedQuote && !keyOversized && !valOversized && keyBuf.isNotEmpty()) {
                    attrs[asciiLowercase(keyBuf.toString())] = valBuf.toString()
                }
            } else {
                // Unquoted attribute value
                val valBuf = StringBuilder(32)
                var valOversized = false
                var uc = ch
                var hitEndTag = false
                var hitSelfClose = false
                while (true) {
                    if (uc < 0) return false
                    if (uc == '<'.code) {
                        cursor.unread(uc)
                        return false
                    }
                    if (uc == '>'.code) {
                        hitEndTag = true
                        break
                    }
                    if (uc == '/'.code) {
                        val peekNext = cursor.next()
                        if (peekNext == '>'.code) {
                            hitSelfClose = true
                            break
                        }
                        if (peekNext >= 0) cursor.unread(peekNext)
                    }
                    if (isWhitespace(uc)) break
                    if (uc == '&'.code) {
                        val decodedOrRaw = readEntityOrLiteralAmp(cursor)
                        appendBounded(valBuf, decodedOrRaw) { valOversized = true }
                    } else if (!valOversized) {
                        if (valBuf.length < maxAttributeChars) {
                            valBuf.append(uc.toChar())
                        } else {
                            valOversized = true
                        }
                    }
                    uc = cursor.next()
                }
                if (!keyOversized && !valOversized && keyBuf.isNotEmpty()) {
                    attrs[asciiLowercase(keyBuf.toString())] = valBuf.toString()
                }
                if (hitEndTag) {
                    onSelfClosing(false)
                    return true
                }
                if (hitSelfClose) {
                    onSelfClosing(true)
                    return true
                }
            }
        }
    }

    private fun readEntityOrLiteralAmp(cursor: CharCursor): String {
        val buf = StringBuilder(10)
        while (buf.length < 10) {
            val ch = cursor.next()
            if (ch < 0) break
            if (ch == ';'.code) {
                val token = buf.toString()
                val decoded = decodeXmlEntity(token)
                return decoded ?: "&$token;"
            }
            if (!isEntityBodyChar(ch)) {
                cursor.unread(ch)
                return "&$buf"
            }
            buf.append(ch.toChar())
        }
        return "&$buf"
    }

    private fun decodeXmlEntity(token: String): String? = when (token) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        else -> if (token.startsWith("#")) {
            val cp = if (token.length >= 2 && (token[1] == 'x' || token[1] == 'X')) {
                token.substring(2).toIntOrNull(16)
            } else {
                token.substring(1).toIntOrNull(10)
            }
            if (cp != null && cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) {
                String(Character.toChars(cp))
            } else {
                null
            }
        } else {
            null
        }
    }

    private fun readBoundedInlineText(cursor: CharCursor): String? {
        val buf = StringBuilder(32)
        var oversized = false
        while (true) {
            val ch = cursor.next()
            if (ch < 0) break
            if (ch == '<'.code) {
                cursor.unread(ch)
                break
            }
            if (!oversized) {
                if (buf.length < maxAttributeChars) {
                    buf.append(ch.toChar())
                } else {
                    oversized = true
                }
            }
        }
        if (oversized) return null
        val trimmed = buf.toString().trim()
        return trimmed.ifEmpty { null }
    }

    private inline fun appendBounded(
        target: StringBuilder,
        text: String,
        onOverflow: () -> Unit,
    ) {
        if (target.length + text.length <= maxAttributeChars) {
            target.append(text)
        } else {
            onOverflow()
        }
    }

    private fun skipWhitespace(cursor: CharCursor): Int {
        while (true) {
            val ch = cursor.next()
            if (ch < 0 || !isWhitespace(ch)) return ch
        }
    }

    private fun isWhitespace(ch: Int): Boolean =
        ch == ' '.code || ch == '\n'.code || ch == '\r'.code || ch == '\t'.code

    private fun isNameStartChar(ch: Int): Boolean =
        ch in 'A'.code..'Z'.code ||
            ch in 'a'.code..'z'.code ||
            ch == '_'.code ||
            ch == ':'.code

    private fun isEntityBodyChar(ch: Int): Boolean =
        ch in 'A'.code..'Z'.code ||
            ch in 'a'.code..'z'.code ||
            ch in '0'.code..'9'.code ||
            ch == '#'.code

    companion object {
        const val MAX_RAW_XML_BYTES: Long = 16L * 1024L * 1024L
        const val MAX_TAG_COUNT: Int = 100_000
        const val MAX_ATTRIBUTE_CHARS: Int = 512
    }
}

object AppFilterParser {
    private val IMAGE_ATTR_COMPARATOR = Comparator<String> { a, b ->
        val groupA = imageAttributeGroup(a)
        val groupB = imageAttributeGroup(b)
        if (groupA != groupB) {
            return@Comparator groupA.compareTo(groupB)
        }
        if (groupA == 1) {
            val numA = a.substring(3).toIntOrNull() ?: Int.MAX_VALUE
            val numB = b.substring(3).toIntOrNull() ?: Int.MAX_VALUE
            if (numA != numB) {
                return@Comparator numA.compareTo(numB)
            }
        }
        a.compareTo(b)
    }

    private fun imageAttributeGroup(key: String): Int {
        if (key == "img") return 0
        if (key.startsWith("img") && key.length > 3 && key.substring(3).all { it in '0'..'9' }) {
            return 1
        }
        return 2
    }

    fun parseAppFilter(
        reader: AppFilterTagReader,
        xmlOrigin: AppFilterXmlOrigin,
    ): AppFilterDefinition {
        val exactItems = LinkedHashMap<NormalizedComponent, String>()
        val wildcardPackageItems = LinkedHashMap<String, String>()
        val firstItemByPackage = LinkedHashMap<String, String>()
        val exactCalendars = LinkedHashMap<NormalizedComponent, CalendarIconRule>()
        val packageCalendars = LinkedHashMap<String, CalendarIconRule>()
        val iconBackSet = LinkedHashSet<String>()
        val iconMaskSet = LinkedHashSet<String>()
        val iconUponSet = LinkedHashSet<String>()
        val referencedDrawables = LinkedHashSet<String>()
        var scaleFactor = AppFilterDefinition.DEFAULT_SCALE_FACTOR

        reader.forEachStartTag { event ->
            val attrs = normalizeAttributes(event.attributes)
            when (asciiLowercase(event.name)) {
                "item" -> {
                    val drawable = ComponentInfoParser.normalizeDrawableIdentifier(attrs["drawable"])
                        ?: return@forEachStartTag
                    val parsed = ComponentInfoParser.parse(attrs["component"])
                        ?: return@forEachStartTag
                    when (parsed) {
                        is ParsedComponentTarget.Exact -> {
                            exactItems.putIfAbsent(parsed.component, drawable)
                            firstItemByPackage.putIfAbsent(parsed.component.packageName, drawable)
                            referencedDrawables.add(drawable)
                        }
                        is ParsedComponentTarget.PackageWildcard -> {
                            wildcardPackageItems.putIfAbsent(parsed.packageName, drawable)
                            firstItemByPackage.putIfAbsent(parsed.packageName, drawable)
                            referencedDrawables.add(drawable)
                        }
                    }
                }

                "calendar" -> {
                    val prefix = ComponentInfoParser.normalizeDrawableIdentifier(attrs["prefix"])
                        ?: return@forEachStartTag
                    val parsed = ComponentInfoParser.parse(attrs["component"])
                        ?: return@forEachStartTag
                    val rule = CalendarIconRule(prefix)
                    when (parsed) {
                        is ParsedComponentTarget.Exact -> exactCalendars.putIfAbsent(parsed.component, rule)
                        is ParsedComponentTarget.PackageWildcard -> packageCalendars.putIfAbsent(parsed.packageName, rule)
                    }
                }

                "iconback" -> collectOrderedImageAttributes(attrs, iconBackSet)
                "iconmask" -> collectOrderedImageAttributes(attrs, iconMaskSet)
                "iconupon" -> collectOrderedImageAttributes(attrs, iconUponSet)

                "scale" -> {
                    val rawScale = attrs["factor"] ?: attrs["value"] ?: event.inlineText
                    val parsed = rawScale?.trim()?.toFloatOrNull()
                    if (parsed != null && parsed.isFinite() && parsed > 0f) {
                        scaleFactor = parsed.coerceIn(
                            AppFilterDefinition.MIN_SCALE_FACTOR,
                            AppFilterDefinition.MAX_SCALE_FACTOR,
                        )
                    }
                }
            }
        }

        val definition = AppFilterDefinition(
            xmlOrigin = xmlOrigin,
            exactItems = exactItems,
            wildcardPackageItems = wildcardPackageItems,
            firstItemByPackage = firstItemByPackage,
            exactCalendars = exactCalendars,
            packageCalendars = packageCalendars,
            iconBacks = iconBackSet.toList(),
            iconMasks = iconMaskSet.toList(),
            iconUpons = iconUponSet.toList(),
            scaleFactor = scaleFactor,
            referencedDrawables = referencedDrawables,
        )
        return if (definition.isEmpty) AppFilterDefinition.EMPTY else definition
    }

    fun mergeSupplemental(
        primary: AppFilterDefinition,
        supplemental: AppFilterDefinition,
    ): AppFilterDefinition {
        if (supplemental.isEmpty) return primary
        if (primary.isEmpty) return supplemental

        val exactItems = LinkedHashMap(primary.exactItems)
        for ((k, v) in supplemental.exactItems) {
            exactItems.putIfAbsent(k, v)
        }

        val wildcardItems = LinkedHashMap(primary.wildcardPackageItems)
        for ((k, v) in supplemental.wildcardPackageItems) {
            wildcardItems.putIfAbsent(k, v)
        }

        val firstItems = LinkedHashMap(primary.firstItemByPackage)
        for ((k, v) in supplemental.firstItemByPackage) {
            firstItems.putIfAbsent(k, v)
        }

        val exactCalendars = LinkedHashMap(primary.exactCalendars)
        for ((k, v) in supplemental.exactCalendars) {
            exactCalendars.putIfAbsent(k, v)
        }

        val packageCalendars = LinkedHashMap(primary.packageCalendars)
        for ((k, v) in supplemental.packageCalendars) {
            packageCalendars.putIfAbsent(k, v)
        }

        val backs = LinkedHashSet<String>(primary.iconBacks).apply { addAll(supplemental.iconBacks) }
        val masks = LinkedHashSet<String>(primary.iconMasks).apply { addAll(supplemental.iconMasks) }
        val upons = LinkedHashSet<String>(primary.iconUpons).apply { addAll(supplemental.iconUpons) }
        val referenced = LinkedHashSet<String>(primary.referencedDrawables).apply {
            addAll(supplemental.referencedDrawables)
        }

        val mergedScale = if (primary.scaleFactor != AppFilterDefinition.DEFAULT_SCALE_FACTOR) {
            primary.scaleFactor
        } else {
            supplemental.scaleFactor
        }

        val origin = if (primary.xmlOrigin != AppFilterXmlOrigin.NONE &&
            supplemental.xmlOrigin != AppFilterXmlOrigin.NONE
        ) {
            AppFilterXmlOrigin.MERGED_RES_AND_ASSETS
        } else if (primary.xmlOrigin != AppFilterXmlOrigin.NONE) {
            primary.xmlOrigin
        } else {
            supplemental.xmlOrigin
        }

        return AppFilterDefinition(
            xmlOrigin = origin,
            exactItems = exactItems,
            wildcardPackageItems = wildcardItems,
            firstItemByPackage = firstItems,
            exactCalendars = exactCalendars,
            packageCalendars = packageCalendars,
            iconBacks = backs.toList(),
            iconMasks = masks.toList(),
            iconUpons = upons.toList(),
            scaleFactor = mergedScale,
            referencedDrawables = referenced,
        )
    }

    fun parseDrawableCatalog(reader: AppFilterTagReader): Set<String> {
        val drawables = LinkedHashSet<String>()
        reader.forEachStartTag { event ->
            if (asciiLowercase(event.name) == "item") {
                val attrs = normalizeAttributes(event.attributes)
                val rawDrawable = attrs["drawable"] ?: attrs["name"]
                ComponentInfoParser.normalizeDrawableIdentifier(rawDrawable)?.let(drawables::add)
            }
        }
        return java.util.Set.copyOf(drawables)
    }

    private fun normalizeAttributes(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val normalized = LinkedHashMap<String, String>(raw.size)
        for ((k, v) in raw) {
            normalized[asciiLowercase(k)] = v
        }
        return normalized
    }

    private fun collectOrderedImageAttributes(
        attrs: Map<String, String>,
        dest: MutableSet<String>,
    ) {
        if (attrs.isEmpty()) return
        val sortedKeys = attrs.keys.sortedWith(IMAGE_ATTR_COMPARATOR)
        for (key in sortedKeys) {
            ComponentInfoParser.normalizeDrawableIdentifier(attrs[key])?.let(dest::add)
        }
    }
}
