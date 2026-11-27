package naksha.jbon

import naksha.base.*
import naksha.base.TupleNumber
import naksha.geo.GeoUtil
import naksha.geo.SpGeometry
import kotlin.js.*
import kotlin.jvm.JvmField
import kotlin.jvm.JvmStatic
import kotlin.math.floor

/**
 * The JBON **version 2** encoder.
 *
 * This is a fresh emitter that produces bytes conforming to the JBON2 binary specification
 * (`docs/latest/JBON2.md`). It deliberately does not extend [JbEncoder]; the legacy JBON1
 * encoder stays untouched and remains responsible for legacy data, while this class is used
 * for everything newly persisted.
 *
 * The encoder uses the same proven "reserve header / copy-backwards" machinery as JBON1 to
 * keep allocations low, but every lead-in byte is emitted using the JBON2 bit layouts defined
 * in [LibJbon2].
 *
 * Strings are dictionary-compressed using [encodeText] (word splitting + string-references)
 * when a [global] book is provided; the JBON2 string-reference format (`11_aaa_bbs`, 7 append
 * characters) is used.
 *
 * Special structures:
 * - [TagList][encodeTagList] (`JB2_STRUCT_TAG_LIST`): a list of unique primitive values where order
 *   is significant, but must not have duplicates, null or undefined.
 * - [TagMap][encodeTagMap] (`JB2_STRUCT_TAG_MAP`): a string-keyed map with primitive values.
 *
 * @property global The global book/dictionary to use when encoding; if any.
 */
@Suppress("DuplicatedCode", "MemberVisibilityCanBePrivate", "OPT_IN_USAGE")
@JsExport
open class JbEncoder2(var global: IBook? = null) : Binary() {

    /**
     * Create a new resizable encoder with a new byte-array of the given size backing it.
     * @param size The amount of byte to allocate initially.
     * @param global The global book/dictionary to use when encoding; if any.
     */
    @Suppress("LeakingThis")
    @JsName("forSize")
    constructor(size: Int, global: IBook? = null) : this(global) {
        view = Platform.newDataView(ByteArray(size))
        this.readOnly = false
        this.resize = true
    }

    companion object JbEncoder2Companion {
        /**
         * Characters that belong to a **word** when auto-splitting strings for the local book.
         * Identical to the JBON1 behaviour: letters and the colon.
         */
        @JvmField
        @JsStatic
        val wordUnicode = BooleanArray(128) {
            (it in 'a'.code..'z'.code) || (it in 'A'.code..'Z'.code) || it == ':'.code
        }

        /** The maximal encoding size (in bytes) of a string. */
        @JvmStatic
        @JsStatic
        fun maxSizeOfString(string: String): Int = string.length * 3 + 5

        /** The amount of bytes needed to store the given 32-bit integer value in JBON2. */
        @JvmStatic
        @JsStatic
        fun sizeOfIntEncoding(value: Int): Int = when (value) {
            in -16..15 -> 1
            in -128..127 -> 2
            in -32768..32767 -> 3
            else -> 5
        }
    }

    // -----------------------------------------------------------------------
    // Local book (dictionary) state
    // -----------------------------------------------------------------------

    private var localDictByName: HashMap<String, Int>? = null
    private var localDictByIndex: ArrayList<String>? = null
    private var localDictNextIndex: Int = 0

    /** Current traversal depth; no full path array or per-value callback is retained. */
    var pathEnd: Int = 0
        internal set

    private var memberReferences: JbMemberReferencePlan? = null
    private var referenceNode = 0
    private var referenceDepth = 0
    private var unmatchedDepth = 0
    private var referenceParents = IntArray(0)

    /** Bind a reusable immutable mapping. Each encoder owns its own traversal state; configuration cannot change while traversing a value. @since 3.0 */
    fun withMemberReferences(plan: JbMemberReferencePlan?): JbEncoder2 {
        if (pathEnd != 0) throw illegalState("Member references cannot change during encoding")
        memberReferences = plan
        referenceNode = 0
        referenceDepth = 0
        unmatchedDepth = 0
        return this
    }

    internal fun pushPath(index: Int) {
        advanceReference(index)
    }

    internal fun pushPath(key: String) {
        advanceReference(key)
    }

    private fun advanceReference(key: Any?) {
        pathEnd++
        val plan = memberReferences ?: return
        if (unmatchedDepth > 0) {
            unmatchedDepth++
            return
        }
        if (referenceDepth == referenceParents.size) referenceParents = referenceParents.copyOf(maxOf(4, referenceDepth * 2))
        referenceParents[referenceDepth++] = referenceNode
        referenceNode = plan.child(referenceNode, key)
        if (referenceNode < 0) unmatchedDepth = 1
    }

    internal fun popPath() {
        if (pathEnd <= 0) throw illegalState("pop, but path is empty: $pathEnd")
        pathEnd--
        if (memberReferences == null) return
        if (unmatchedDepth > 0 && --unmatchedDepth > 0) return
        referenceNode = referenceParents[--referenceDepth]
    }

    internal fun getLocalDictByString(): HashMap<String, Int> {
        var m = localDictByName
        if (m == null) {
            m = HashMap()
            localDictByName = m
        }
        return m
    }

    private fun getLocalDictByIndex(): ArrayList<String> {
        var l = localDictByIndex
        if (l == null) {
            l = ArrayList()
            localDictByIndex = l
        }
        return l
    }

    /**
     * Clear the encoder, reset [pos]/[end] to `0`, and clear the local book. Leaves the global book intact.
     * @return The old [end].
     */
    open fun clear(): Int {
        localDictByName = null
        localDictByIndex = null
        localDictNextIndex = 0
        pathEnd = 0
        referenceNode = 0
        referenceDepth = 0
        unmatchedDepth = 0
        if (referenceParents.size > 256) referenceParents = IntArray(0)
        return reset()
    }

    /**
     * Add the given string to the local book, returning the existing index if already present.
     * @param string The string to add.
     * @return The index of the string in the local book.
     */
    fun addToLocalDictionary(string: String): Int {
        val dict = getLocalDictByString()
        var index = dict[string]
        if (index != null) return index
        index = localDictNextIndex++
        dict[string] = index
        getLocalDictByIndex().add(string)
        return index
    }

    // -----------------------------------------------------------------------
    // Scalars / specials
    // -----------------------------------------------------------------------

    /** Write `undefined`. */
    fun encodeUndefined(): Int {
        val pos = end
        writeInt8(JB2_UNDEFINED.toByte())
        return pos
    }

    /** Write `null`. */
    fun encodeNull(): Int {
        val pos = end
        writeInt8(JB2_NULL.toByte())
        return pos
    }

    /** Write a boolean. */
    fun encodeBool(value: Boolean): Int {
        val pos = end
        writeInt8((if (value) JB2_TRUE else JB2_FALSE).toByte())
        return pos
    }

    /** Write a 32-bit integer using the smallest JBON2 encoding. */
    fun encodeInt32(value: Int): Int {
        val pos = end
        when (value) {
            in -16..15 -> writeInt8((JB2_CLASS_TINY or JB2_TINY_INT or (value and JB2_TINY_VALUE_MASK)).toByte())
            in -128..127 -> {
                writeInt8(JB2_INT8.toByte())
                writeInt8(value.toByte())
            }
            in -32768..32767 -> {
                writeInt8(JB2_INT16.toByte())
                writeInt16(value.toShort())
            }
            else -> {
                writeInt8(JB2_INT32.toByte())
                writeInt32(value)
            }
        }
        return pos
    }

    /** Write a 64-bit integer using the smallest JBON2 encoding. */
    fun encodeInt64(value: Long): Int {
        if (value >= Int.MIN_VALUE && value <= Int.MAX_VALUE) {
            return encodeInt32(value.toInt())
        }
        val pos = end
        writeInt8(JB2_INT64.toByte())
        writeInt64(value)
        return pos
    }

    /** Write a 32-bit floating point number, using the tiny encoding for small whole numbers. */
    fun encodeFloat32(value: Float): Int {
        val pos = end
        if (value >= -16.0 && value <= 15.0 && value == floor(value)) {
            writeInt8((JB2_CLASS_TINY or JB2_TINY_FLOAT or (value.toInt() and JB2_TINY_VALUE_MASK)).toByte())
            return pos
        }
        writeInt8(JB2_FLOAT32.toByte())
        writeFloat32(value)
        return pos
    }

    /** Write a 64-bit floating point number, using the tiny encoding for small whole numbers. */
    fun encodeFloat64(value: Double): Int {
        val pos = end
        if (value >= -16.0 && value <= 15.0 && value == floor(value)) {
            writeInt8((JB2_CLASS_TINY or JB2_TINY_FLOAT or (value.toInt() and JB2_TINY_VALUE_MASK)).toByte())
            return pos
        }
        writeInt8(JB2_FLOAT64.toByte())
        writeFloat64(value)
        return pos
    }

    /**
     * Write a 56-bit unsigned integer (lead-in `0000_1101`), the value AND-ed with the 56-bit mask
     * and written as a big-endian 64-bit integer with the high byte forced to the lead-in.
     *
     * The 7 payload bytes are written by storing the full 64-bit value `(0x0D shl 56) | (value and mask)`.
     * @param value The value to write; only the lower 56 bits are stored.
     * @return The offset of the value written.
     */
    fun encodeUInt56(value: Long): Int {
        val pos = end
        val masked = value and JB2_MASK_56_LOW
        val packed = (JB2_UINT56.toLong() shl 56) or masked
        writeInt64(packed)
        return pos
    }

    /**
     * Write a 24-bit unsigned integer (lead-in `0000_1110`) as a big-endian 32-bit integer with the
     * high byte forced to the lead-in.
     * @param value The value to write; only the lower 24 bits are stored.
     * @return The offset of the value written.
     */
    fun encodeUInt24(value: Int): Int {
        val pos = end
        val packed = (JB2_UINT24 shl 24) or (value and JB2_MASK_24_LOW)
        writeInt32(packed)
        return pos
    }

    /**
     * Write a Unix-Epoch timestamp (UTC) in milliseconds as a 7-byte value (lead-in `0000_1100`).
     * @param value The timestamp to write.
     * @return The offset of the value written.
     */
    fun encodeTimestamp(value: Long): Int {
        val pos = end
        val masked = value and JB2_MASK_56_LOW
        val packed = (JB2_TIMESTAMP.toLong() shl 56) or masked
        writeInt64(packed)
        return pos
    }

    /**
     * Write a full 32-byte tuple-number value (lead-in `0000_1111`).
     *
     * The component order matches the JBON2 spec layout
     * (lead_in, databaseNumber, catalogNumber, collectionNumber, featureNumber, version).
     * The mapping from the Naksha model is applied by the caller:
     * `databaseNumber = storageNumber`, `catalogNumber = mapNumber`.
     *
     * @param databaseNumber 64-bit database (a.k.a. storage) number.
     * @param catalogNumber 32-bit catalog (a.k.a. map) number.
     * @param collectionNumber 32-bit collection number.
     * @param featureNumber 64-bit feature number.
     * @param version 64-bit version.
     * @return The offset of the value written.
     */
    fun encodeTupleNumber(
        databaseNumber: Long,
        catalogNumber: Int,
        collectionNumber: Int,
        featureNumber: Long,
        version: Long
    ): Int {
        val pos = end
        writeInt8(JB2_TUPLE_NUMBER.toByte())
        writeInt64(databaseNumber)
        writeInt32(catalogNumber)
        writeInt32(collectionNumber)
        writeInt64(featureNumber)
        writeInt64(version)
        return pos
    }

    // -----------------------------------------------------------------------
    // References (`0011_bbss`)
    // -----------------------------------------------------------------------

    /**
     * Write a reference into one of the books.
     * @param index The index into the book; a negative value writes `null` instead.
     * @param book The target book (one of [JB2_REF_BOOK_LOCAL], [JB2_REF_BOOK_MEMBERS], [JB2_REF_BOOK_GLOBAL]).
     * @return The offset of the value written.
     */
    fun encodeRef(index: Int, book: Int): Int {
        val pos = end
        if (index < 0) {
            encodeNull()
            return pos
        }
        require(book == JB2_REF_BOOK_LOCAL || book == JB2_REF_BOOK_MEMBERS || book == JB2_REF_BOOK_GLOBAL) {
            "Invalid book for a normal reference: $book"
        }
        when {
            index < 256 -> {
                writeInt8((JB2_REF or book or JB2_REF_SIZE8).toByte())
                writeInt8(index.toByte())
            }
            index < 65536 -> {
                writeInt8((JB2_REF or book or JB2_REF_SIZE16).toByte())
                writeInt16(index.toShort())
            }
            index < 16777216 -> {
                writeInt8((JB2_REF or book or JB2_REF_SIZE24).toByte())
                writeInt8((index ushr 16).toByte())
                writeInt16(index.toShort())
            }
            else -> {
                writeInt8((JB2_REF or book or JB2_REF_SIZE32).toByte())
                writeInt32(index)
            }
        }
        return pos
    }

    // -----------------------------------------------------------------------
    // Strings
    // -----------------------------------------------------------------------

    private fun writeUnicode(view: BinaryView, offset: Int, unicode: Int): Int {
        require(unicode in 0..2_105_471)
        var pos = offset
        when (unicode) {
            in 0..127 -> view.setInt8(pos++, unicode.toByte())
            in 128..8319 -> { // biased by 128, 13-bit
                val biased = unicode - JB2_CP_2BYTE_BIAS
                view.setInt8(pos++, ((biased ushr 8) or JB2_CP_2BYTE).toByte())
                view.setInt8(pos++, (biased and 0xff).toByte())
            }
            else -> { // biased by 8320, 21-bit
                val biased = unicode - JB2_CP_3BYTE_BIAS
                view.setInt8(pos++, ((biased ushr 16) or JB2_CP_3BYTE).toByte())
                view.setInt16(pos, (biased and 0xffff).toShort())
                pos += 2
            }
        }
        return pos
    }

    private fun writeStringHeader(view: BinaryView, offset: Int, size: Int): Int {
        require(size >= 0) { "The string must not have a size less than zero: $size" }
        if (size < JB2_STRING_SIZE_BIAS) {
            view.setInt8(offset, (JB2_CLASS_STRING or size).toByte())
            return offset + 1
        }
        if (size <= JB2_STRING_SIZE_BYTE_MAX) {
            view.setInt8(offset, (JB2_CLASS_STRING or JB2_STRING_SIZE_BYTE).toByte())
            view.setInt8(offset + 1, (size - JB2_STRING_SIZE_BIAS).toByte())
            return offset + 2
        }
        if (size < 65536) {
            view.setInt8(offset, (JB2_CLASS_STRING or JB2_STRING_SIZE_SHORT).toByte())
            view.setInt16(offset + 1, size.toShort())
            return offset + 3
        }
        view.setInt8(offset, (JB2_CLASS_STRING or JB2_STRING_SIZE_INT).toByte())
        view.setInt32(offset + 1, size)
        return offset + 5
    }

    /**
     * Encode a string verbatim (no string-references / no dictionary compression).
     * @param string The string to encode.
     * @return The offset of the value written.
     */
    fun encodeString(string: String): Int {
        val start = end
        var pos = end + 5 // reserve max header
        var i = 0
        while (i < string.length) {
            val hi = string[i++]
            val unicode: Int = if (i < string.length && hi.isHighSurrogate()) {
                val lo = string[i++]
                require(lo.isLowSurrogate())
                CodePoints.toCodePoint(hi, lo)
            } else hi.code
            check(unicode in 0..2_105_471)
            pos = writeUnicode(this, pos, unicode)
        }
        val size = pos - start - 5
        var source = start + 5
        var target = writeStringHeader(this, start, size)
        if (target < source) {
            moveBytes(source, target, pos - source)
            pos = target + size
        }
        end = pos
        return start
    }

    /** Return the width of a direct string-reference payload, excluding the lead-in. @since 3.0 */
    private fun directStringRefWidth(index: Int): Int = when (index) {
        in 0..JB2_STRING_REF_INDEX6 -> 1
        in 0..JB2_STRING_REF_INDEX14 -> 2
        in 0..JB2_STRING_REF_INDEX30 -> 4
        else -> Int.MAX_VALUE
    }

    /** Write a direct reference to the selected book's string table. @since 3.0 */
    private fun writeDirectStringRef(index: Int, book: Int): Int {
        val start = end
        when (directStringRefWidth(index)) {
            1 -> {
                writeInt8((JB2_CLASS_STRING or JB2_STRING_REF_BYTE).toByte())
                writeInt8(((book shl 6) or index).toByte())
            }
            2 -> {
                writeInt8((JB2_CLASS_STRING or JB2_STRING_REF_SHORT).toByte())
                writeInt16(((book shl 14) or index).toShort())
            }
            4 -> {
                writeInt8((JB2_CLASS_STRING or JB2_STRING_REF_INT).toByte())
                writeInt32((book shl 30) or index)
            }
            else -> throw illegalState("Invalid direct string reference index: $index")
        }
        return start
    }

    /** Try an exact book match before splitting text. Return -1 if there is no suitable reference. @since 3.0 */
    private fun writeExactStringRef(string: String): Int {
        // The UTF-16 length is a cheap lower bound on the number of literal payload bytes.
        if (string.length < 3) return -1
        var index = JbConstStrings.indexOf(string)
        var book = JB2_BOOK_CONST
        var width = directStringRefWidth(index)
        if (width > 1) {
            val globalIndex = global?.indexOfString(string) ?: -1
            val globalWidth = directStringRefWidth(globalIndex)
            if (globalWidth < width) {
                index = globalIndex
                book = JB2_BOOK_GLOBAL
                width = globalWidth
            }
        }
        if (width > 1) {
            val localIndex = localDictByName?.get(string) ?: -1
            val localWidth = directStringRefWidth(localIndex)
            if (localWidth < width) {
                index = localIndex
                book = JB2_BOOK_LOCAL
                width = localWidth
            }
        }
        if (width > string.length) return -1
        return writeDirectStringRef(index, book)
    }

    /** Encode an exact reference if available; optionally try embedded substring compression. @since 3.0 */
    private fun encodeStringValue(string: String): Int {
        if (global != null) return encodeText(string)
        val ref = writeExactStringRef(string)
        return if (ref >= 0) ref else encodeString(string)
    }

    /**
     * Write a string-reference inside a string code-point stream.
     * @param offset The offset at which to write.
     * @param index The book index to reference.
     * @param book The target book ([JB2_REF_BOOK_LOCAL], [JB2_REF_BOOK_MEMBERS], [JB2_REF_BOOK_GLOBAL], [JB2_REF_BOOK_CONST]).
     * @param add One of the [JB2_ADD_NOTHING]..[JB2_ADD_UNDERSCORE] append codes (0..7).
     * @return The end offset.
     */
    private fun encodeStringRef(offset: Int, index: Int, book: Int, add: Int): Int {
        require(add in 0..7)
        require(index >= 0)
        var pos = offset
        // book is one of JB2_REF_BOOK_* (the `bb` value shifted into bits 2..3); for the
        // string-ref `bb` lives in bits 1..2, so derive the 2-bit book value first.
        val bb = (book and JB2_REF_BOOK_MASK) ushr 2
        var leadIn = JB2_SREF or (add shl JB2_SREF_ADD_SHIFT) or (bb shl JB2_SREF_BOOK_SHIFT)
        if (index < 256) {
            setInt8(pos, (leadIn or JB2_SREF_SIZE_SMALL).toByte())
            setInt8(pos + 1, index.toByte())
            pos += 2
        } else {
            setInt8(pos, (leadIn or JB2_SREF_SIZE_LARGE).toByte())
            setInt8(pos + 1, (index ushr 16).toByte())
            setInt16(pos + 2, index.toShort())
            pos += 4
        }
        return pos
    }

    /**
     * Encode a string using the local and global books for compression (word splitting +
     * string-references). Falls back to verbatim encoding for short/uncompressible strings.
     * @param string The string to encode.
     * @return The offset of the value written.
     */
    fun encodeText(string: String): Int {
        val ref = writeExactStringRef(string)
        if (ref >= 0) return ref
        val sb = StringBuilder()
        val start = end
        val global = this.global
        // Reserve the largest header: an embedded reference can be wider than the literal word.
        val bodyStart = start + 5
        var pos = bodyStart
        var i = 0
        var wordStart = -1
        char_loop@ while (i < string.length) {
            val charStart = i
            val hi = string[i++]
            val unicode: Int = if (i < string.length && hi.isHighSurrogate()) {
                val lo = string[i++]
                require(lo.isLowSurrogate())
                CodePoints.toCodePoint(hi, lo)
            } else hi.code
            check(unicode in 0..2_105_471)
            val isWordCode = unicode < 128 && wordUnicode[unicode]
            if (isWordCode && wordStart < 0) wordStart = pos
            if (wordStart >= 0 && (!isWordCode || i == string.length)) {
                var size = pos - wordStart
                if (isWordCode && size >= 2) {
                    pos = writeUnicode(this, pos, unicode)
                    size++
                }
                if (size >= 3) {
                    sb.clear()
                    JbDecoder2.readSubstring(this, wordStart, pos, sb)
                    val subString = sb.toString()
                    var index = -1
                    var book = JB2_REF_BOOK_LOCAL
                    if (global != null) {
                        index = global.indexOfString(subString)
                        if (index < 0) {
                            // Try URN-style prefixes ending in a colon.
                            var reversePos = pos - 1
                            val stopAt = wordStart + 3
                            while (reversePos > stopAt) {
                                val c = getInt8(reversePos).toInt() and 0xff
                                if (':'.code == c) {
                                    sb.clear()
                                    JbDecoder2.readSubstring(this, wordStart, reversePos, sb)
                                    val prefix = sb.toString()
                                    val pidx = global.indexOfString(prefix)
                                    if (pidx in 0..JB2_MASK_24_LOW) {
                                        // This word is ASCII. Translate its binary suffix length back to the input index.
                                        val wordEnd = if (isWordCode) i else charStart
                                        i = wordEnd - (pos - (reversePos + 1))
                                        pos = encodeStringRef(wordStart, pidx, JB2_REF_BOOK_GLOBAL, JB2_ADD_COLON)
                                        wordStart = -1
                                        continue@char_loop
                                    }
                                }
                                reversePos--
                            }
                        } else {
                            book = JB2_REF_BOOK_GLOBAL
                        }
                    }
                    if (index !in 0..JB2_MASK_24_LOW) {
                        index = addToLocalDictionary(subString)
                        book = JB2_REF_BOOK_LOCAL
                    }
                    if (isWordCode && wordStart == bodyStart && directStringRefWidth(index) <= size) {
                        return writeDirectStringRef(index, book ushr 2)
                    }
                    val add = if (isWordCode) JB2_ADD_NOTHING else when (unicode) {
                        ' '.code -> JB2_ADD_SPACE
                        '.'.code -> JB2_ADD_DOT
                        ':'.code -> JB2_ADD_COLON
                        ','.code -> JB2_ADD_COMMA
                        ';'.code -> JB2_ADD_SEMICOLON
                        '-'.code -> JB2_ADD_MINUS
                        '_'.code -> JB2_ADD_UNDERSCORE
                        else -> JB2_ADD_NOTHING
                    }
                    if (index in 0..JB2_MASK_24_LOW) {
                        pos = encodeStringRef(wordStart, index, book, add)
                        if (isWordCode || add > 0) {
                            wordStart = -1
                            continue@char_loop
                        }
                    } else if (isWordCode) {
                        break@char_loop
                    }
                    wordStart = -1
                }
                wordStart = -1
            }
            pos = writeUnicode(this, pos, unicode)
        }
        val size = pos - bodyStart
        val target = writeStringHeader(this, start, size)
        if (target < bodyStart) moveBytes(bodyStart, target, size)
        end = target + size
        return start
    }

    // -----------------------------------------------------------------------
    // Structures (`11ss_tttt`)
    // -----------------------------------------------------------------------

    /**
     * Start a structure, reserving the maximum header size (lead-in + 4-byte size). The structure
     * content can simply be written after this call, then closed with [endStruct].
     * @return The offset where the structure was started.
     */
    fun startStruct(): Int {
        val start = end
        end += 5 // 1 byte lead-in + up to 4 byte size
        return start
    }

    /**
     * Write a structure header at [end] for the given type and content size.
     * @param structType The 4-bit structure type (e.g. [JB2_STRUCT_OBJECT]).
     * @param contentSize The size of the content in bytes.
     * @return The start offset of the header.
     */
    internal fun writeStructHeader(structType: Int, contentSize: Int): Int {
        val start = end
        require(contentSize >= 0) { "Structure size must be >= 0, but was: $contentSize" }
        var leadIn = JB2_CLASS_STRUCT or (structType and JB2_STRUCT_TYPE_MASK)
        end++ // lead-in written later
        when {
            contentSize == 0 -> leadIn = leadIn or JB2_STRUCT_SIZE0
            contentSize < 256 -> {
                leadIn = leadIn or JB2_STRUCT_SIZE8
                writeInt8(contentSize.toByte())
            }
            contentSize < 65536 -> {
                leadIn = leadIn or JB2_STRUCT_SIZE16
                writeInt16(contentSize.toShort())
            }
            else -> {
                leadIn = leadIn or JB2_STRUCT_SIZE32
                writeInt32(contentSize)
            }
        }
        setInt8(start, leadIn.toByte())
        return start
    }

    /**
     * Close a structure previously started with [startStruct], copying content backwards so the
     * header sits exactly before it.
     * @param structType The 4-bit structure type.
     * @param start The start offset returned by [startStruct].
     * @return The start offset of the structure.
     */
    fun endStruct(structType: Int, start: Int): Int {
        val contentSize = end - start - 5
        require(contentSize >= 0) { "Structure size must be >= 0, but was: $contentSize" }
        val contentStart = start + 5
        val contentEnd = end
        end = start
        writeStructHeader(structType, contentSize)
        var source = contentStart
        if (end < source) {
            moveBytes(source, this.end, contentSize)
            this.end += contentSize
        } else {
            // Header exactly consumed the 5 reserved bytes (contentSize >= 65536);
            // content is already in place — just advance end past it.
            this.end = contentEnd
        }
        return start
    }

    /** Start an [Array]. */
    fun startArray(): Int = startStruct()

    /** Close an [Array]. */
    fun endArray(start: Int): Int = endStruct(JB2_STRUCT_ARRAY, start)

    /** Start an [Object] (string-keyed map). */
    fun startObject(): Int = startStruct()

    /** Close an [Object]. */
    fun endObject(start: Int): Int = endStruct(JB2_STRUCT_OBJECT, start)

    /** Start a [Map] (arbitrary primitive keys). */
    fun startMap(): Int = startStruct()

    /** Close a [Map]. */
    fun endMap(start: Int): Int = endStruct(JB2_STRUCT_MAP, start)

    /**
     * Write an object key using an exact string reference where available, or intern it in the local string table.
     * @param key The key to write.
     * @return The offset of the key written.
     */
    fun writeKey(key: String): Int {
        val ref = writeExactStringRef(key)
        if (ref >= 0) return ref
        val index = addToLocalDictionary(key)
        return writeDirectStringRef(index, JB2_BOOK_LOCAL)
    }

    // -----------------------------------------------------------------------
    // Recursive value encoding
    // -----------------------------------------------------------------------

    /**
     * Write an object recursively (string keys).
     * @param map The map to write.
     * @return The offset of the value written.
     */
    fun encodeObject(map: MapProxy<String, *>): Int {
        val start = startObject()
        for (entry in map) {
            val key = entry.key
            val value = entry.value
            writeKey(key)
            pushPath(key)
            try {
                encodeValue(value)
            } finally {
                popPath()
            }
        }
        endObject(start)
        return start
    }

    /**
     * When invoking [buildTupleFromMap] this captures the XYZ namespace reference, if found.
     */
    var xyz: MapProxy<String, *>? = null

    /** Write an array recursively. */
    fun encodeArray(array: Array<Any?>): Int {
        val start = startArray()
        var i = 0
        while (i < array.size) {
            pushPath(i)
            try {
                encodeValue(array[i])
            } finally {
                popPath()
            }
            i++
        }
        endArray(start)
        return start
    }

    /** Write an array (list proxy) recursively. */
    fun encodeList(array: ListProxy<*>): Int {
        val start = startArray()
        var i = 0
        while (i < array.size) {
            pushPath(i)
            try {
                encodeValue(array[i])
            } finally {
                popPath()
            }
            i++
        }
        endArray(start)
        return start
    }

    /**
     * Write a TagList recursively. A TagList is a list of unique primitive values where order
     * is significant, but must not have duplicates, null or undefined.
     */
    fun encodeTagList(list: ListProxy<*>): Int {
        val start = startStruct()
        var i = 0
        while (i < list.size) {
            pushPath(i)
            try {
                encodeValue(list[i])
            } finally {
                popPath()
            }
            i++
        }
        endStruct(JB2_STRUCT_TAG_LIST, start)
        return start
    }

    /**
     * Write a TagMap recursively. A TagMap is a string-keyed map with primitive values.
     * Uses dictionary compression for keys when a global book is provided.
     */
    fun encodeTagMap(map: MapProxy<String, *>): Int {
        val start = startStruct()
        for (entry in map) {
            val key = entry.key
            val value = entry.value
            writeKey(key)
            pushPath(key)
            try {
                encodeValue(value)
            } finally {
                popPath()
            }
        }
        endStruct(JB2_STRUCT_TAG_MAP, start)
        return start
    }

    /**
     * Write a [JB2_STRUCT_TWKB] structure from raw TWKB bytes.
     *
     * The spec requires `ss != 00` (empty TWKB is invalid), so [bytes] must be non-empty.
     * @param bytes The raw TWKB bytes to embed.
     * @return The start offset of the written structure.
     * @throws IllegalArgumentException if [bytes] is empty.
     */
    fun encodeTwkb(bytes: ByteArray): Int {
        require(bytes.isNotEmpty()) { "TWKB bytes must not be empty" }
        val start = end
        writeStructHeader(JB2_STRUCT_TWKB, bytes.size)
        var i = 0
        while (i < bytes.size) setInt8(end++, bytes[i++])
        return start
    }

    /**
     * Write a [JB2_STRUCT_BYTE_ARRAY] structure from raw bytes.
     *
     * The spec requires `ss != 00` (empty ByteArray is invalid), so [bytes] must be non-empty.
     * @param bytes The raw bytes to embed.
     * @return The start offset of the written structure.
     * @throws IllegalArgumentException if [bytes] is empty.
     */
    fun encodeByteArray(bytes: ByteArray): Int {
        require(bytes.isNotEmpty()) { "ByteArray must not be empty" }
        val start = end
        writeStructHeader(JB2_STRUCT_BYTE_ARRAY, bytes.size)
        var i = 0
        while (i < bytes.size) setInt8(end++, bytes[i++])
        return start
    }

    /**
     * Encode an [SpGeometry] as a [JB2_STRUCT_TWKB] structure.
     *
     * Calls [GeoUtil.toTWKB] to obtain the TWKB byte representation of the geometry and then
     * delegates to [encodeTwkb]. On the JS platform [GeoUtil.toTWKB] is a stub that returns
     * `null`; in that case [encodeNull] is emitted instead.
     * @param geometry The geometry to encode.
     * @return The start offset of the written value.
     */
    fun encodeGeometry(geometry: SpGeometry): Int {
        val bytes = GeoUtil.toTWKB(geometry)
        return if (bytes != null && bytes.isNotEmpty()) encodeTwkb(bytes) else encodeNull()
    }

    /**
     * Write an arbitrary value, recursing into maps and arrays.
     * @param value The value to write.
     * @return The offset of the value written.
     */
    @Suppress("UNCHECKED_CAST")
    fun encodeValue(value: Any?): Int {
        val start = end
        val references = memberReferences
        if (references != null && referenceNode >= 0) {
            val memberIndex = references.reference(referenceNode)
            if (memberIndex >= 0) {
                encodeRef(memberIndex, JB2_REF_BOOK_MEMBERS)
                return start
            }
        }
        when (value) {
            null -> encodeNull()
            is Char -> encodeStringValue(value.toString())
            is String -> encodeStringValue(value)
            is Boolean -> encodeBool(value)
            is Byte -> encodeInt32(value.toInt())
            is Short -> encodeInt32(value.toInt())
            is Int -> encodeInt32(value)
            is Long -> encodeInt64(value)
            is Float -> encodeFloat32(value)
            is Double -> if (Platform.canBeFloat32(value)) encodeFloat32(value.toFloat()) else encodeFloat64(value)
            is SpGeometry -> encodeGeometry(value)
            is TupleNumber -> encodeTupleNumber(
                value.databaseNumber,
                value.catalogNumber,
                value.collectionNumber,
                value.featureNumber,
                value.version
            )
            is ByteArray -> if (value.isNotEmpty()) encodeByteArray(value) else encodeNull()
            is MapProxy<*, *> -> if (value is ITagMap) encodeTagMap(value as MapProxy<String, *>) else encodeObject(value as MapProxy<String, *>)
            is ListProxy<*>   -> if (value is ITagList) encodeTagList(value) else encodeList(value)
            is Array<*> -> encodeArray(value as Array<Any?>)
            else -> throw IllegalArgumentException("Could not encode value for type: ${value::class}")
        }
        return start
    }

    // -----------------------------------------------------------------------
    // Local book (Dictionary structure) emission
    // -----------------------------------------------------------------------

    /**
     * Write the local book as a [Dictionary] structure (`11ss_0101`) at [end]. The dictionary
     * payload is the optional id followed by the interned strings (in index order).
     * @param id The dictionary id; `null` for an anonymous local book.
     * @return The start offset of the dictionary structure.
     */
    private fun encodeLocalDictionary(id: String?): Int {
        val payloadStart = end + 5 // reserve header
        end = payloadStart
        if (id != null) encodeString(id) else encodeNull()
        val byIndex = localDictByIndex
        if (byIndex != null) for (s in byIndex) encodeString(s)
        val payloadEnd = end
        val payloadSize = payloadEnd - payloadStart
        // Write header into the reserved space and copy backwards if smaller.
        val headerStart = payloadStart - 5
        end = headerStart
        writeStructHeader(JB2_STRUCT_DICTIONARY, payloadSize)
        val headerEnd = end
        if (headerEnd < payloadStart) {
            moveBytes(payloadStart, headerEnd, payloadSize)
            end = headerEnd + payloadSize
        } else {
            end = payloadEnd
        }
        return headerStart
    }

    // -----------------------------------------------------------------------
    // Tuple assembly
    // -----------------------------------------------------------------------

    /**
     * Assemble a JBON2 [Tuple] from a GeoJSON feature map.
     *
     * The produced bytes start with the `@JB\x02` file header (when [withHeader] is true), then a
     * [Tuple] structure (`11ss_1000`) whose content is the feature [Object] followed by the
     * embedded `local` [Book]. This is the minimal-but-conformant tuple; members/global books may
     * be appended by the caller in a later step.
     *
     * @param map The GeoJSON feature.
     * @param withHeader Whether to prepend the `@JB\x02` file header.
     * @return The JBON2 tuple bytes.
     */
    fun buildTupleFromMap(map: MapProxy<String, *>, withHeader: Boolean = true): ByteArray {
        clear()
        xyz = null
        // Encode the feature object into a temporary region first.
        val featureStart = encodeObject(map)
        return assembleTuple(featureStart, withHeader)
    }

    /**
     * Assemble a [Tuple] given that the feature object has already been written starting at
     * [featureStart] and ending at the current [end].
     *
     * Layout produced (content of the tuple structure):
     *   - feature [Object]
     *   - local [Book] (as a [Dictionary] holding interned strings)
     *
     * @param featureStart The offset where the feature object starts (usually `0`).
     * @param withHeader Whether to prepend the `@JB\x02` file header.
     * @return The JBON2 tuple bytes.
     */
    private fun assembleTuple(featureStart: Int, withHeader: Boolean): ByteArray {
        val featureEnd = end
        val featureSize = featureEnd - featureStart

        // Append the local book (dictionary) right after the feature.
        val localBookStart = end
        encodeLocalDictionary(null)
        val localBookEnd = end
        val localBookSize = localBookEnd - localBookStart

        val tupleContentSize = featureSize + localBookSize

        // Write the tuple header after everything else, then we copy into the final array.
        val tupleHeaderStart = end
        writeStructHeader(JB2_STRUCT_TUPLE, tupleContentSize)
        val tupleHeaderEnd = end
        val tupleHeaderSize = tupleHeaderEnd - tupleHeaderStart

        val headerSize = if (withHeader) JB2_MAGIC.size else 0
        val targetSize = headerSize + tupleHeaderSize + tupleContentSize
        val target = ByteArray(targetSize)
        var t = 0

        if (withHeader) {
            JB2_MAGIC.copyInto(target)
            t = JB2_MAGIC.size
        }
        // tuple header
        copyBytes(tupleHeaderStart, target, t, tupleHeaderSize)
        t += tupleHeaderSize
        // feature object
        copyBytes(featureStart, target, t, featureSize)
        t += featureSize
        // local book
        copyBytes(localBookStart, target, t, localBookSize)
        return target
    }

    /** Compact an already-written range. Validate mapped-view bounds/readonly state once; ByteArray.copyInto is overlap-safe and respects the view's backing-array offset. @since 3.0 */
    private fun moveBytes(source: Int, target: Int, count: Int) {
        if (count == 0) return
        prepareRead(source, count, byteLength)
        prepareWrite(target, count, false)
        val bytes = byteArray
        val offset = byteOffset
        bytes.copyInto(bytes, offset + target, offset + source, offset + source + count)
    }

    /** Copy an already-written range into a fresh tuple result, not a caller-owned payload. @since 3.0 */
    private fun copyBytes(source: Int, target: ByteArray, targetOffset: Int, count: Int) {
        if (count == 0) return
        prepareRead(source, count, byteLength)
        val offset = byteOffset
        byteArray.copyInto(target, targetOffset, offset + source, offset + source + count)
    }
}
