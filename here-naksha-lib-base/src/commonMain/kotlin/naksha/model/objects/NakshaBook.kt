package naksha.model.objects

import naksha.base.AnyList
import naksha.base.Id
import naksha.base.NotNullProperty
import naksha.base.NullableProperty
import naksha.base.StringList
import naksha.base.illegalArg
import naksha.jbon.BookType
import naksha.jbon.IBook
import naksha.jbon.JbBook
import kotlin.js.JsExport
import kotlin.js.JsName

/** A client-facing Naksha feature containing a positional book. @since 3.0 */
@Suppress("OPT_IN_USAGE")
@JsExport
class NakshaBook() : NakshaFeature(), IBook {
  @JsName("ofId")
  constructor(id: String) : this() { this.id = id }

  override fun featureTypeDefaultValue(): String = FEATURE_TYPE

  var memberNames: StringList? by NAMES
  var memberValues: AnyList by VALUES

  override val bookType: BookType
    get() = when (val type = getRaw("book_type")) {
      null, 2 -> BookType.GLOBAL_BOOK
      0 -> BookType.LOCAL_BOOK
      1 -> BookType.MEMBER_BOOK
      else -> throw illegalArg("Invalid NakshaBook type: $type")
    }

  override val databaseNumber: Long? get() = tupleNumber?.databaseNumber
  override val featureNumber: Long? get() = tupleNumber?.featureNumber
  override val length: Int get() = memberValues.size
  // Map access belongs to the feature; getNamedValue() accesses named book slots.
  override fun get(key: String): Any? = super<NakshaFeature>.get(key)
  override fun get(index: Int): Any? = memberValues.getOrNull(index)
  override fun getStringAt(index: Int): String? = get(index) as? String
  override fun hasNames(): Boolean = memberNames != null
  override fun getNameAt(index: Int): String? = memberNames?.getOrNull(index)
  override fun indexOfName(name: String): Int = memberNames?.indexOf(name) ?: -1

  /** Create a private, identified snapshot for use by this database's codec. @since 3.0 */
  fun snapshot(database: Id): JbBook {
    val feature = Id(id)
    if (tupleNumber?.let { it.databaseNumber != database.number || it.featureNumber != feature.number } == true) {
      throw illegalArg("Stored book identity differs from its destination or ID")
    }
    val values = memberValues
    val names = memberNames
    return JbBook(bookType, Array(values.size) { values[it] }, names?.let { list ->
      Array(list.size) { list[it] ?: throw illegalArg("Missing Book member name at slot $it") }
    }, database.number, database.text.takeIf { database.number < 0L }, feature.number,
      feature.text.takeIf { feature.number < 0L })
  }

  companion object {
    const val FEATURE_TYPE = "naksha.Book"
    const val GLOBAL_STORAGE_VERSION = 4L
    private val NAMES = NullableProperty<NakshaBook, StringList>(StringList::class)
    private val VALUES = NotNullProperty<NakshaBook, AnyList>(AnyList::class) { _, _ -> AnyList() }

    /** Materialize a fresh client feature, copying every exposed book value. @since 3.0 */
    fun fromBook(book: IBook): NakshaBook = NakshaBook().apply {
      featureType = FEATURE_TYPE
      val text = book.id ?: book.featureNumber?.takeIf { it >= 0L }?.toString()
      if (text != null) id = text
      setRaw("book_type", book.bookType.typeNumber)
      val values = memberValues
      for (i in 0 until book.length) values.add(JbBook.copyValue(book[i], 0))
      if (book.hasNames()) {
        val names = StringList()
        for (i in 0 until book.length) names.add(book.getNameAt(i) ?: throw illegalArg("Missing Book member name at slot $i"))
        memberNames = names
      }
    }
  }
}
