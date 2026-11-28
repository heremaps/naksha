@file:Suppress("OPT_IN_USAGE")

package naksha.model

import naksha.base.JsEnum
import naksha.base.illegalArg
import kotlin.js.JsExport
import kotlin.js.JsStatic
import kotlin.jvm.JvmField
import kotlin.jvm.JvmStatic
import kotlin.reflect.KClass

/**
 * How the binary `feature` payload of a [Tuple] is serialized.
 *
 * Stored per-collection (see [naksha.model.objects.NakshaCollection.dataEncoding]) and propagated
 * onto each decoded [Metadata.dataEncoding] so [Naksha.decodeFeature] / [Naksha.encodeFeature]
 * know how to (un)pack the bytes.
 *
 * @since 3.0
 */
@JsExport
class DataEncoding : JsEnum() {
    @Suppress("NON_EXPORTABLE_TYPE")
    override fun namespace(): KClass<out JsEnum> = DataEncoding::class

    override fun initClass() {}

    /**
     * The stable numeric tag for this encoding. May be used by storage implementations that
     * need to persist and dispatch on the encoding at runtime.
     */
    var intValue: Int = 0
        private set

    /**
     * Whether the payload is GZIP-compressed before/after the inner encoder.
     */
    var gzip: Boolean = false
        private set

    @Suppress("MemberVisibilityCanBePrivate")
    companion object DataEncoding_C {
        // Tags 0..3 were used by retired formats and must not be reassigned.
        internal const val JBON2_VALUE = 4
        internal const val JBON2_GZIP_VALUE = 5

        /**
         * [JBON2](https://github.com/heremaps/naksha/blob/v3/docs/latest/JBON2.md), uncompressed.
         */
        @JsStatic
        @JvmField
        val JBON2 = defIgnoreCase(DataEncoding::class, "JBON2") { self ->
            self.intValue = JBON2_VALUE
            self.gzip = false
        }

        /**
         * [JBON2](https://github.com/heremaps/naksha/blob/v3/docs/latest/JBON2.md), GZIP-compressed.
         */
        @JsStatic
        @JvmField
        val JBON2_GZIP = defIgnoreCase(DataEncoding::class, "JBON2_GZIP") { self ->
            self.intValue = JBON2_GZIP_VALUE
            self.gzip = true
        }

        private val FROM_VALUE = mapOf(
            JBON2_VALUE to JBON2,
            JBON2_GZIP_VALUE to JBON2_GZIP,
        )

        /**
         * Default encoding for new collections and admin reads when nothing else is configured.
         *
         * Defaults to [JBON2_GZIP].
         */
        @JsStatic
        @JvmField
        val DEFAULT = JBON2_GZIP

        /**
         * Look up a [DataEncoding] by its [intValue]. @since 3.0
         */
        @JsStatic
        @JvmStatic
        fun fromValue(value: Int): DataEncoding = FROM_VALUE[value] ?: throw illegalArg("Unsupported data encoding tag: $value")

        /**
         * Look up a [DataEncoding] by its string name. @since 3.0
         */
        @JsStatic
        @JvmStatic
        fun fromString(name: String): DataEncoding {
            val upper = name.uppercase()
            return when (upper) {
                "JBON2" -> JBON2
                "JBON2_GZIP" -> JBON2_GZIP
                else -> throw illegalArg("Unsupported data encoding: $name")
            }
        }
    }
}
