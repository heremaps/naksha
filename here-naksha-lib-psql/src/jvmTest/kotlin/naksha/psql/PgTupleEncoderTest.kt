package naksha.psql

import naksha.base.AnyObject
import naksha.jbon.BookType
import naksha.jbon.JbBook
import naksha.jbon.JbEncoder
import naksha.jbon.JbEncoding
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PgTupleEncoderTest {
  @Test
  fun parallelPayloadsMatchSerialAndKeepTheOriginalStructuredBook() {
    val book = JbBook(BookType.GLOBAL_BOOK, arrayOf(body()))
    val encoding = JbEncoding(JbBook(BookType.MEMBER_BOOK, emptyArray(), emptyArray()), globalBook = book)
    val jobs = List(140) { i -> AnyObject().apply { setRaw("number", i); setRaw("body", body()) } to encoding }
    assertTrue(PgTupleEncoder.canShareWork(jobs))
    val expected = jobs.map { JbEncoder.encode(it.first, it.second) }
    val actual = PgTupleEncoder.encode(jobs)
    for (i in expected.indices) {
      assertContentEquals(expected[i].featureBytes, actual[i].featureBytes)
      assertSame(book, actual[i].globalBook)
    }
  }

  @Test
  fun sharedBackingObjectsFallBackToSerial() {
    val shared = body()
    val encoding = JbEncoding(JbBook(BookType.MEMBER_BOOK, emptyArray(), emptyArray()))
    val jobs = List(2) { AnyObject().apply { setRaw("body", shared) } to encoding }
    assertFalse(PgTupleEncoder.canShareWork(jobs))
  }

  private fun body(): AnyObject = AnyObject().apply { setRaw("field", "common nested value") }
}
