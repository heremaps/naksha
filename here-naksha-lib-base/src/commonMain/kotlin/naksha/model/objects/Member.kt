@file:Suppress("OPT_IN_USAGE")

package naksha.model.objects

import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.IdTextType
import naksha.base.illegalId
import naksha.base.JsEnum
import naksha.base.ListProxy
import naksha.base.MapProxy
import naksha.base.NotNullEnum
import naksha.base.NotNullProperty
import naksha.base.NullableProperty
import naksha.base.PlatformList
import naksha.base.PlatformMap
import naksha.base.Proxy
import naksha.geo.SpGeometry
import naksha.base.NakshaError.NakshaErrorCompanion.ILLEGAL_ARGUMENT
import naksha.base.NakshaError.NakshaErrorCompanion.ILLEGAL_STATE
import naksha.base.NakshaException
import naksha.base.Platform.PlatformCompanion.UNDEFINED
import naksha.base.PlatformIterator
import naksha.base.PlatformMapApi
import naksha.base.PlatformMapApi.PlatformMapApiCompanion.map_iterator
import naksha.base.PlatformUtil
import naksha.base.PlatformUtil.PlatformUtilCompanion.hashCodeOf
import naksha.model.TagList
import naksha.model.TagMap
import naksha.model.Tuple
import naksha.base.TupleNumber
import naksha.base.illegalState
import naksha.base.platformHash
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.jvm.JvmOverloads

// TODO: We need an immutable version of this, because this actually allows mutation.

/**
 * A materialized part of a feature.
 *
 * At write time, the storage walks the feature using [path], extracts the value, coerces it to the [dataType], and stores it in a storage-specific location derived from the [name]. The value is removed from the feature, and instead of the actual value a reference into the dedicated storage place is added, so that when decoding the feature, it can be copied back.
 *
 * The [name] must be a valid Naksha identifier. Mandatory members are injected by the storage and **must not** be redeclared by the client with a different type, but they can be relocated to a different [JsonPath]. Mandatory members are:
 * - [Tuple-Number][naksha.model.objects.StandardMembers.StandardMembers_C.Tn]
 * - [Id][naksha.model.objects.StandardMembers.StandardMembers_C.Id]
 * - [Feature-Number][naksha.model.objects.StandardMembers.StandardMembers_C.FeatureNumber]
 * - [Feature-Version][naksha.model.objects.StandardMembers.StandardMembers_C.FeatureVersion]
 * - [NextVersion][naksha.model.objects.StandardMembers.StandardMembers_C.NextVersion]
 * - [GlobalBookFeatureNumber][naksha.model.objects.StandardMembers.StandardMembers_C.GlobalBookFeatureNumber]
 * - [Feature][naksha.model.objects.StandardMembers.StandardMembers_C.FeatureBytes]
 *
 * If [path] is not explicitly set, the implicit path defaults to `["properties", <name>]`.
 * @since 3.0
 */
@JsExport
open class Member() : AnyObject(), Comparator<Member> {

    /**
     * Construct a member with a name and the given data type.
     * @param name the member name.
     * @param dataType the data type; defaults to [MemberType.STRING].
     * @param path the JSON path to read the value from; defaults to `["properties", name]` when null.
     * @since 3.0
     */
    @JvmOverloads
    @JsName("MemberNew")
    constructor(name: String, dataType: MemberType = MemberType.STRING, path: JsonPath? = null) : this() {
        this.name = name
        this.dataType = dataType
        this.path = path ?: JsonPath("properties", name)
        this.path.validate()
    }

    /**
     * Construct a member copy with a different path, used to relocate the member to a different place.
     *
     * Specifically, this is used to relocate the Tuple-Number and other mandatory members into the deprecated XYZ namespace.
     * @param origin The member to create a copy of.
     * @param path The new path to relocate the member to.
     * @since 3.0
     */
    @JsName("MemberRelocateTo")
    constructor(origin: Member, path: JsonPath) : this() {
        if (origin.isVirtual()) throw NakshaException(ILLEGAL_ARGUMENT, "Virtual members can't be copied")
        this.name = origin.name
        this.dataType = origin.dataType
        this.path = path
        this.path.validate()
    }

    /**
     * The logical member/book name, preserved without normalization or storage-specific aliasing. Accepts classifications through [IdTextType.UNSAFE]; internal, reserved and illegal names are rejected. Must not conflict with a built-in member unless declared with exactly the same [dataType].
     * @since 3.0
     */
    var name: String
        get() = declaredName
        set(value) {
            if (!IdTextType.UNSAFE.accepts(IdTextType.classify(value))) throw illegalId("Invalid custom member name")
            declaredName = value
        }

    private var declaredName: String by NAME
    private var _id_org: String? = null
    private var _id_val: Id? = null

    /**
     * Hidden virtual identifier derived on demand from [name], never added to the serialized member map. Reuses the same [Id] instance while the name has the same string identity; a different name instance refreshes the cache, even when its text is equal.
     * @throws NakshaException with [naksha.base.NakshaError.ILLEGAL_ID] for an invalid custom member name, including names loaded directly into the underlying map.
     * @since 3.0
     */
    val id: Id
        get() {
            val name = this.name
            val cached = _id_val
            @Suppress("StringReferentialEquality")
            if (cached != null && name === _id_org) return cached
            val id = Id(name)
            if (!IdTextType.UNSAFE.accepts(id.textType)) throw illegalId("Invalid custom member name")
            _id_org = name
            _id_val = id
            return id
        }

    /** True iff the underlying map has an entry for [name]. */
    fun hasName(): Boolean = hasRaw("name")

    /** Remove [name] from the underlying map; returns this for chaining. */
    fun removeName(): Member {
        removeRaw("name")
        return this
    }

    /** Fluent setter for [name]; returns this for chaining. */
    fun withName(value: String): Member {
        name = value
        return this
    }

    /**
     * The data type used to materialize this member.
     * @since 3.0
     */
    var dataType: MemberType by DATA_TYPE

    /**
     * The index of this member in the storage; the index is set by the storage ones a collection is created.
     *
     * This value is maintained by the storage; it **MUST NOT** be modified by clients. Storages may manage this value or ignore it, this is implementation dependent. Changes done by the client are ignored by the storage.
     * @since 3.0
     */
    val index: Int? by INDEX

    /** True iff the underlying map has an entry for [dataType]. */
    fun hasDataType(): Boolean = hasRaw("dataType")

    /** Remove [dataType] from the underlying map; returns this for chaining. */
    fun removeDataType(): Member {
        removeRaw("dataType")
        return this
    }

    /** Fluent setter for [dataType]; returns this for chaining. */
    fun withDataType(value: MemberType): Member {
        dataType = value
        return this
    }

    /**
     * The JSON path to read the value from at write time. If `null`, the storage defaults to `["properties", name]`.
     *
     * Each segment must match `^[A-Za-z_][A-Za-z0-9_]*$`. There is no array indexing in v3.0.
     * @since 3.0
     */
    var path: JsonPath by PATH

    /** Fluent setter for [path]; returns this for chaining. */
    fun withPath(value: JsonPath?): Member {
        path = value ?: JsonPath("properties", name)
        return this
    }

    /**
     * The retain option of the member, defaulting to [ON][MemberRetain.ON].
     *
     * Defines what happens to member values, when extracting the values. Possible options are:
     * - [ON][MemberRetain.ON] — Keep the value in the object when extraction fails or would lose information _(default)_
     * - [OFF][MemberRetain.OFF] — Do not keep the value in the object, no matter if the extraction succeeded or failed _(potential data loss)_.
     * - [ALWAYS][MemberRetain.ALWAYS] — Always keep the value in the object, no matter if the extraction succeeded or failed _(data duplication)_.
     * @since 3.0
     * @see MemberRetain
     */
    var retain: MemberRetain by RETAIN

    /** Optional database compression for a byte-array member. Null keeps the storage default. @since 3.0 */
    var storageCompression: Boolean? by STORAGE_COMPRESSION

    /** Fluent setter for [retain]; returns this for chaining. */
    fun withRetain(value: MemberRetain?): Member {
        retain = value ?: MemberRetain.ON
        return this
    }

    /**
     * If the index should be build conditional, so, if the value is `null` excludes the member from indexing _(defaults to **true**)_.
     *
     * An index being conditional makes the index actually free of cost as long as the member value is no valid value. However, it means that the index can only be utilized if searching for a value that is not `null`, that means for example a member query like [is null][naksha.model.request.ops.IsNull] will not use the index. When your application does not care for `null` values, you should leave the setting to the default to avoid storage and indexing cost for `null` values.
     *
     * You can explicitly turn this feature _off_, if you need to query for `null` values.
     * @since 3.0
     */
    var conditional: Boolean by BOOLEAN_TRUE

    /** Fluent setter for [conditional]; returns this for chaining. */
    fun withConditional(value: Boolean): Member {
        conditional = value
        return this
    }

    /**
     * Read this member from the given proxy using the [path] of this member.
     * @param proxy The proxy to read.
     * @return the value of member in that proxy.
     */
    fun read(proxy: Proxy): Any? = proxy.getPath(path)

    /**
     * Whether this member is a storage-managed mandatory member. When `true`, the storage controls the DDL for this member. Defaults to `false`.
     * @since 3.0
     */
    private var mandatory: Boolean by BOOLEAN_FALSE

    /** Fluent setter for [mandatory]; returns this for chaining. */
    internal fun withMandatory(value: Boolean = true): Member {
        mandatory = value
        return this
    }

    /** True if this member is mandatory. */
    fun isMandatory(): Boolean = mandatory

    private var virtual: Boolean by BOOLEAN_FALSE

    /** Fluent setter for [virtual]; returns this for chaining. */
    internal fun withVirtual(): Member {
        this.virtual = true
        return this
    }

    /**
     * True if this member is a virtual member.
     */
    fun isVirtual(): Boolean = virtual

    /**
     * Check if this member is the same as the given one, so [name] and [dataType] match.
     * @param other the other member to test against.
     * @return _true_ if the two members are the same; _false_ otherwise.
     * @since 3.0
     */
    infix fun eq(other: Member?): Boolean = isSameAs(other)

    /**
     * Tests if this member has the same [name] and [dataType] as the given `other` member, optionally comparing the [path][Member.path] as well.
     * @param other The member to compare this member with.
     * @param comparePath If the path must be the same as well, defaults to _false_.
     * @return _true_ if the two members are the same; _false_ otherwise.
     * @since 3.0
     */
    @JvmOverloads
    fun isSameAs(other: Member?, comparePath: Boolean = false): Boolean {
        if (other == null) return false
        if (this === other) return true
        // We require same name and data-type, but not same JSON path.
        if (name != other.name) return false
        if (dataType != other.dataType) return false
        if (comparePath && !path.contentDeepEquals(other.path)) return false
        return true
    }

    /**
     * Ensures that the given `other` member is the same as this, so with the same [name], [dataType], and optionally the same [path].
     *
     * The purpose of the method is generally to do somthing like this:
     * ```kotlin
     * val member = Id.asOther(members["id"])
     * ```
     * Which will return the given custom member, ensuring that it still is the standard `id` member, but allows different paths.
     * @param other The member to compare this with.
     * @param comparePath If the path must be the same as well, defaults to _false_.
     * @return The `other` member, if it is the same as this.
     * @throws NakshaException with error [ILLEGAL_STATE], when the given `other` members does not match this member.
     */
    @JvmOverloads
    fun asOther(other: Member?, comparePath: Boolean = false): Member {
        if (other == null) throw illegalState("The other member is NULL")
        if (other === this) return other
        // We require same name and data-type, but not same JSON path.
        if (name != other.name) {
            throw illegalState("The other member has different name: '${other.name}', expected: '${name}'")
        }
        if (dataType !== other.dataType) {
            throw illegalState("The other member has wrong data type: '${other.dataType}', expected '${dataType}'")
        }
        if (comparePath && !path.contentDeepEquals(other.path)) {
            throw illegalState("The other member has a different path: '${other.path.joinToString("->")}', expected: '${path.joinToString("->")}'")
        }
        return other
    }

    /**
     * Helper to read a [TupleNumber] form the given feature.
     * @param feature The feature to read from.
     * @return the read value or `null`, if the feature does not store a valid value at the member path.
     */
    fun readTupleNumber(feature: MapProxy<*,*>): TupleNumber? {
        val raw = feature.getPath(path)
        if (raw is TupleNumber) return raw
        if (raw is String) return TupleNumber.fromStringOrGuid(raw)
        if (raw is ByteArray) return TupleNumber.fromByteArray(raw)
        return null
    }

    /**
     * Helper to read a string form the given feature.
     * @param feature The feature to read from.
     * @return the read value or `null`, if the feature does not store a valid value at the member path.
     */
    fun readBoolean(feature: MapProxy<*,*>): Boolean? {
        val raw = feature.getPath(path)
        if (raw is Boolean) return raw
        return null
    }

    /**
     * Helper to read a string form the given feature.
     * @param feature The feature to read from.
     * @return the read value or `null`, if the feature does not store a valid value at the member path.
     */
    fun readString(feature: MapProxy<*,*>): String? {
        val raw = feature.getPath(path)
        if (raw is String) return raw
        return null
    }

    /**
     * Reads the [id][StandardMembers.Id] from the [path] of the given feature.
     * @param feature The feature to read from.
     * @return the read [Id] or `null`, if the feature does not store a valid value at the [path].
     * @since 3.0
     */
    fun readId(feature: MapProxy<*,*>): Id? {
        val raw = feature.getPath(path)
        if (raw is Id) return raw
        if (raw is String) return Id(raw)
        if (raw is Long) return Id(raw)
        return null
    }

    /**
     * Helper to read a 64-bit integer form the given feature.
     * @param feature The feature to read from.
     * @return the read value or `null`, if the feature does not store a valid value at the member path.
     */
    fun readLong(feature: MapProxy<*,*>): Long? {
        val raw = feature.getPath(path)
        if (raw is Long) return raw
        if (raw is Number) return raw.toLong()
        return null
    }

    /**
     * Helper to read a 64-bit floating point number form the given feature.
     * @param feature The feature to read from.
     * @return the read value or `null`, if the feature does not store a valid value at the member path.
     */
    fun readDouble(feature: MapProxy<*,*>): Double? {
        val raw = feature.getPath(path)
        if (raw is Double) return raw
        if (raw is Number) return raw.toDouble()
        return null
    }

    /**
     * Helper to read a 64-bit floating point number form the given feature.
     * @param feature The feature to read from.
     * @return the read value or `null`, if the feature does not store a valid value at the member path.
     */
    fun readGeometry(feature: MapProxy<*,*>): SpGeometry? {
        val raw = feature.getPath(path)
        if (raw is SpGeometry) return raw
        return null
    }

    /**
     * Helper to read a 64-bit floating point number form the given feature.
     * @param feature The feature to read from.
     * @return the read value or `null`, if the feature does not store a valid value at the member path.
     */
    fun readByteArray(feature: MapProxy<*,*>): ByteArray? {
        val raw = feature.getPath(path)
        if (raw is ByteArray) return raw
        return null
    }

    /**
     * Helper to read a [TagMap] form the given feature.
     * @param feature The feature to read from.
     * @return the read value or `null`, if the feature does not store a valid value at the member path.
     */
    fun readTagMap(feature: MapProxy<*,*>): TagMap? {
        val raw = feature.getPath(path)
        if (raw is TagMap) return raw
        if (raw is MapProxy<*,*>) return raw.proxy(TagMap::class)
        if (raw is PlatformMap) return raw.proxy(TagMap::class)
        return null
    }

    /**
     * Helper to read a [TagMap] form the given feature.
     * @param feature The feature to read from.
     * @return the read value or `null`, if the feature does not store a valid value at the member path.
     */
    fun readTagList(feature: MapProxy<*,*>): TagList? {
        val raw = feature.getPath(path)
        if (raw is TagList) return raw
        if (raw is ListProxy<*>) return raw.proxy(TagList::class)
        if (raw is PlatformList) return raw.proxy(TagList::class)
        return null
    }

    /**
     * Helper to read a [TupleNumber] from the given tuple.
     * @param tuple The tuple to read from.
     * @return the read value or `null`, if the tuple does not store a valid value for this member.
     * TODO: When no such member exists in membersBook, should search along [path] in [tuple.featureBytes], but currently cannot due to JbDecoder2 limits.
     */
    @JsName("getTupleNumberFromTuple")
    fun readTupleNumber(tuple: Tuple): TupleNumber? {
        val raw = tuple.membersBook[this.name] ?: return null
        if (raw is TupleNumber) return raw
        if (raw is String) return TupleNumber.fromStringOrGuid(raw)
        if (raw is ByteArray) return TupleNumber.fromByteArray(raw)
        return null
    }

    /**
     * Helper to read a boolean from the given tuple.
     * @param tuple The tuple to read from.
     * @return the read value or `null`, if the tuple does not store a valid value for this member.
     * TODO: When no such member exists in membersBook, should search along [path] in [tuple.featureBytes], but currently cannot due to JbDecoder2 limits.
     */
    @JsName("getBooleanFromTuple")
    fun readBoolean(tuple: Tuple): Boolean? {
        val raw = tuple.membersBook[this.name]
        if (raw is Boolean) return raw
        return null
    }

    /**
     * Helper to read a string from the given tuple.
     * @param tuple The tuple to read from.
     * @return the read value or `null`, if the tuple does not store a valid value for this member.
     * TODO: When no such member exists in membersBook, should search along [path] in [tuple.featureBytes], but currently cannot due to JbDecoder2 limits.
     */
    @JsName("getStringFromTuple")
    fun readString(tuple: Tuple): String? {
        val raw = tuple.membersBook[this.name]
        if (raw is String) return raw
        return null
    }

    /**
     * Reads the current member as [Id] from the given [Tuple].
     * @param tuple The tuple to read from.
     * @return the read [Id] or `null`, if the member does not store an identifier.
     * @since 3.0
     */
    @JsName("getIdFromTuple")
    fun readId(tuple: Tuple): Id? {
        if (this.name == StandardMembers.Id.name) return tuple.id
        val raw = tuple.membersBook[this.name]
        if (raw is Id) return raw
        if (raw is String) return Id(raw)
        if (raw is Long) return Id(raw)
        return null
    }

    /**
     * Helper to read a 64-bit integer from the given tuple.
     * @param tuple The tuple to read from.
     * @return the read value or `null`, if the tuple does not store a valid value for this member.
     * TODO: When no such member exists in membersBook, should search along [path] in [tuple.featureBytes], but currently cannot due to JbDecoder2 limits.
     */
    @JsName("getInt64FromTuple")
    fun readLong(tuple: Tuple): Long? {
        val raw = tuple.getMember(this)
        if (raw is Long) return raw
        if (raw is Number) return raw.toLong()
        return null
    }

    /**
     * Helper to read a 64-bit floating point number from the given tuple.
     * @param tuple The tuple to read from.
     * @return the read value or `null`, if the tuple does not store a valid value for this member.
     * TODO: When no such member exists in membersBook, should search along [path] in [tuple.featureBytes], but currently cannot due to JbDecoder2 limits.
     */
    @JsName("getDoubleFromTuple")
    fun readDouble(tuple: Tuple): Double? {
        val raw = tuple.membersBook[this.name]
        if (raw is Double) return raw
        if (raw is Number) return raw.toDouble()
        return null
    }

    /**
     * Helper to read a geometry from the given tuple.
     * @param tuple The tuple to read from.
     * @return the read value or `null`, if the tuple does not store a valid value for this member.
     * TODO: When no such member exists in membersBook, should search along [path] in [tuple.featureBytes], but currently cannot due to JbDecoder2 limits.
     */
    @JsName("getGeometryFromTuple")
    fun readGeometry(tuple: Tuple): SpGeometry? {
        val raw = tuple.membersBook[this.name]
        if (raw is SpGeometry) return raw
        return null
    }

    /**
     * Helper to read a byte array from the given tuple.
     * @param tuple The tuple to read from.
     * @return the read value or `null`, if the tuple does not store a valid value for this member.
     * TODO: When no such member exists in membersBook, should search along [path] in [tuple.featureBytes], but currently cannot due to JbDecoder2 limits.
     */
    @JsName("getByteArrayFromTuple")
    fun readByteArray(tuple: Tuple): ByteArray? {
        val raw = tuple.membersBook[this.name]
        if (raw is ByteArray) return raw
        return null
    }

    /**
     * Helper to read a [TagMap] from the given tuple.
     * @param tuple The tuple to read from.
     * @return the read value or `null`, if the tuple does not store a valid value for this member.
     * TODO: When no such member exists in membersBook, should search along [path] in [tuple.featureBytes], but currently cannot due to JbDecoder2 limits.
     */
    @JsName("getTagMapFromTuple")
    fun readTagMap(tuple: Tuple): TagMap? {
        val raw = tuple.membersBook[this.name]
        if (raw is TagMap) return raw
        if (raw is MapProxy<*,*>) return raw.proxy(TagMap::class)
        if (raw is PlatformMap) return raw.proxy(TagMap::class)
        return null
    }

    /**
     * Helper to read a [TagList] from the given tuple.
     * @param tuple The tuple to read from.
     * @return the read value or `null`, if the tuple does not store a valid value for this member.
     * TODO: When no such member exists in membersBook, should search along [path] in [tuple.featureBytes], but currently cannot due to JbDecoder2 limits.
     */
    @JsName("getTagListFromTuple")
    fun readTagList(tuple: Tuple): TagList? {
        val raw = tuple.membersBook[this.name]
        if (raw is TagList) return raw
        if (raw is ListProxy<*>) return raw.proxy(TagList::class)
        if (raw is PlatformList) return raw.proxy(TagList::class)
        return null
    }

    /**
     * Helper to write a member value to the given feature.
     * @param feature The feature to write to.
     * @return the previous value.
     * @throws RuntimeException If the given feature has a broken path, so the path requires an array, but an object exists already.
     */
    fun write(feature: MapProxy<*,*>, value: Any?): Any? = feature.setPath(value, path)

    /**
     * Helper to delete a member from the given feature.
     * @param feature The feature to modify.
     * @return the value that has been removed.
     * @throws RuntimeException If the given feature has a broken path, so the path requires an array, but an object exists already.
     */
    fun delete(feature: MapProxy<*,*>): Any? = feature.setPath(UNDEFINED, path)

    override fun compare(a: Member, b: Member): Int = a.dataType.byteAlignment - b.dataType.byteAlignment

    companion object Member_C {
        private val NAME = NotNullProperty<Member, String>(String::class, name = "name") { _, _ -> "" }
        private val DATA_TYPE = NotNullEnum<Member, MemberType>(MemberType::class) { _, _ -> MemberType.STRING }
        private val INDEX = NullableProperty<Member, Int>(Int::class)
        private val PATH = NotNullProperty<Member, JsonPath>(JsonPath::class) { self, _ -> JsonPath("properties", self.name) }
        private val RETAIN = NotNullProperty<Member, MemberRetain>(MemberRetain::class) { self, name ->
            val raw = self.getRaw(name)
            if (raw != null) {
                val value = JsEnum.getDefined(raw, MemberRetain::class)
                if (value != null) return@NotNullProperty value
            }
            MemberRetain.ON
        }
        private val BOOLEAN_FALSE = NotNullProperty<Member, Boolean>(Boolean::class) { _, _ -> false }
        private val BOOLEAN_TRUE = NotNullProperty<Member, Boolean>(Boolean::class) { _, _ -> true }
        private val STORAGE_COMPRESSION = NullableProperty<Member, Boolean>(Boolean::class)
    }

    /**
     * Returns the concrete subtype of this member.
     * @return the concrete subtype of this member, for example [BoolMember]
     * @since 3.0
     */
    fun subType(): Member {
        val klass = this::class
        if (klass != Member::class) return this
        return when (dataType) {
            MemberType.BOOLEAN -> proxy(BoolMember::class)
            MemberType.INT8 -> proxy(Int8Member::class)
            MemberType.INT16 -> proxy(Int16Member::class)
            MemberType.INT32 -> proxy(Int32Member::class)
            MemberType.INT64 -> proxy(Int64Member::class)
            MemberType.FLOAT32 -> proxy(Float32Member::class)
            MemberType.FLOAT64 -> proxy(Float64Member::class)
            MemberType.STRING -> proxy(StringMember::class)
            MemberType.BYTE_ARRAY -> proxy(ByteArrayMember::class)
            MemberType.TUPLE_NUMBER -> proxy(TupleNumberMember::class)
            MemberType.SPATIAL -> proxy(SpatialMember::class)
            MemberType.TAG_MAP -> proxy(TagMapMember::class)
            MemberType.TAG_LIST -> proxy(TagListMember::class)
            else -> this
        }
    }

    fun asBoolMember(): BoolMember = proxy(BoolMember::class)
    fun asInt8Member(): Int8Member = proxy(Int8Member::class)
    fun asInt16Member(): Int16Member = proxy(Int16Member::class)
    fun asInt32Member(): Int32Member = proxy(Int32Member::class)
    fun asInt64Member(): Int64Member = proxy(Int64Member::class)
    fun asFloat32Member(): Float32Member = proxy(Float32Member::class)
    fun asFloat64Member(): Float64Member = proxy(Float64Member::class)
    fun asStringMember(): StringMember = proxy(StringMember::class)
    fun asByteArrayMember(): ByteArrayMember = proxy(ByteArrayMember::class)
    fun asTupleNumberMember(): TupleNumberMember = proxy(TupleNumberMember::class)
    fun asSpatialMember(): SpatialMember = proxy(SpatialMember::class)
    fun asTagMapMember(): TagMapMember = proxy(TagMapMember::class)
    fun asTagListMember(): TagListMember = proxy(TagListMember::class)

    override fun hashCode(): Int = this.platformHash()
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other is Member) return this.platformHash() == other.platformHash()
        return false
    }
    override fun toString(): String = name
}
