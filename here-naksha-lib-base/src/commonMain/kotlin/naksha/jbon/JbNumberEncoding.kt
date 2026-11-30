package naksha.jbon

/** Platform-specific numeric dispatch, or `-1` to continue with the normal Kotlin type checks. @since 3.0 */
internal expect fun JbEncoder.encodePlatformNumber(value: Any?): Int
