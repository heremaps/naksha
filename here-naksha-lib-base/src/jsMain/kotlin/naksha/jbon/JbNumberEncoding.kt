package naksha.jbon

import naksha.base.illegalArg
import kotlin.js.jsTypeOf

internal actual fun JbEncoder.encodePlatformNumber(value: Any?): Int = when (jsTypeOf(value)) {
  "bigint" -> {
    val number = value as Long
    if (number < Long.MIN_VALUE || number > Long.MAX_VALUE) throw illegalArg("JBON2 integer is outside the signed 64-bit range")
    encodeInt64(number)
  }
  // Kotlin's Byte, Short, Int, Float and Double checks all accept the same JS Number.
  "number" -> encodeJsNumber(value as Double)
  else -> -1
}

private fun JbEncoder.encodeJsNumber(number: Double): Int {
  if (js("Object.is(number, -0)").unsafeCast<Boolean>()) return encodeFullFloat32(number.toFloat())
  if (js("Number.isSafeInteger(number)").unsafeCast<Boolean>()) {
    if (number >= Int.MIN_VALUE.toDouble() && number <= Int.MAX_VALUE.toDouble()) return encodeInt32(number.toInt())
    return encodeInt64(number.toLong())
  }
  // An unsafe whole Number may already have been rounded by JS. Keep it as a Double rather than claiming an exact Int64.
  if (!js("Number.isInteger(number)").unsafeCast<Boolean>() && js("Math.fround(number) === number").unsafeCast<Boolean>()) {
    return encodeFloat32(number.toFloat())
  }
  return encodeFloat64(number)
}
