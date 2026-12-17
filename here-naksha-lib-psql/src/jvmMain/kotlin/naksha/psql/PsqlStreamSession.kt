package naksha.psql

import naksha.base.Action
import naksha.base.AnyObject
import naksha.base.Id
import naksha.base.NakshaError
import naksha.base.NakshaError.NakshaErrorCompanion.CLOSED
import naksha.base.NakshaError.NakshaErrorCompanion.CATALOG_NOT_FOUND
import naksha.base.NakshaError.NakshaErrorCompanion.COLLECTION_NOT_FOUND
import naksha.base.NakshaError.NakshaErrorCompanion.EXCEPTION
import naksha.base.NakshaError.NakshaErrorCompanion.TIMEOUT
import naksha.base.NakshaException
import naksha.base.Platform
import naksha.base.PlatformMap
import naksha.base.Version
import naksha.model.IMemberProcessor
import naksha.model.IStorage
import naksha.model.IStreamSession
import naksha.model.MemberProcessorMap
import naksha.model.NakshaContext
import naksha.model.SessionOptions
import naksha.model.Tuple
import naksha.model.objects.NakshaCatalog
import naksha.model.objects.NakshaCollection
import naksha.model.objects.NakshaFeature
import naksha.model.objects.NakshaTx
import naksha.model.objects.XyzMembers
import naksha.model.objects.XyzProcessors
import naksha.model.request.ErrorResponse
import naksha.model.request.ReadFeatures
import naksha.model.request.SuccessResponse
import naksha.model.request.Write
import naksha.model.request.WriteRequest
import naksha.model.streaming.Stream
import naksha.model.streaming.StreamChunk
import naksha.model.streaming.StreamException
import naksha.model.streaming.StreamRequest
import naksha.model.streaming.StreamTransaction
import naksha.model.streaming.StreamTuple
import naksha.psql.PgColumn.PgColumn_C.FnColumn
import naksha.psql.PgColumn.PgColumn_C.VersionColumn
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class PsqlStreamSession(
    private val pgStorage: PgStorage,
    override val options: SessionOptions,
) : IStreamSession {
    override val storage: IStorage get() = pgStorage
    override var socketTimeout: Int = options.socketTimeout
    override var stmtTimeout: Int = options.stmtTimeout
    override var lockTimeout: Int = options.lockTimeout

    @Volatile
    private var closed = false

    override val mayRead: Boolean get() = true
    override val mayWrite: Boolean get() = true

    private val collections = ConcurrentHashMap<Pair<Id, Id>, NakshaCollection>()

    override fun read(request: StreamRequest): Stream {
        if (closed) throw NakshaException(CLOSED, "Stream session closed")
        val conn = pgStorage.newConnection(options, true)
        try {
            val database = pgStorage.database
            val catalog = database.getPgCatalog(request.catalogId.intValue, conn)
                ?.takeIf { it.id == request.catalogId && !it.tuple.isTombstone }
                ?: throw NakshaException(CATALOG_NOT_FOUND, "No such catalog: ${request.catalogId}")
            val collection = database.getPgCollection(catalog.id.intValue, request.collectionId.intValue, conn)
                ?.takeIf { it.id == request.collectionId && !it.tuple.isTombstone }
                ?: throw NakshaException(COLLECTION_NOT_FOUND, "No such collection: ${request.collectionId}")
            return if (request.ignoreTransactions || !request.queryHistory) {
                PerFeatureStream(this, request, conn, collection)
            } else {
                PerTransactionStream(this, request, conn, database.pgAdminTransactions, collection)
            }
        } catch (e: Throwable) {
            conn.close()
            throw e
        }
    }

    override fun write(chunk: StreamChunk) = write(chunk, chunk.stream.request.catalogId, chunk.stream.request.collectionId)

    override fun write(chunk: StreamChunk, catalogId: Id, collectionId: Id) {
        if (closed) throw NakshaException(CLOSED, "Stream session closed")
        if (chunk.tuples.isEmpty()) {
            chunk.acknowledge()
            return
        }
        val error = try {
            val collection = collections.getOrPut(catalogId to collectionId) { ensureCollection(catalogId, collectionId) }
            (pgStorage.newWriteSession(options) as PgSession).use { session ->
                session.explicitDeletes = true
                keepSourceMetadata(session.processors)
                val live = liveFeatures(session, collection, chunk.tuples.filter { it.action == Action.DELETE && hasMetadata(it) })
                val request = WriteRequest()
                for (t in chunk.tuples) {
                    val changeCount = live[t.id.text]
                    request.add(
                        when {
                            t.action != Action.DELETE -> Write().upsertFeature(collection, t.feature.proxy(NakshaFeature::class), false)
                            changeCount != null -> Write().deleteFeature(collection, counted(t, changeCount + 1), false)
                            else -> Write().deleteFeatureById(collection, t.id.text)
                        }
                    )
                }
                val response = session.execute(request)
                if (response is ErrorResponse) {
                    session.rollback()
                    response.error
                } else {
                    session.commit()
                    null
                }
            }
        } catch (e: NakshaException) {
            e.error
        } catch (e: Throwable) {
            NakshaError(EXCEPTION, e.message ?: e.toString(), e)
        }
        if (error == null) chunk.acknowledge() else chunk.fail(error)
    }

    private fun hasMetadata(t: StreamTuple): Boolean = ((t.feature as Map<*, *>)["properties"] as? Map<*, *>)?.get(XYZ) is Map<*, *>

    private fun counted(t: StreamTuple, changeCount: Int): NakshaFeature {
        val feature = Tuple.shallowCopy(t.feature.proxy(NakshaFeature::class), arrayOf(XyzMembers.XyzChangeCount.path))
        XyzMembers.XyzChangeCount.write(feature, changeCount)
        return feature
    }

    private fun liveFeatures(session: PgSession, collection: NakshaCollection, deletes: List<StreamTuple>): Map<String, Int> {
        if (deletes.isEmpty()) return emptyMap()
        val response = session.execute(ReadFeatures().apply {
            catalogId = collection.catalogId
            collectionId = collection.id
            for (t in deletes) featureIds += t.id.text
        })
        if (response is ErrorResponse) throw NakshaException(response.error)
        val live = HashMap<String, Int>()
        for (f in (response as SuccessResponse).features) if (f != null) live[f.id] = (f.getPath("properties", XYZ, "changeCount") as? Number)?.toInt() ?: 0
        return live
    }

    private fun keepSourceMetadata(processors: MemberProcessorMap) {
        processors.backup(clear = true)
        processors
            .addProcessor(XyzMembers.XyzCreatedAt, XyzProcessors.xyzCreatedAt)
            .addProcessor(XyzMembers.XyzUpdatedAt, keepOrNow)
            .addProcessor(XyzMembers.XyzAppId, keepAppId)
            .addProcessor(XyzMembers.XyzAuthor, keepAuthor)
            .addProcessor(XyzMembers.XyzAuthorTimestamp, keepOrNow)
            .addProcessor(XyzMembers.XyzHereTile, XyzProcessors.xyzHereTile)
            .addProcessor(XyzMembers.XyzHash, XyzProcessors.xyzHash)
            .addProcessor(XyzMembers.XyzChangeCount, keepChangeCount)
    }

    private fun ensureCollection(catalogId: Id, collectionId: Id): NakshaCollection {
        val collection = NakshaCollection(collectionId.text, catalogId.text)
        val catalogExists = pgStorage.newConnection(options, true).use { conn ->
            val database = pgStorage.database
            val catalog = database.getPgCatalog(catalogId.intValue, conn)?.takeIf { it.id == catalogId && !it.tuple.isTombstone }
            if (catalog != null) {
                val existing = database.getPgCollection(catalogId.intValue, collectionId.intValue, conn)
                if (existing != null && existing.id == collectionId && !existing.tuple.isTombstone) return collection
            }
            catalog != null
        }
        if (!catalogExists) create(Write().createMap(NakshaCatalog().withId(catalogId.text)))
        create(Write().createCollection(collection))
        return collection
    }

    private fun create(write: Write) {
        pgStorage.newWriteSession(options).use { session ->
            val response = session.execute(WriteRequest().add(write))
            if (response is ErrorResponse) throw NakshaException(response.error)
            session.commit()
        }
    }

    override fun isClosed(): Boolean = closed

    override fun close() {
        closed = true
    }

    /** Reads on the thread calling [next]; chunks may be acknowledged in any order, the oldest unacknowledged position is the recovery point. */
    abstract class PsqlStream(
        session: PsqlStreamSession,
        request: StreamRequest,
        protected val conn: PgConnection,
        protected val collection: PgCollection,
        startPosition: Long,
    ) : Stream(session, request) {
        private val database = session.pgStorage.database

        /** Reads the next page via [add] and moves [readPosition] behind it; returns _false_ when there is nothing more to read. */
        protected abstract fun fetch(): Boolean

        protected abstract fun recoveryRequestAt(position: Long): StreamRequest

        protected open fun versionAt(position: Long): Version = Version(request.minVersion)

        /** The restart position after the chunks read so far. */
        protected var readPosition: Long = startPosition

        private class Pending(val chunk: StreamChunk, val position: Long) {
            var acknowledged = false
        }

        private val defaultTimeout = session.options.stmtTimeout.let { if (it > 0) it.toLong() else 300_000L }
        private val buffer = ArrayDeque<Pending>()
        private var done = false
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private val pending = ArrayDeque<Pending>()
        private var cursor = startPosition
        private var closed = false
        private var error: NakshaError? = null
        private var ackTuples = 0L
        private var unackTuples = 0L
        private var lastRecoveryPosition = Long.MIN_VALUE
        private var lastRecovery: StreamRequest? = null

        protected fun add(chunk: StreamChunk, position: Long) {
            buffer.addLast(Pending(chunk, position))
        }

        private fun read() {
            try {
                while (buffer.isEmpty() && !done) if (!fetch()) done = true
                conn.commit()
            } catch (e: NakshaException) {
                lock.withLock { fail(e.error) }
            } catch (e: Throwable) {
                lock.withLock { fail(NakshaError(EXCEPTION, e.message ?: e.toString(), e)) }
            }
            lock.withLock { cursor = buffer.firstOrNull()?.position ?: readPosition }
        }

        private fun fail(reason: NakshaError): Nothing {
            if (error == null) error = reason
            val recovery = recoveryRequestLocked()
            shutdownLocked()
            throw StreamException(recovery, this, reason)
        }

        private fun shutdownLocked() {
            if (closed) return
            closed = true
            changed.signalAll()
            conn.close()
        }

        override fun hasNext(): Boolean {
            lock.withLock {
                error?.let { fail(it) }
                if (closed) return false
            }
            if (buffer.isEmpty() && !done) read()
            return buffer.isNotEmpty()
        }

        override fun next(): StreamChunk = next(defaultTimeout) ?: lock.withLock {
            if (closed) throw NakshaException(CLOSED, "Stream closed")
            fail(NakshaError(TIMEOUT, "Timeout waiting for the next chunk"))
        }

        override fun next(timeoutMillis: Long): StreamChunk? {
            if (!hasNext()) throw NoSuchElementException()
            lock.withLock {
                var nanos = TimeUnit.MILLISECONDS.toNanos(maxOf(0L, timeoutMillis))
                while (request.sequential && pending.isNotEmpty() && error == null && !closed) {
                    if (nanos <= 0L) return null
                    nanos = changed.awaitNanos(nanos)
                }
                error?.let { fail(it) }
                if (closed) return null
                val p = buffer.removeFirst()
                pending.addLast(p)
                unackTuples += p.chunk.tuples.size
                cursor = buffer.firstOrNull()?.position ?: readPosition
                return p.chunk
            }
        }

        override fun acknowledge(chunk: StreamChunk) = lock.withLock {
            val p = pending.firstOrNull { it.chunk === chunk } ?: return
            if (p.acknowledged) return
            p.acknowledged = true
            ackTuples += chunk.tuples.size
            unackTuples -= chunk.tuples.size
            while (pending.firstOrNull()?.acknowledged == true) pending.removeFirst()
            changed.signalAll()
        }

        override fun fail(chunk: StreamChunk, reason: NakshaError) = lock.withLock {
            if (error == null) error = reason
            changed.signalAll()
        }

        private fun recoveryPositionLocked(): Long = pending.firstOrNull()?.position ?: cursor

        private fun recoveryRequestLocked(): StreamRequest {
            val position = recoveryPositionLocked()
            val last = lastRecovery
            if (last != null && position == lastRecoveryPosition) return last
            return recoveryRequestAt(position).also {
                lastRecoveryPosition = position
                lastRecovery = it
            }
        }

        private fun awaitAcknowledgedLocked(timeoutMillis: Long): Boolean {
            var nanos = TimeUnit.MILLISECONDS.toNanos(maxOf(0L, timeoutMillis))
            while (pending.isNotEmpty() && error == null) {
                if (nanos <= 0L) return false
                nanos = changed.awaitNanos(nanos)
            }
            return error == null
        }

        override val minVersion: Version get() = lock.withLock { versionAt(recoveryPositionLocked()) }
        override val unacknowledgedChunks: Array<StreamChunk>
            get() = lock.withLock { pending.filter { !it.acknowledged }.map { it.chunk }.toTypedArray() }
        override val acknowledgedChunks: Array<StreamChunk>
            get() = lock.withLock { pending.filter { it.acknowledged }.map { it.chunk }.toTypedArray() }
        override val estimatedChunks: Long get() = -1L
        override val estimatedTuples: Long get() = -1L
        override val acknowledgedTuples: Long get() = lock.withLock { ackTuples }
        override val unacknowledgedTuples: Long get() = lock.withLock { unackTuples }
        override val isRecoverable: Boolean get() = true

        override fun isAcknowledged(timeoutMillis: Long): Boolean = lock.withLock { awaitAcknowledgedLocked(timeoutMillis) }

        override fun isClosed(): Boolean = lock.withLock { closed }

        override fun close() = lock.withLock {
            if (closed) return
            if (!awaitAcknowledgedLocked(defaultTimeout)) fail(error ?: NakshaError(TIMEOUT, "Timeout waiting for acknowledgements"))
            val more = buffer.isNotEmpty() || !done
            val recovery = recoveryRequestLocked()
            shutdownLocked()
            if (more) throw StreamException(recovery, this, NakshaError(CLOSED, "Stream closed with unread chunks"))
        }

        override fun closeForRecovery(): StreamRequest = lock.withLock {
            awaitAcknowledgedLocked(defaultTimeout)
            val recovery = recoveryRequestLocked()
            shutdownLocked()
            recovery
        }

        override fun getRecoveryRequest(): StreamRequest = lock.withLock { recoveryRequestLocked() }

        protected val fn = PgUtil.quoteIdent(FnColumn.name)
        protected val version = PgUtil.quoteIdent(VersionColumn.name)
        protected val root = collection.qualifiedName

        protected fun selectAll(where: String, orderAndLimit: String): String {
            val cols = PgRows().withCollection(collection).aliases()
            return "SELECT $cols FROM $root WHERE $where $orderAndLimit"
        }

        protected fun query(sql: String, types: Array<String>, args: Array<Any?>): List<Tuple> {
            val rows = PgRows().withCollection(collection)
            conn.prepare(sql, types).use { plan ->
                plan.execute(args).fetch().use { rows.readAll(it) }
            }
            return (0 until rows.size).mapNotNull { row ->
                val tuple = rows[row] ?: return@mapNotNull null
                val number = tuple.globalBookTn?.featureNumber ?: return@mapNotNull tuple
                val book = database.readGlobalBook(conn, number)
                    ?: throw naksha.base.illegalState("Stored feature references missing global book $number")
                tuple.copy(globalBook = book)
            }
        }

        protected fun toStreamTuple(t: Tuple): StreamTuple = StreamTuple(
            id = t.id,
            feature = t.decodeFeature(null).platformObject() as PlatformMap,
            tupleNumber = t.tupleNumber,
            nextVersion = t.nextVersion,
            version = t.tupleNumber.version,
        )

        protected fun isDelete(t: Tuple): Boolean = t.tupleNumber.action == Action.DELETE
    }

    class PerFeatureStream(
        session: PsqlStreamSession,
        request: StreamRequest,
        conn: PgConnection,
        collection: PgCollection,
    ) : PsqlStream(session, request, conn, collection, (request.getRaw(CURSOR) as? Number)?.toLong() ?: Long.MIN_VALUE) {

        private val pageSize = maxOf(request.chunkSize, 100) * 4
        private var lastFn = readPosition
        private var lastVersion = Long.MIN_VALUE

        override fun fetch(): Boolean {
            val where = "($fn, $version) > ($1, $2) AND $version >= $3 AND $version <= $4"
            // TODO: queryHistory = false must return the latest state <= request.version, which may live in HISTORY.
            val sql = if (!request.queryHistory) {
                selectAll("$where AND nv = ${Version.HEAD.number}", "ORDER BY $fn, $version LIMIT $pageSize")
            } else {
                selectAll(where, "ORDER BY $fn, $version LIMIT $pageSize")
            }
            val page = query(sql, arrayOf(INT8, INT8, INT8, INT8), arrayOf(lastFn, lastVersion, request.minVersion, request.version))
            if (page.isEmpty()) return false
            val pageStart = Id.featureNumberToOrdinal(page.first().tupleNumber.featureNumber)
            val last = page.last().tupleNumber
            lastFn = Id.featureNumberToOrdinal(last.featureNumber)
            lastVersion = last.version

            // Bucket k holds the k-th state of each feature, so no bucket repeats a feature and the history stays in order.
            val buckets = ArrayList<ArrayList<StreamTuple>>()
            val seen = HashMap<Long, Int>()
            for (t in page) {
                // TODO: queryDeleted = false must drop the whole feature when its latest state is a delete.
                if (!request.queryDeleted && isDelete(t)) continue
                val k = seen.merge(t.tupleNumber.featureNumber, 1, Int::plus)!! - 1
                while (buckets.size <= k) buckets.add(ArrayList())
                buckets[k].add(toStreamTuple(t))
            }
            for (bucket in buckets) {
                for (part in bucket.chunked(request.chunkSize)) add(StreamChunk(this, part.toTypedArray()), pageStart)
            }
            val full = page.size == pageSize
            readPosition = if (full || lastFn == Long.MAX_VALUE) lastFn else lastFn + 1
            return full
        }

        override fun recoveryRequestAt(position: Long): StreamRequest = copyWith(request, CURSOR, position)
    }

    class PerTransactionStream(
        session: PsqlStreamSession,
        request: StreamRequest,
        conn: PgConnection,
        private val txns: PgCollection,
        collection: PgCollection,
    ) : PsqlStream(session, request, conn, collection, request.minVersion) {

        private val transactions = ArrayDeque<NakshaTx>()
        private var from = readPosition
        private var lastPage = false

        override fun versionAt(position: Long): Version = Version(position)

        override fun fetch(): Boolean {
            while (transactions.isEmpty()) {
                if (lastPage) return false
                loadTransactions()
            }
            val tx = transactions.removeFirst()
            val txVersion = tx.version.number
            add(StreamTransaction(this, txVersion, Id(tx.id), tx, loadVersion(txVersion).toTypedArray()), txVersion)
            readPosition = txVersion + 1
            return transactions.isNotEmpty() || !lastPage
        }

        private fun loadTransactions() {
            // TODO: no index on collection; this scans every transaction in the range.
            val sql = """SELECT ${PgRows().withCollection(txns).aliases()} FROM ${txns.qualifiedName}
WHERE nv = ${Version.HEAD.number} AND $version >= $1 AND $version <= $2 ORDER BY $version LIMIT $TX_PAGE"""
            val rows = PgRows().withCollection(txns)
            conn.prepare(sql, arrayOf(INT8, INT8)).use { plan ->
                plan.execute(arrayOf(from, request.version)).fetch().use { rows.readAll(it) }
            }
            for (i in 0 until rows.size) {
                val tx = rows[i]?.decodeTransaction() ?: continue
                from = tx.version.number + 1
                if (tx.catalogs[collection.catalogId.text]?.collections?.get(collection.id.text) != null) transactions.addLast(tx)
            }
            if (rows.size < TX_PAGE) lastPage = true
            if (transactions.isEmpty()) readPosition = from
        }

        private fun loadVersion(txVersion: Long): List<StreamTuple> {
            // The lowest two bits of a tuple version hold the action, so match the whole range of the transaction version.
            // TODO: HISTORY has no index on version alone; this is a scan per transaction.
            val base = txVersion and 3L.inv()
            val sql = selectAll("$version >= $1 AND $version <= $2", "ORDER BY $fn")
            return query(sql, arrayOf(INT8, INT8), arrayOf(base, base or 3L))
                .filter { request.queryDeleted || !isDelete(it) }
                .map { toStreamTuple(it) }
        }

        override fun recoveryRequestAt(position: Long): StreamRequest = copyWith(request, "minVersion", position)
    }

    companion object {
        private const val CURSOR = "psqlCursor"
        private const val XYZ = "@ns:com:here:xyz"
        private const val TX_PAGE = 500
        private val INT8 = PgType.INT64.text

        private val keepOrNow = IMemberProcessor { _, _, _, _, value -> (value as? Number)?.toLong() ?: Platform.currentMillis() }
        private val keepChangeCount = IMemberProcessor { _, _, feature, member, value -> member.readLong(feature)?.toInt() ?: value }
        private fun hasXyz(feature: AnyObject, key: String): Boolean = (feature.getPath("properties", XYZ) as? Map<*, *>)?.containsKey(key) == true
        private val keepAuthor = IMemberProcessor { session, _, feature, _, value ->
            if (hasXyz(feature, "author")) value as? String else session?.options?.author ?: NakshaContext.currentContext().author
        }
        private val keepAppId = IMemberProcessor { session, _, feature, _, value ->
            if (hasXyz(feature, "appId")) value as? String else session?.options?.appId ?: NakshaContext.currentContext().appId
        }

        private fun copyWith(request: StreamRequest, key: String, value: Long): StreamRequest {
            val r = StreamRequest()
            r.putAll(request)
            r[key] = value
            return r
        }
    }
}
