package naksha.jbon

import naksha.base.*
import naksha.base.Platform.PlatformCompanion.UNDEFINED
import naksha.base.TupleNumber
import naksha.geo.GeoUtil
import naksha.model.Tuple
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.js.JsStatic
import kotlin.jvm.JvmStatic

/**
 * A minimal JBON **version 2** decoder.
 *
 * [mapBytes] binds headerless bytes. [toAnyObject] accepts a feature Object with at most one anonymous local Book suffix. The caller supplies the members and global book context separately.
 *
 * @property globalBook The global book used to resolve global references; if any.
 * @property membersBook The members book used to resolve member references ([JB2_REF_BOOK_MEMBERS]);
 *   if any. Entries are arbitrary `Any?` values assembled by the caller (e.g. from database columns).
 */
@Suppress("MemberVisibilityCanBePrivate", "OPT_IN_USAGE", "DuplicatedCode")
@JsExport
open class JbDecoder(var globalBook: IBook? = null, var membersBook: IBook? = null) {

    /** The underlying binary view. */
    var view: BinaryView = Binary()
        internal set

    /** The current read offset (the lead-in byte of the current unit). */
    var offset: Int = 0
        internal set

    /** The end offset (exclusive) of the readable region. */
    var end: Int = 0
        internal set

    /** The anonymous local Book in the mapped feature payload, once resolved. */
    var localBook: JbBook? = null
        private set
    private val mappedView = Binary()
    private var featureSize = -1
    private var selectedAt = -1
    private var selectedResolved = false
    private var selectedValue: Any? = null

    companion object JbDecoder2Companion {
        /** Decode exactly one headerless Book unit. @since 3.0 */
        @JvmStatic
        @JsStatic
        fun decodeBook(bytes: ByteArray): JbBook {
            val decoder = JbDecoder().mapBytes(bytes)
            if (!decoder.isStructureAt(0, JB2_STRUCT_BOOK) || decoder.unitSize(0) != bytes.size) {
                throw illegalState("Expected exactly one JBON2 Book unit")
            }
            return decoder.readBook(0)
        }

        /**
         * Decode a single code point at [i] within `[offset,end)`, returning `(codePoint shl 3) or byteLen`,
         * or `-1` on error. Mirrors the JBON2 code-point lead bytes.
         */
        @JvmStatic
        internal fun readCodePoint(view: BinaryView, i: Int, end: Int): Int {
            if (i >= end) return -1
            val lead = view.getInt8(i).toInt() and 0xff
            return when {
                lead and 0b1000_0000 == 0 -> (lead shl 3) or 1 // 0_vvvvvvv ASCII
                lead and JB2_CP_2BYTE_MASK == JB2_CP_2BYTE -> { // 100_vvvvv
                    if (i + 1 >= end) return -1
                    val lo = view.getInt8(i + 1).toInt() and 0xff
                    val biased = ((lead and 0b0001_1111) shl 8) or lo
                    ((biased + JB2_CP_2BYTE_BIAS) shl 3) or 2
                }
                lead and JB2_CP_2BYTE_MASK == JB2_CP_3BYTE -> { // 101_vvvvv
                    if (i + 2 >= end) return -1
                    val lo = view.getInt16(i + 1).toInt() and 0xffff
                    val biased = ((lead and 0b0001_1111) shl 16) or lo
                    ((biased + JB2_CP_3BYTE_BIAS) shl 3) or 3
                }
                else -> -1
            }
        }

        /**
         * Read a string body (no header) from `[offset,end)` into [sb], resolving string-references
         * against the supplied books.
         * @since 3.0
         */
        @JvmStatic
        internal fun readSubstring(
            view: BinaryView,
            offset: Int,
            end: Int,
            sb: StringBuilder,
            globalBook: IBook? = null,
            localBook: IBook? = null,
            memberBook: IBook? = null,
            allowReferences: Boolean = true
        ) {
            var i = offset
            while (i < end) {
                val lead = view.getInt8(i).toInt() and 0xff
                if (lead and JB2_SREF_PREFIX_MASK == JB2_SREF) { // 11_aaa_bbs string-reference
                    if (!allowReferences) throw illegalState("Embedded string reference in the book's string table at offset $i")
                    val sizeBit = lead and JB2_SREF_SIZE_MASK
                    val index: Int
                    if (sizeBit == JB2_SREF_SIZE_SMALL) {
                        if (end - i < 2) throw illegalState("Truncated embedded string reference at offset $i")
                        index = view.getInt8(i + 1).toInt() and 0xff
                        i += 2
                    } else {
                        if (end - i < 4) throw illegalState("Truncated embedded string reference at offset $i")
                        val hi = view.getInt8(i + 1).toInt() and 0xff
                        val lo = view.getInt16(i + 2).toInt() and 0xffff
                        index = (hi shl 16) or lo
                        i += 4
                    }
                    val bb = (lead and JB2_SREF_BOOK_MASK) ushr JB2_SREF_BOOK_SHIFT
                    sb.append(resolveStringReference(bb, index, globalBook, localBook, memberBook))
                    val add = (lead and JB2_SREF_ADD_MASK) ushr JB2_SREF_ADD_SHIFT
                    val ch = JB2_ADD_CHAR[add]
                    if (ch != 0) sb.append(ch.toChar())
                } else {
                    val cp = readCodePoint(view, i, end)
                    check(cp != -1) { "Invalid code point at offset $i" }
                    i += cp and 0b111
                    val unicode = cp shr 3
                    if (CodePoints.isBmpCodePoint(unicode)) {
                        sb.append(unicode.toChar())
                    } else {
                        sb.append(CodePoints.highSurrogate(unicode))
                        sb.append(CodePoints.lowSurrogate(unicode))
                    }
                }
            }
        }

        /** Resolve an embedded string reference in the value table. @since 3.0 */
        private fun resolveStringReference(
            book: Int,
            index: Int,
            globalBook: IBook?,
            localBook: IBook?,
            memberBook: IBook?,
        ): String = when (book) {
            JB2_BOOK_LOCAL -> (localBook ?: throw illegalState("Missing local string book")).getStringAt(index)
                ?: throw illegalState("Invalid local string index: $index")
            JB2_BOOK_MEMBERS -> (memberBook ?: throw illegalState("Missing members string book")).getStringAt(index)
                ?: throw illegalState("Invalid members string index: $index")
            JB2_BOOK_GLOBAL -> (globalBook ?: throw illegalState("Missing global string book")).getStringAt(index)
                ?: throw illegalState("Invalid global string index: $index")
            else -> JbConstStrings[index] ?: throw illegalState("Invalid or reserved const string index: $index")
        }
    }

    /**
     * Map headerless bytes and reset decoder state for the next payload.
     * @param bytes The bytes to decode.
     * @return this
     */
    @JsName("mapBytes")
    fun mapBytes(bytes: ByteArray): JbDecoder {
        val v = mappedView
        v.view = Platform.newDataView(bytes)
        v.pos = 0
        v.end = bytes.size
        this.view = v
        this.localBook = null
        this.end = bytes.size
        this.offset = 0
        this.featureSize = -1
        this.selectedAt = -1
        this.selectedResolved = false
        this.selectedValue = null
        return this
    }

    /** Rebind this decoder to one feature row and its book context. @since 3.0 */
    fun open(tuple: Tuple): JbDecoder {
        val bytes = tuple.featureBytes
        val raw = if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) Platform.gzipInflate(bytes)
            else bytes
        globalBook = tuple.globalBook
        membersBook = tuple.membersBook
        return mapBytes(raw)
    }

    /** Materialize the mapped feature. @since 3.0 */
    fun decode(): AnyObject = toAnyObject()

    /** Resolve the local suffix without decoding the feature Object. @since 3.0 */
    fun readLocalBook(): JbBook? {
        prepareFeature()
        return localBook
    }

    /** Select a path by scanning unit headers, without materializing the rest of the feature. @since 3.0 */
    fun seek(path: Array<Any?>): Boolean {
        prepareFeature()
        selectedAt = -1
        selectedResolved = false
        selectedValue = null
        var at = offset
        var i = 0
        while (i < path.size) {
            val key = path[i]
            val lead = leadIn(at)
            val ref = lead and JB2_REF_PREFIX_MASK
            if (ref == JB2_REF || ref == JB2_REF_TINY_MEMBERS || ref == JB2_REF_TINY_GLOBAL) {
                // Book values already exist in decoded form. Only one selected subtree is materialized.
                return seekResolved(decodeValueAt(at), path, i)
            }
            at = when {
                key is String && (isStructureAt(at, JB2_STRUCT_OBJECT) || isStructureAt(at, JB2_STRUCT_TAG_MAP)) -> findObjectValue(at, key)
                key is Int && key >= 0 && (isStructureAt(at, JB2_STRUCT_ARRAY) || isStructureAt(at, JB2_STRUCT_TAG_LIST)) -> findArrayValue(at, key)
                else -> -1
            }
            if (at < 0) return false
            i++
        }
        selectedAt = at
        return true
    }

    /** Decode only the last successful selection. @since 3.0 */
    fun decodeSelected(): Any? {
        if (selectedResolved) return selectedValue
        if (selectedAt < 0) throw illegalState("JBON2 cursor has no selection")
        return decodeValueAt(selectedAt)
    }

    private fun findObjectValue(at: Int, key: String): Int {
        val limit = at + structSize(at)
        var p = at + structHeaderSize(at)
        while (p < limit) {
            val valueAt = nextWithin(p, limit)
            val next = nextWithin(valueAt, limit)
            val name = decodeValueAt(p) as? String ?: throw illegalState("JBON2 object key is not a string at offset $p")
            if (name == key) return valueAt
            p = next
        }
        return -1
    }

    private fun findArrayValue(at: Int, index: Int): Int {
        val limit = at + structSize(at)
        var p = at + structHeaderSize(at)
        var i = 0
        while (p < limit) {
            val next = nextWithin(p, limit)
            if (i++ == index) return p
            p = next
        }
        return -1
    }

    private fun seekResolved(root: Any?, path: Array<Any?>, from: Int): Boolean {
        var value = root
        for (i in from until path.size) {
            val key = path[i]
            value = when {
                key is String && value is MapProxy<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    val obj = value as MapProxy<String, Any>
                    if (!obj.containsKey(key)) return false
                    obj.getRaw(key).let { raw -> if (raw is ByteArray) raw else obj[key] }
                }
                key is Int && value is ListProxy<*> && key in value.indices -> value[key]
                else -> return false
            }
        }
        selectedResolved = true
        selectedValue = value
        return true
    }

    // -----------------------------------------------------------------------
    // Lead-in inspection
    // -----------------------------------------------------------------------

    private fun leadIn(at: Int): Int {
        if (at !in 0 until view.end) throw illegalState("JBON2 offset out of bounds: $at")
        return view.getInt8(at).toInt() and 0xff
    }

    private fun isStructureAt(at: Int, type: Int): Boolean = at in 0 until view.end &&
        (leadIn(at) and (JB2_CLASS_MASK or JB2_STRUCT_TYPE_MASK)) == (JB2_CLASS_STRUCT or type)

    /** The size-field width contribution and content size of a structure at [at]. */
    private fun structHeaderSize(at: Int): Int {
        return when (leadIn(at) and JB2_STRUCT_SIZE_MASK) {
            JB2_STRUCT_SIZE0 -> 1
            JB2_STRUCT_SIZE8 -> 2
            JB2_STRUCT_SIZE16 -> 3
            else -> 5
        }
    }

    private fun structSize(at: Int): Int {
        if ((leadIn(at) and JB2_STRUCT_TYPE_MASK) == JB2_STRUCT_RESERVED_MAP) throw illegalState("JBON2 structure tag 1 is reserved at offset $at")
        val header = structHeaderSize(at)
        val remaining = view.end - at
        if (remaining < header) throw illegalState("Truncated JBON2 structure header at offset $at")
        val size = when (header) {
            1 -> 1
            2 -> view.getInt8(at + 1).toInt() and 0xff
            3 -> view.getInt16(at + 1).toInt() and 0xffff
            else -> view.getInt32(at + 1)
        }
        if (size < header || size > remaining) throw illegalState("Invalid JBON2 structure size at offset $at: $size")
        return size
    }

    /** The total size (bytes) of the unit starting at [at]. */
    fun unitSize(at: Int): Int {
        val lead = leadIn(at)
        val size = when (lead and JB2_CLASS_MASK) {
            JB2_CLASS_TINY -> 1
            JB2_CLASS_STRING -> stringUnitSize(at)
            JB2_CLASS_STRUCT -> structSize(at)
            else -> mixedUnitSize(at) // JB2_CLASS_MIXED
        }
        if (size > view.end - at) throw illegalState("Truncated JBON2 unit at offset $at")
        return size
    }

    private fun mixedUnitSize(at: Int): Int {
        val lead = leadIn(at)
        if (lead ushr 4 == 1 || lead ushr 4 == 2) return 1
        if (lead and JB2_REF_PREFIX_MASK == JB2_REF) {
            return when (lead and JB2_REF_SIZE_MASK) {
                JB2_REF_SIZE8 -> 2
                JB2_REF_SIZE16 -> 3
                JB2_REF_SIZE24 -> 4
                else -> 5
            }
        }
        return when (lead) {
            JB2_UNDEFINED, JB2_NULL, JB2_FALSE, JB2_TRUE -> 1
            JB2_INT8 -> 2
            JB2_INT16 -> 3
            JB2_INT32 -> 5
            JB2_INT64 -> 9
            JB2_FLOAT8 -> 2
            JB2_FLOAT16 -> 3
            JB2_FLOAT32 -> 5
            JB2_FLOAT64 -> 9
            JB2_TIMESTAMP -> 8
            JB2_UINT56 -> 8
            JB2_UINT24 -> 4
            else -> throw IllegalStateException("Unknown mixed lead-in: ${lead.toString(2)}")
        }
    }

    private fun stringUnitSize(at: Int, format: Int = leadIn(at) and JB2_STRING_SIZE_MASK, limit: Int = view.end): Int {
        val headerSize = stringHeaderSize(format)
        val remaining = limit - at - headerSize
        if (remaining < 0) throw illegalState("Truncated JBON2 string header at offset $at")
        val size = when (format) {
            JB2_STRING_SIZE_BYTE -> (view.getInt8(at + 1).toInt() and 0xff) + JB2_STRING_SIZE_BIAS
            JB2_STRING_SIZE_SHORT -> view.getInt16(at + 1).toInt() and 0xffff
            JB2_STRING_SIZE_INT -> view.getInt32(at + 1)
            else -> format
        }
        if (size < 0 || size > remaining) throw illegalState("Invalid JBON2 string payload size at offset $at")
        return headerSize + size
    }

    private fun stringHeaderSize(format: Int): Int = when (format) {
        JB2_STRING_SIZE_BYTE -> 2
        JB2_STRING_SIZE_SHORT -> 3
        JB2_STRING_SIZE_INT -> 5
        else -> 1
    }

    // -----------------------------------------------------------------------
    // Value decoding
    // -----------------------------------------------------------------------

    /** Decode the value of the unit at [at] into a platform-native value. */
    fun decodeValueAt(at: Int): Any? {
        val lead = leadIn(at)
        return when (lead and JB2_CLASS_MASK) {
            JB2_CLASS_TINY -> {
                // Extract the 5-bit value from bits 4-0 (masking off the 2-bit class and 1-bit tiny-type flag).
                val raw = lead and JB2_TINY_VALUE_MASK
                val v = (raw shl 27) shr 27 // arithmetic sign-extend 5-bit → 32-bit
                if (lead and JB2_TINY_MASK == JB2_TINY_FLOAT) v.toDouble() else v
            }
            JB2_CLASS_STRING -> decodeStringAt(at)
            JB2_CLASS_STRUCT -> decodeStructAt(at)
            else -> decodeMixedAt(at)
        }
    }

    private fun decodeMixedAt(at: Int): Any? {
        val lead = leadIn(at)
        when (lead and JB2_REF_PREFIX_MASK) {
            JB2_REF_TINY_MEMBERS -> return resolveReference(JB2_REF_BOOK_MEMBERS, lead and 15)
            JB2_REF_TINY_GLOBAL -> return resolveReference(JB2_REF_BOOK_GLOBAL, lead and 15)
        }
        unitSize(at)
        if (lead and JB2_REF_PREFIX_MASK == JB2_REF) return decodeRefAt(at)
        return when (lead) {
            JB2_UNDEFINED -> null
            JB2_NULL -> null
            JB2_FALSE -> false
            JB2_TRUE -> true
            JB2_INT8 -> view.getInt8(at + 1).toInt()
            JB2_INT16 -> view.getInt16(at + 1).toInt()
            JB2_INT32 -> view.getInt32(at + 1)
            JB2_INT64 -> view.getInt64(at + 1)
            JB2_FLOAT32 -> view.getFloat32(at + 1)
            JB2_FLOAT64 -> view.getFloat64(at + 1)
            JB2_TIMESTAMP, JB2_UINT56 -> view.getInt64(at) and JB2_MASK_56_LOW
            JB2_UINT24 -> view.getInt32(at) and JB2_MASK_24_LOW
            else -> throw IllegalStateException("Unsupported mixed lead-in for decode: ${lead.toString(2)}")
        }
    }

    private fun decodeRefAt(at: Int): Any? {
        val lead = leadIn(at)
        val index = when (lead and JB2_REF_SIZE_MASK) {
            JB2_REF_SIZE8 -> view.getInt8(at + 1).toInt() and 0xff
            JB2_REF_SIZE16 -> view.getInt16(at + 1).toInt() and 0xffff
            JB2_REF_SIZE24 -> ((view.getInt8(at + 1).toInt() and 0xff) shl 16) or (view.getInt16(at + 2).toInt() and 0xffff)
            else -> view.getInt32(at + 1)
        }
        return resolveReference(lead and JB2_REF_BOOK_MASK, index)
    }

    private fun resolveReference(bookId: Int, index: Int): Any? {
        if (bookId == JB2_REF_BOOK_CONST) {
            return JbConstStrings[index] ?: throw illegalState("Invalid or reserved const string index: $index")
        }
        val book = when (bookId) {
            JB2_REF_BOOK_GLOBAL -> globalBook
            JB2_REF_BOOK_LOCAL -> localBook
            else -> membersBook
        } ?: throw illegalState("Missing JBON2 reference book ${bookId ushr 2}")
        if (index !in 0 until book.length) throw illegalState("Invalid JBON2 reference index: $index")
        return book[index]
    }

    private fun decodeStringAt(at: Int, limit: Int = view.end): String {
        val format = leadIn(at) and JB2_STRING_SIZE_MASK
        val total = stringUnitSize(at, format, limit)
        val sb = StringBuilder()
        readSubstring(view, at + stringHeaderSize(format), at + total, sb, globalBook, localBook, membersBook)
        return sb.toString()
    }


    private fun decodeStructAt(at: Int): Any? {
        val type = leadIn(at) and JB2_STRUCT_TYPE_MASK
        val hs = structHeaderSize(at)
        val contentStart = at + hs
        val contentEnd = at + structSize(at)
        val contentSize = contentEnd - contentStart
        return when (type) {
            JB2_STRUCT_ARRAY, JB2_STRUCT_TAG_LIST -> {
                val list = AnyList()
                var p = contentStart
                while (p < contentEnd) {
                    val next = nextWithin(p, contentEnd)
                    list.add(decodeValueAt(p))
                    p = next
                }
                list
            }
            JB2_STRUCT_OBJECT, JB2_STRUCT_TAG_MAP -> {
                val obj = AnyObject()
                var p = contentStart
                while (p < contentEnd) {
                    val valueAt = nextWithin(p, contentEnd)
                    val key = decodeValueAt(p) as? String ?: throw illegalState("JBON2 object key is not a string at offset $p")
                    p = valueAt
                    val next = nextWithin(p, contentEnd)
                    obj[key] = decodeValueAt(p)
                    p = next
                }
                obj
            }
            JB2_STRUCT_TUPLE_NUMBER -> {
                if (leadIn(at) != JB2_TUPLE_NUMBER || contentEnd - at != JB2_TUPLE_NUMBER_SIZE) {
                    throw illegalState("Invalid JBON2 TupleNumber structure at offset $at")
                }
                TupleNumber(view.getInt64(at + 2), view.getInt32(at + 10), view.getInt32(at + 14), view.getInt64(at + 18), view.getInt64(at + 26))
            }
            JB2_STRUCT_TWKB -> {
                // Content bytes are raw TWKB; convert to SpGeometry via GeoUtil.
                val bytes = ByteArray(contentSize) { view.getInt8(contentStart + it) }
                GeoUtil.fromTWKB(bytes)
            }
            JB2_STRUCT_BYTE_ARRAY -> {
                // Content bytes are raw ByteArray.
                ByteArray(contentSize) { view.getInt8(contentStart + it) }
            }
            JB2_STRUCT_BOOK -> readBook(at)
            else -> throw illegalState("Unsupported struct type for decode: $type")
        }
    }

    private fun nextWithin(at: Int, limit: Int): Int {
        if (at >= limit) throw illegalState("Missing JBON2 child unit at offset $at")
        val size = unitSize(at)
        if (size > limit - at) throw illegalState("JBON2 child extends beyond its containing structure at offset $at")
        return at + size
    }

    private fun readBook(at: Int): JbBook {
        val limit = at + structSize(at)
        var p = at + structHeaderSize(at)
        fun field(): Any? {
            val next = nextWithin(p, limit)
            val value = decodeValueAt(p)
            p = next
            return value
        }
        val type = when (field()) {
            JB2_BOOK_LOCAL -> BookType.LOCAL_BOOK
            JB2_BOOK_MEMBERS -> BookType.MEMBER_BOOK
            JB2_BOOK_GLOBAL -> BookType.GLOBAL_BOOK
            else -> throw illegalState("Invalid JBON2 Book type")
        }
        val savedGlobal = globalBook
        val savedMembers = membersBook
        val savedLocal = localBook
        localBook = null
        if (type != BookType.LOCAL_BOOK) membersBook = null
        if (type == BookType.GLOBAL_BOOK) globalBook = null
        try {
            val databaseNumber = bookNumber(field())
            val databaseId = bookId(field())
            val featureNumber = bookNumber(field())
            val featureId = bookId(field())
            val names = when (val raw = field()) {
                null -> null
                is AnyList -> Array(raw.size) { i -> raw[i] as? String ?: throw illegalState("Invalid Book member name at slot $i") }
                else -> throw illegalState("Book memberNames is not an array")
            }
            if (!isStructureAt(p, JB2_STRUCT_ARRAY)) throw illegalState("Book memberValues is not an array")
            val valuesEnd = nextWithin(p, limit)
            p += structHeaderSize(p)
            val values = ArrayList<Any?>()
            while (p < valuesEnd) {
                val next = nextWithin(p, valuesEnd)
                values.add(if (leadIn(p) == JB2_UNDEFINED) UNDEFINED else decodeValueAt(p))
                p = next
            }
            if (p != limit) throw illegalState("Trailing bytes in JBON2 Book")
            return JbBook(type, values.toTypedArray(), names, databaseNumber, databaseId, featureNumber, featureId)
        } finally {
            localBook = savedLocal
            membersBook = savedMembers
            globalBook = savedGlobal
        }
    }

    private fun bookNumber(value: Any?): Long? = when (value) {
        null -> null
        is Int -> value.toLong()
        is Long -> value
        else -> throw illegalState("Book number is not an integer")
    }

    private fun bookId(value: Any?): String? = when (value) {
        null -> null
        is String -> value
        else -> throw illegalState("Book ID is not a string")
    }

    /**
     * Decode one packed feature Object and its optional local Book suffix.
     * @return the decoded feature.
     * @throws IllegalStateException if the top-level unit does not decode to an object.
     */
    fun toAnyObject(): AnyObject {
        prepareFeature()
        return decodeValueAt(offset) as AnyObject
    }

    private fun prepareFeature() {
        if (featureSize >= 0) return
        if (!isStructureAt(offset, JB2_STRUCT_OBJECT)) throw illegalState("JBON2 feature root must be an Object")
        val size = unitSize(offset)
        val afterObject = offset + size
        if (afterObject < end) {
            if (!isStructureAt(afterObject, JB2_STRUCT_BOOK) || unitSize(afterObject) != end - afterObject) {
                throw illegalState("JBON2 feature suffix must be exactly one local Book")
            }
            val book = readBook(afterObject)
            if (book.bookType != BookType.LOCAL_BOOK || book.databaseNumber != null) {
                throw illegalState("JBON2 feature suffix must be an anonymous local Book")
            }
            localBook = book
        }
        featureSize = size
    }
}
