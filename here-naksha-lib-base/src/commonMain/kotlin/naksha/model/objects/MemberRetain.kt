package naksha.model.objects

import naksha.base.JsEnum
import kotlin.js.JsExport
import kotlin.jvm.JvmField
import kotlin.reflect.KClass

/**
 * The enumeration of the possible retain strategy for [Member] values.
 * @since 3.0
 * @see Member
 * @see ON
 * @see OFF
 * @see ALWAYS
 */
@JsExport
class MemberRetain : JsEnum() {
    override fun namespace(): KClass<out JsEnum> = MemberRetain::class
    override fun initClass() {}

    companion object MemberRetain_C {
        /**
         * Keep the original value inline at the configured [JsonPath] if it cannot be extracted losslessly as the desired [MemberType]. When a processor runs, its result takes precedence unless it cannot be coerced to the member type. Returning null or undefined removes the value.
         * @since 3.0
         * @see MemberRetain
         */
        @JvmField
        val ON = defIgnoreCase(MemberRetain::class, "on")

        /**
         * The member value should not retain in the feature at the configured [JsonPath], even if it does not match the desired [MemberType]. This causes data loss, because values not matching the type are removed when encoding.
         * @since 3.0
         * @see MemberRetain
         */
        @JvmField
        val OFF = defIgnoreCase(MemberRetain::class, "off")

        /**
         * Keep the original value inline at the configured [JsonPath], even if it can be extracted losslessly. This can duplicate storage. If a member processor runs, treat this mode as [ON] so a valid server-side result takes precedence.
         * @since 3.0
         * @see MemberRetain
         */
        @JvmField
        val ALWAYS = defIgnoreCase(MemberRetain::class, "always")
    }
}
