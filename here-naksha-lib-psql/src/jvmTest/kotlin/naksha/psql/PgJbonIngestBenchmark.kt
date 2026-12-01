package naksha.psql

import java.io.File
import java.io.ByteArrayOutputStream
import java.sql.Connection
import java.sql.DriverManager
import java.util.zip.GZIPOutputStream
import net.jpountz.lz4.LZ4Factory
import net.jpountz.lz4.LZ4FrameInputStream
import net.jpountz.lz4.LZ4FrameOutputStream
import net.jpountz.lz4.LZ4FrameOutputStream.BLOCKSIZE.SIZE_64KB
import net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits.BLOCK_INDEPENDENCE
import net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits.CONTENT_CHECKSUM
import net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits.CONTENT_SIZE
import net.jpountz.xxhash.XXHashFactory
import naksha.base.Action
import naksha.base.Id
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.proxy
import naksha.geo.GeoUtil
import naksha.jbon.JbBookBuilder
import naksha.jbon.JbBookBuilderConfig
import naksha.jbon.JbDecoder
import naksha.jbon.JbEncoder
import naksha.jbon.JbGzipPolicy
import naksha.model.Naksha
import naksha.model.NewTuple
import naksha.model.Tuple
import naksha.model.objects.IndexList
import naksha.model.objects.MemberList
import naksha.model.objects.NakshaCatalog
import naksha.model.objects.NakshaCollection
import naksha.model.objects.NakshaFeature
import naksha.model.objects.StandardMembers
import naksha.model.objects.StoreMode
import naksha.model.request.ReadFeatures
import naksha.model.request.SuccessResponse
import naksha.model.request.Write
import naksha.model.request.WriteRequest
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Bounded, single-writer comparison on the real Naksha write and read paths. @since 3.0 */
@JbonBucketFixtures
@EnabledIfEnvironmentVariable(named = "NAKSHA_JBON_INGEST_DIR", matches = ".+")
class PgJbonIngestBenchmark {
  @Test
  fun compareBookAndNoBook() {
    val url = System.getenv("NAKSHA_TEST_JBON_INGEST_DB_URL") ?: error("disposable PostgreSQL URL required")
    assertEquals(url, System.getenv("NAKSHA_TEST_PSQL_DB_URL"), "both URLs must identify the same disposable database")
    assertEquals("false", System.getenv("NAKSHA_TEST_MAINTENANCE_JOBS"), "disable scheduled maintenance for the benchmark")
    val batchSize = System.getenv("NAKSHA_JBON_INGEST_BATCH_SIZE")?.toInt() ?: 64
    assertTrue(batchSize in 1..4096, "benchmark batch size must be 1–4,096")
    val rowLimit = System.getenv("NAKSHA_JBON_INGEST_ROW_LIMIT")?.toInt() ?: 512
    assertTrue(rowLimit in 1..4096, "benchmark fixture row cap must be 1–4,096")
    val samplePrefixes = System.getenv("NAKSHA_JBON_BENCHMARK_PREFIXES") == "true"
    val sampleStructures = System.getenv("NAKSHA_JBON_BENCHMARK_STRUCTURES") == "true"
    val structuredSlotsLimit = System.getenv("NAKSHA_JBON_BENCHMARK_STRUCTURE_SLOTS")?.toInt() ?: 128
    assertTrue(structuredSlotsLimit >= 0, "structured slot limit must not be negative")
    val matchStructures = System.getenv("NAKSHA_JBON_BENCHMARK_MATCH_STRUCTURES") != "false"
    val featureLz4 = System.getenv("NAKSHA_JBON_BENCHMARK_FEATURE_LZ4") == "true"
    val clientLz4 = System.getenv("NAKSHA_JBON_BENCHMARK_CLIENT_LZ4")
    val gzipPolicy = if (featureLz4 || clientLz4 != null) JbGzipPolicy(Int.MAX_VALUE) else
      JbGzipPolicy(System.getenv("NAKSHA_JBON_BENCHMARK_GZIP_MIN_BYTES")?.toInt() ?: 1000,
        System.getenv("NAKSHA_JBON_BENCHMARK_GZIP_LEVEL")?.toInt() ?: 6)
    val geoLz4 = System.getenv("NAKSHA_JBON_BENCHMARK_GEO_LZ4") == "true"
    val externalBytea = System.getenv("NAKSHA_JBON_BENCHMARK_EXTERNAL_BYTEA") == "true" || clientLz4 != null
    val measureBackendCpu = System.getenv("NAKSHA_JBON_BENCHMARK_BACKEND_CPU") == "true"
    val clientCompressor = when (clientLz4) {
      null -> null
      "fast" -> LZ4Factory.fastestInstance().fastCompressor()
      "hc" -> LZ4Factory.fastestInstance().highCompressor()
      else -> error("client LZ4 must be fast or hc")
    }
    assertFalse(externalBytea && (featureLz4 || geoLz4), "client benchmark must not enable PostgreSQL compression")
    val lz4Hash = clientCompressor?.let { XXHashFactory.fastestInstance().hash32() }
    val workers = System.getenv("NAKSHA_JBON_INGEST_WORKERS")?.toInt()
    if (workers != null) assertTrue(workers in 0..8, "benchmark encoder workers must be 0–8")
    val prefetchBatches = System.getenv("NAKSHA_JBON_INGEST_PREFETCH_BATCHES")?.toInt() ?: 2
    assertTrue(prefetchBatches in 1..2, "prefetch can hold one or two batches")
    val prefetchMiB = System.getenv("NAKSHA_JBON_INGEST_PREFETCH_MIB")?.toInt() ?: 16
    assertTrue(prefetchMiB in 1..32, "source JSON budget must be 1–32 MiB")
    val root = File(System.getenv("NAKSHA_JBON_INGEST_DIR"))
    val datasets = assertNotNull(root.listFiles()).filter { it.isDirectory }.sortedBy { it.name }
    assertTrue(datasets.size in 1..8, "expected 1–8 fixture subdirectories")
    DriverManager.getConnection(url).use { jdbc ->
      assertEquals(0L, scalar(jdbc, "SELECT count(*) FROM pg_namespace WHERE nspname = 'naksha~admin'"),
        "requires a fresh database; the benchmark never clears schemas")
      val config = PgConfig("jbon_ingest_benchmark").apply {
        className = "naksha.psql.PgStorage"
        master = PgInstanceConfig.fromUri(url)
      }
      val storage = PgStorage(config, true, false)
      val catalog = NakshaCatalog(storage.id, "jbon_ingest")
      val gzipRelations = ArrayList<Pair<Int, String>>()
      storage.newSession(Naksha.useAdminOptions(), false).use { writer ->
        assertIs<SuccessResponse>(writer.executeWrite(WriteRequest().add(Write().createCatalog(catalog))))
        writer.commit()
      }
      for ((index, dataset) in datasets.withIndex()) {
        val sampler = JbBookBuilder(JbBookBuilderConfig(bookLimit = 512, sampleStringPrefixes = samplePrefixes,
          sampleStructures = sampleStructures, maxStructuredSlots = structuredSlotsLimit))
        val train = fixture(dataset.resolve("train.jsonl"), rowLimit)
        val holdout = fixture(dataset.resolve("holdout.jsonl"), rowLimit)
        val trainIds = HashSet<String>()
        for (line in train) {
          val feature = parse(line)
          trainIds.add(feature.id)
          sampler.sample(feature)
        }
        val expectedIds = HashSet<String>()
        var geometryCount = 0
        for (line in holdout) {
          val feature = parse(line)
          val id = feature.id
          assertFalse(trainIds.contains(id), "train and holdout must be disjoint by feature ID")
          assertTrue(expectedIds.add(id), "holdout IDs must be unique")
          if (feature.geometry != null) geometryCount++
        }
        val book = sampler.build().apply { id = "benchmark-book-$index" }
        val bookStart = wal(jdbc)
        val globalBook = storage.newSession(Naksha.useAdminOptions(), false).use { writer ->
          val snapshot = writer.storeGlobalBook(book)
          writer.commit()
          snapshot
        }
        val bookWal = wal(jdbc, bookStart)
        var structuredSlots = 0
        for (i in 0 until book.length) if (book[i] !is String) structuredSlots++
        val bookEncodedBytes = JbEncoder.encodeBook(book.snapshot(storage.id)).size
        println("JBON ingest fixture: dataset=$index train=${train.size} holdout=${holdout.size} bookSlots=${book.length} " +
          "structuredSlots=$structuredSlots bookEncodedBytes=$bookEncodedBytes bookWalBytes=$bookWal " +
          "samplePrefixes=$samplePrefixes sampleStructures=$sampleStructures matchStructures=$matchStructures " +
          "structuredSlotsLimit=$structuredSlotsLimit")
        for (withBook in listOf(index % 2 != 0, index % 2 == 0)) {
          val mode = if (withBook) "book" else "none"
          val collection = NakshaCollection("features_${index}_$mode", catalog.id).apply {
            databaseId = storage.id.text
            members = MemberList(StandardMembers.Geometry)
            indices = IndexList()
            setRaw("storeHistory", StoreMode.OFF.text)
            defaultGlobalBookId = book.id.takeIf { withBook }
          }
          storage.newSession(Naksha.useAdminOptions(), false).use { writer ->
            assertIs<SuccessResponse>(writer.executeWrite(WriteRequest().add(Write().createCollection(collection))))
            writer.commit()
          }
          val relation = "${Id(catalog.id).schemaName().quotedName}.${Id(collection.id).tableName().quotedName}"
          val externalColumns = if (externalBytea) configureExternalBytea(jdbc, relation) else emptyList()
          if (featureLz4) jdbc.createStatement().use { sql ->
            sql.execute("ALTER TABLE $relation ALTER COLUMN feature SET STORAGE EXTENDED, ALTER COLUMN feature SET COMPRESSION lz4")
          }
          if (geoLz4) jdbc.createStatement().use { sql ->
            sql.execute("ALTER TABLE $relation ALTER COLUMN geo SET STORAGE EXTENDED, ALTER COLUMN geo SET COMPRESSION lz4")
          }
          val batchTimes = ArrayList<Long>()
          var tupleNs = 0L
          var commitNs = 0L
          var pipelineNs = 0L
          var maxBatchPayloadBytes = 0L
          var backendCpuTicks = -1L
          val expectedBook = if (withBook) Id(book.id).number else null
          val database = storage.database
          val catalogId = Id(catalog.id)
          val collectionId = Id(collection.id)
          val writtenWal = storage.newConnection(Naksha.useAdminOptions(), false, PgStorage.SKIP_INIT).use { conn ->
            conn.autoCommit = false
            val descriptor = assertNotNull(database.getPgCollection(catalogId.intValue, collectionId.intValue, conn))
            val version = PgPartitions.currentVersion(conn) + 4L
            val encodingBook = globalBook.takeIf { withBook }
            val databaseNumber = storage.id.number
            val layout = descriptor.memberLayout
            val catalogNumber = catalogId.intValue
            val collectionNumber = collectionId.intValue
            fun encode(feature: NakshaFeature): NewTuple {
              val encoded = Tuple.encodeWithLayout(feature, databaseNumber, catalogNumber,
                collectionNumber, layout, version, globalBook = encodingBook, requestedAction = Action.CREATE,
                enableStructuredReferences = matchStructures, gzipPolicy = gzipPolicy)
              val raw = encoded.tuple.featureBytes
              val compressor = clientCompressor ?: return encoded
              if (raw.size < 128) return encoded
              val bytes = ByteArrayOutputStream()
              LZ4FrameOutputStream(bytes, SIZE_64KB, raw.size.toLong(), compressor, assertNotNull(lz4Hash),
                BLOCK_INDEPENDENCE, CONTENT_SIZE, CONTENT_CHECKSUM).use { it.write(raw) }
              if (bytes.size() >= raw.size) return encoded
              return encoded.copy(tuple = encoded.tuple.copy(featureBytes = bytes.toByteArray()))
            }
            val startWal = wal(jdbc)
            val backendPid = if (measureBackendCpu) conn.execute("SELECT pg_backend_pid()::text AS pid").use {
              assertTrue(it.next())
              assertNotNull(it.get<String>("pid")).toInt()
            } else null
            val backendStartTicks = backendPid?.let { backendTicks(jdbc, it) }
            fun write(tuples: List<NewTuple>, encodeNs: Long) {
              val insertStart = System.nanoTime()
              val result = database.rows_insert(conn, catalogId, collectionId, tuples, descriptor.storeHistory, descriptor.columns)
              val insertEnd = System.nanoTime()
              conn.commit()
              commitNs += System.nanoTime() - insertEnd
              batchTimes.add(insertEnd - insertStart)
              tupleNs += encodeNs
              assertEquals(tuples.size, result.size)
              var batchPayloadBytes = 0L
               for ((i, tuple) in result.withIndex()) {
                 val dependency = tuples[i].tuple.globalBookTn?.featureNumber
                 if (dependency != null) assertEquals(expectedBook, dependency)
                 assertEquals(dependency, tuple.globalBookTn?.featureNumber)
                batchPayloadBytes += tuple.featureBytes.size
              }
              maxBatchPayloadBytes = maxOf(maxBatchPayloadBytes, batchPayloadBytes)
            }
            if (workers == null) {
              for (batch in holdout.chunked(batchSize)) {
                val features = batch.map(::parse)
                val start = System.nanoTime()
                val tuples = features.map(::encode)
                write(tuples, System.nanoTime() - start)
              }
            } else {
              val inputs = holdout.map { parse(it) to it.encodeToByteArray().size }
              val start = System.nanoTime()
              PgJbonIngestPipeline.run(inputs, batchSize, workers, prefetchMiB * 1024L * 1024L,
                sourceSize = { it.second }, encode = { encode(it.first) }, consume = ::write,
                prefetchBatches = prefetchBatches)
              pipelineNs = System.nanoTime() - start
            }
            if (backendPid != null) backendCpuTicks = backendTicks(jdbc, backendPid) - assertNotNull(backendStartTicks)
            wal(jdbc, startWal)
          }
          if (withBook) gzipRelations.add(index to relation)
          val relationLiteral = PgUtil.quoteLiteral(relation)
          assertEquals(holdout.size.toLong(), scalar(jdbc, "SELECT count(*) FROM $relation"))
          val payload = scalar(jdbc, "SELECT sum(octet_length(feature)) FROM $relation")
          for (name in externalColumns) {
            assertEquals(0L, scalar(jdbc, "SELECT count(*) FROM $relation WHERE pg_column_compression($name) IS NOT NULL"),
              "PostgreSQL compressed an EXTERNAL column")
          }
          val precompressedRows = if (clientLz4 == null) 0L else scalar(jdbc,
            "SELECT count(*) FROM $relation WHERE substring(feature FROM 1 FOR 4) = decode('04224d18', 'hex')")
          val storedLz4Payload = if (featureLz4) scalar(jdbc, """
            SELECT sum(CASE WHEN pg_column_compression(feature) = 'lz4' THEN pg_column_size(feature)
                            ELSE octet_length(feature) END) FROM $relation
          """.trimIndent()) else 0L
          val lz4FeatureRows = if (featureLz4) scalar(jdbc,
            "SELECT count(*) FROM $relation WHERE pg_column_compression(feature) = 'lz4'") else 0L
          val localBookBytes = localBookBytes(jdbc, relation)
          val geometryBytes = verifyGeometry(jdbc, relation, geometryCount)
          val geometryStoredBytes = scalar(jdbc, "SELECT coalesce(sum(pg_column_size(geo)), 0) FROM $relation")
          val lz4GeometryRows = scalar(jdbc, "SELECT count(*) FROM $relation WHERE pg_column_compression(geo) = 'lz4'")
          val sizes = jdbc.createStatement().use { sql ->
            sql.executeQuery("""
              SELECT sum(pg_table_size(c.oid) - CASE WHEN c.reltoastrelid = 0 THEN 0 ELSE pg_total_relation_size(c.reltoastrelid) END),
                     sum(CASE WHEN c.reltoastrelid = 0 THEN 0 ELSE pg_total_relation_size(c.reltoastrelid) END),
                     sum(pg_indexes_size(c.oid))
              FROM (SELECT $relationLiteral::regclass AS relid UNION SELECT relid FROM pg_partition_tree($relationLiteral::regclass)) t
              JOIN pg_class c ON c.oid = t.relid
            """.trimIndent()).use { rows ->
              assertTrue(rows.next())
              "tableBytes=${rows.getLong(1)} toastBytes=${rows.getLong(2)} indexBytes=${rows.getLong(3)}"
            }
          }
          val cold = PgStorage(config, false, false)
          Naksha.cache.clear(storage)
          val coldRead = scan(cold, collection, expectedIds, expectedBook)
          val warmRead = scan(cold, collection, expectedIds, expectedBook)
          batchTimes.sort()
          val insertNs = batchTimes.sum()
          if (workers != null) {
            println("JBON pipeline: dataset=$index mode=$mode rows=${holdout.size} workers=$workers " +
              "prefetchBatches=$prefetchBatches prefetchMiB=$prefetchMiB elapsedNs=$pipelineNs featuresPerSec=${rate(holdout.size, pipelineNs)}")
          }
          println("JBON ingest: dataset=$index mode=$mode rows=${holdout.size} batches=${batchTimes.size} batchSize=$batchSize " +
            "tupleNs=$tupleNs insertNs=$insertNs commitNs=$commitNs tupleFeaturesPerSec=${rate(holdout.size, tupleNs)} " +
            "insertFeaturesPerSec=${rate(holdout.size, insertNs)} committedFeaturesPerSec=${rate(holdout.size, insertNs + commitNs)} " +
            "insertMedianNs=${batchTimes[(batchTimes.size - 1) / 2]} insertMaxNs=${batchTimes.last()} " +
            "firstReadNs=$coldRead repeatReadNs=$warmRead payloadBytes=$payload uncompressedLocalBookBytes=$localBookBytes " +
            "lz4PayloadBytes=$storedLz4Payload lz4FeatureRows=$lz4FeatureRows " +
            "clientCompression=${clientLz4 ?: "gzip"} precompressedLz4Rows=$precompressedRows " +
            "backendCpuTicks=$backendCpuTicks " +
            "maxBatchPayloadBytes=$maxBatchPayloadBytes geometryRows=$geometryCount geometryBytes=$geometryBytes " +
            "geometryStoredBytes=$geometryStoredBytes lz4GeometryRows=$lz4GeometryRows $sizes walBytes=$writtenWal")
        }
      }
      if (System.getenv("NAKSHA_JBON_BENCHMARK_GZIP") == "true") {
        assertEquals(JbGzipPolicy.DEFAULT, gzipPolicy, "the level/buffer diagnostic compares against the default GZIP policy")
        for ((dataset, relation) in gzipRelations) measureGzip(jdbc, dataset, relation)
      }
    }
  }

  private fun configureExternalBytea(jdbc: Connection, relation: String): List<String> {
    val columns = ArrayList<String>()
    jdbc.prepareStatement("SELECT attname FROM pg_attribute WHERE attrelid = ?::regclass AND attnum > 0 " +
      "AND NOT attisdropped AND atttypid = 'bytea'::regtype").use { sql ->
      sql.setString(1, relation)
      sql.executeQuery().use { rows -> while (rows.next()) columns.add(PgUtil.quoteIdent(rows.getString(1))) }
    }
    assertTrue(columns.isNotEmpty())
    jdbc.createStatement().use { sql ->
      sql.execute("ALTER TABLE $relation " + columns.joinToString(", ") { "ALTER COLUMN $it SET STORAGE EXTERNAL" })
    }
    val literal = PgUtil.quoteLiteral(relation)
    assertEquals(0L, scalar(jdbc, """
      SELECT count(*) FROM pg_attribute
      WHERE attrelid IN (SELECT $literal::regclass UNION SELECT relid FROM pg_partition_tree($literal::regclass))
        AND attnum > 0 AND NOT attisdropped AND atttypid = 'bytea'::regtype AND attstorage <> 'e'
    """.trimIndent()))
    return columns
  }

  private fun unwrapClientLz4(payload: ByteArray): ByteArray {
    if (payload.size < 4 || payload[0] != 4.toByte() || payload[1] != 0x22.toByte() ||
      payload[2] != 0x4d.toByte() || payload[3] != 0x18.toByte()) return payload
    return LZ4FrameInputStream(payload.inputStream()).use { it.readBytes() }
  }

  private fun backendTicks(jdbc: Connection, pid: Int): Long = jdbc.prepareStatement("SELECT pg_read_file(?, 0, 4096)").use { sql ->
    sql.setString(1, "/proc/$pid/stat")
    sql.executeQuery().use { rows ->
      assertTrue(rows.next())
      val fields = rows.getString(1).substringAfterLast(')').trim().split(Regex("\\s+"))
      fields[11].toLong() + fields[12].toLong() // Linux stat fields 14 (utime) and 15 (stime).
    }
  }

  private fun localBookBytes(jdbc: Connection, relation: String): Long = jdbc.createStatement().use { sql ->
    sql.executeQuery("SELECT feature FROM $relation").use { rows ->
      val probe = JbDecoder()
      var total = 0L
      while (rows.next()) {
        val stored = rows.getBytes(1)
        val raw = if (stored.size >= 2 && stored[0] == 0x1f.toByte() && stored[1] == 0x8b.toByte()) {
          Platform.gzipInflate(stored)
        } else unwrapClientLz4(stored)
        total += raw.size - probe.mapBytes(raw).unitSize(0)
      }
      total
    }
  }

  private fun measureGzip(jdbc: Connection, dataset: Int, relation: String) {
    val levels = intArrayOf(1, 3, 6, 9)
    val eligible = ArrayList<ByteArray>()
    var unchangedBytes = 0L
    var actualBytes = 0L
    jdbc.createStatement().use { sql ->
      sql.executeQuery("SELECT feature FROM $relation ORDER BY fn").use { rows ->
        while (rows.next()) {
          val stored = rows.getBytes(1)
          actualBytes += stored.size
          val raw = if (stored.size >= 2 && stored[0] == 0x1f.toByte() && stored[1] == 0x8b.toByte()) {
            Platform.gzipInflate(stored)
          } else stored
          if (raw.size >= 1000) eligible.add(raw) else unchangedBytes += raw.size
        }
      }
    }
    val times = LongArray(levels.size)
    val bytes = LongArray(levels.size) { unchangedBytes }
    // Validate and warm each compressor before measuring, then rotate order between passes.
    for (i in levels.indices) {
      for (raw in eligible) {
        val zipped = gzip(raw, levels[i])
        assertTrue(raw.contentEquals(Platform.gzipInflate(zipped)), "GZIP candidate must round-trip")
        bytes[i] += minOf(raw.size, zipped.size)
      }
    }
    assertEquals(actualBytes, bytes[2], "level 6 should match the production JVM GZIP policy")
    repeat(levels.size) { pass ->
      for (offset in levels.indices) {
        val i = (pass + offset) % levels.size
        var storedBytes = unchangedBytes
        val start = System.nanoTime()
        for (raw in eligible) storedBytes += minOf(raw.size, gzip(raw, levels[i]).size)
        times[i] += System.nanoTime() - start
        assertEquals(bytes[i], storedBytes)
      }
    }
    for (i in levels.indices) {
      println("JBON gzip: dataset=$dataset level=${levels[i]} eligibleRows=${eligible.size} passes=${levels.size} gzipNs=${times[i]} payloadBytes=${bytes[i]}")
    }
    measureGzipBuffers(dataset, eligible)
  }

  private fun measureGzipBuffers(dataset: Int, eligible: List<ByteArray>) {
    if (eligible.isEmpty()) return
    val buffers = intArrayOf(512, 2048, 8192, 16384)
    val times = LongArray(buffers.size)
    var expectedBytes = 0L
    for (raw in eligible) {
      val baseline = gzip(raw, 6)
      expectedBytes += baseline.size
      for (i in 1 until buffers.size) {
        assertTrue(baseline.contentEquals(gzip(raw, 6, buffers[i], minOf(raw.size, buffers[i]))),
          "changing the buffer must not change compressed bytes")
      }
    }
    repeat(buffers.size) { pass ->
      for (offset in buffers.indices) {
        val i = (pass + offset) % buffers.size
        var compressedBytes = 0L
        val start = System.nanoTime()
        for (raw in eligible) {
          val initialCapacity = if (i == 0) 32 else minOf(raw.size, buffers[i])
          compressedBytes += gzip(raw, 6, buffers[i], initialCapacity).size
        }
        times[i] += System.nanoTime() - start
        assertEquals(expectedBytes, compressedBytes)
      }
    }
    for (i in buffers.indices) {
      println("JBON gzip buffers: dataset=$dataset buffer=${buffers[i]} eligibleRows=${eligible.size} passes=${buffers.size} gzipNs=${times[i]}")
    }
  }

  private fun gzip(raw: ByteArray, level: Int, buffer: Int = 512, initialCapacity: Int = 32): ByteArray {
    val bytes = ByteArrayOutputStream(initialCapacity)
    object : GZIPOutputStream(bytes, buffer) {
      init { def.setLevel(level) }
    }.use { it.write(raw) }
    return bytes.toByteArray()
  }

  private fun rate(rows: Int, elapsedNs: Long): Long = rows * 1_000_000_000L / elapsedNs

  private fun verifyGeometry(jdbc: Connection, relation: String, expectedCount: Int): Long = jdbc.createStatement().use { sql ->
    sql.executeQuery("SELECT geo FROM $relation WHERE geo IS NOT NULL").use { rows ->
      var count = 0
      var bytes = 0L
      while (rows.next()) {
        val twkb = rows.getBytes(1)
        assertNotNull(GeoUtil.fromTWKB(twkb), "the dedicated geo column must contain TWKB")
        count++
        bytes += twkb.size
      }
      assertEquals(expectedCount, count, "stored geometry count")
      bytes
    }
  }

  private fun scan(storage: PgStorage, collection: NakshaCollection, ids: Set<String>, bookNumber: Long?): Long {
    val request = ReadFeatures().apply {
      catalogId = collection.catalogId
      collectionId = collection.id
    }
    val decodedIds = ArrayList<String>(ids.size)
    val start = System.nanoTime()
    storage.newSession(Naksha.useAdminOptions(), true).use { reader ->
      val result = assertIs<SuccessResponse>(reader.executeRead(request), "collection scan failed").featureTupleList
      for (reference in result) assertNotNull(reference).tuple = null
      reader.loadTuples(result, 0, result.size)
      for (reference in result) {
        val tuple = assertNotNull(reference?.tuple)
        tuple.globalBookTn?.let { assertEquals(bookNumber, it.featureNumber) }
        val raw = unwrapClientLz4(tuple.featureBytes)
        val readable = if (raw === tuple.featureBytes) tuple else tuple.copy(featureBytes = raw)
        decodedIds.add(readable.decodeFeature(null).id)
      }
    }
    val elapsed = System.nanoTime() - start
    assertEquals(ids.size, decodedIds.size)
    assertTrue(ids == decodedIds.toSet(), "decoded feature IDs differ")
    return elapsed
  }

  private fun fixture(file: File, rowLimit: Int): List<String> {
    assertTrue(file.length() in 1..32L * 1024 * 1024, "each input file must be at most 32 MiB")
    return file.useLines { it.filter(String::isNotBlank).take(rowLimit).toList() }.also { assertTrue(it.isNotEmpty()) }
  }

  private fun parse(json: String): NakshaFeature = (Platform.fromJSON(json) as PlatformMap).proxy(NakshaFeature::class)

  private fun scalar(jdbc: Connection, query: String): Long = jdbc.createStatement().use { sql ->
    sql.executeQuery(query).use { rows ->
      assertTrue(rows.next())
      rows.getLong(1)
    }
  }

  private fun wal(jdbc: Connection): String = jdbc.createStatement().use { sql ->
    sql.executeQuery("SELECT pg_current_wal_insert_lsn()").use { rows ->
      assertTrue(rows.next())
      rows.getString(1)
    }
  }

  private fun wal(jdbc: Connection, start: String): Long = jdbc.prepareStatement(
    "SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(), CAST(? AS pg_lsn))"
  ).use { sql ->
    sql.setString(1, start)
    sql.executeQuery().use { rows ->
      assertTrue(rows.next())
      rows.getLong(1)
    }
  }

}
