package naksha.psql

import naksha.base.Id
import naksha.base.Proxy
import naksha.base.TupleNumber
import naksha.base.Version
import naksha.base.illegalArg
import naksha.base.illegalState
import naksha.jbon.BookType
import naksha.jbon.JbBook
import naksha.model.Tuple
import naksha.model.objects.NakshaAdmin
import naksha.model.objects.NakshaBook
import naksha.model.objects.NakshaCatalog
import naksha.model.objects.NakshaCollection
import kotlin.js.JsExport

/** Decode a named PostgreSQL collection row for inspection using its persisted layout and book. @since 3.0 */
@JsExport
fun naksha_decode_row(rowType: Double, names: Array<String>, values: Array<dynamic>, exactJson: String): String {
  val relation = plv8.execute("""
    SELECT n.nspname AS schema_name, root.relname AS table_name,
           pg_catalog.obj_description(root.oid, 'pg_class') AS owner,
           "naksha~admin".naksha_storage_id() AS storage_id
    FROM pg_catalog.pg_class AS src
    JOIN pg_catalog.pg_class AS root ON root.oid = pg_catalog.pg_partition_root(src.oid)
    JOIN pg_catalog.pg_namespace AS n ON n.oid = root.relnamespace
    WHERE src.reltype = $1::pg_catalog.oid AND root.relkind = 'p'
  """.trimIndent(), arrayOf(rowType))[0]
  val owner = relation?.owner as? String ?: throw illegalArg("Expected a named Naksha collection row (type OID $rowType)")
  val logical = plv8.execute("SELECT pg_catalog.parse_ident($1) AS ids", arrayOf(owner))[0].ids.unsafeCast<Array<String>>()
  if (logical.size != 2) throw illegalArg("Expected Naksha catalog and collection identifiers in the table comment")
  val catalog = Id(logical[0])
  val collection = Id(logical[1])
  if (catalog.schemaName().toString() != relation.schema_name || collection.tableName().toString() != relation.table_name) {
    throw illegalArg("Table identity does not match its Naksha catalog and collection")
  }
  val database = Id(relation.storage_id as String)
  val admin = NakshaAdmin(database)
  PgCollection.resolveLayout(admin.collections)
  val descriptor = inspectionCollection(database, admin, catalog, collection)
  if (names.size != values.size) throw illegalArg("Column names and values must have the same size")
  val row: dynamic = js("Object.create(null)")
  for (i in names.indices) row[names[i]] = values[i]

  // PLV8 converts JSON numerics to double before Kotlin sees them. Recover just the JSON-valued members from SQL text.
  var exact: dynamic = null
  for (column in descriptor.columns) {
    val name = column.columnName
    if (!hasOwnColumn(row, name)) throw illegalArg("Missing column $name in Naksha collection row")
    if (column.pgType == PgType.JSONB && row[name] != null) {
      if (exact == null) exact = parseInspectionRow(exactJson)
      row[name] = exact.get(name)
    }
  }
  val tuple = inspectionTuple(descriptor, arrayOf(row)) ?: throw illegalArg("Missing Naksha feature row")
  val bookNumber = tuple.rowData?.globalBookFeatureNumber
  val book = bookNumber?.let { inspectionBook(database, admin, it) }
  return inspectionJson(tuple.decodeFeature(book))
}

private fun inspectionCollection(database: Id, admin: NakshaAdmin, catalog: Id, id: Id): PgCollection {
  if (catalog == Id.ADMIN_CATALOG_ID) {
    val definition = when (id) {
      Id.COLLECTIONS_COL_ID -> admin.collections
      Id.CATALOGS_COL_ID -> admin.catalogs
      Id.TRANSACTIONS_COL_ID -> admin.transactions
      Id.BOOKS_COL_ID -> admin.books
      else -> throw illegalArg("Unknown Naksha admin collection: ${id.text}")
    }
    return adminInspectionCollection(admin, definition)
  }
  val catalogDefinition = NakshaCatalog(database, catalog.text)
  val metadata = PgCatalog(Tuple.encodeObject(catalogDefinition, admin.collections, 1L).tuple, catalogDefinition)
    .collectionsDescriptor(admin.collections)
  if (id == Id.COLLECTIONS_COL_ID) return metadata

  val rows = plv8.execute("SELECT * FROM ${metadata.qualifiedName} WHERE fn = $1::bigint AND nv = $2::bigint",
    arrayOf(id.featureNumberToOrdinal, Version.HEAD.number)).unsafeCast<Array<dynamic>>()
  val tuple = inspectionTuple(metadata, rows) ?: throw illegalState("Missing collection layout for ${catalog.text}.${id.text}")
  if (tuple.isTombstone || tuple.id.text != id.text) throw illegalState("No current collection layout for ${catalog.text}.${id.text}")
  return PgCollection(catalog, tuple)
}

private fun adminInspectionCollection(admin: NakshaAdmin, definition: NakshaCollection): PgCollection {
  if (definition !== admin.collections) PgCollection.resolveLayout(definition)
  return PgCollection(Id.ADMIN_CATALOG_ID, Tuple.encodeObject(definition, admin.collections, 1L).tuple, definition)
}

private fun inspectionBook(database: Id, admin: NakshaAdmin, number: Long): JbBook {
  val collection = adminInspectionCollection(admin, admin.books)
  val rows = plv8.execute("""
    SELECT * FROM ${collection.qualifiedName} WHERE fn = $1::bigint AND version = $2::bigint AND nv = $3::bigint
  """.trimIndent(), arrayOf(Id.featureNumberToOrdinal(number), NakshaBook.GLOBAL_STORAGE_VERSION, Version.HEAD.number))
    .unsafeCast<Array<dynamic>>()
  val tuple = inspectionTuple(collection, rows) ?: throw illegalState("Missing global book: $number")
  if (tuple.globalBookTn != null) throw illegalState("A stored global book cannot depend on another global book")
  val book = tuple.decodeBook()
  if (book.bookType != BookType.GLOBAL_BOOK) throw illegalState("Stored book is not global: $number")
  return book.snapshot(database)
}

private fun inspectionTuple(collection: PgCollection, data: Array<dynamic>): Tuple? {
  if (data.isEmpty()) return null
  if (data.size != 1) throw illegalState("Multiple rows matched a Naksha inspection lookup")
  return PgCursor(data).fetch().use { PgRows().withCollection(collection).readAll(it).getTuple(0) }
}

private fun hasOwnColumn(row: dynamic, name: String): Boolean = js("Object.hasOwn(row, name)").unsafeCast<Boolean>()

private fun parseInspectionRow(text: String): dynamic = js("""JSON.parse(text, function(key, value, context) {
  if (typeof value === 'number') {
    if (!context || typeof JSON.rawJSON !== 'function') throw new Error('PLV8 lacks lossless JSON number support');
    return JSON.rawJSON(context.source);
  }
  if (typeof value === 'string' && /^data:bigint;dec,-?[0-9]+$/.test(value)) return BigInt(value.substring(16));
  if (value !== null && typeof value === 'object' && !Array.isArray(value) &&
      !(typeof JSON.isRawJSON === 'function' && JSON.isRawJSON(value))) {
    return new Map(Object.entries(value));
  }
  return value;
})""")

private fun inspectionJson(feature: Any): String {
  val convert: (Any?) -> Any? = { value ->
    when (value) {
      is TupleNumber -> value.toString()
      is Proxy -> value.platformObject()
      else -> value
    }
  }
  return js("""JSON.stringify(convert(feature), function(key, value) {
    const raw = convert(value);
    if (raw instanceof Map) return Object.fromEntries(raw);
    if (raw instanceof Int8Array) return Array.from(raw, b => b & 255);
    if (typeof raw === 'bigint') {
      if (typeof JSON.rawJSON !== 'function') throw new Error('PLV8 lacks lossless JSON number support');
      return JSON.rawJSON(raw.toString());
    }
    return raw;
  })""").unsafeCast<String>()
}
