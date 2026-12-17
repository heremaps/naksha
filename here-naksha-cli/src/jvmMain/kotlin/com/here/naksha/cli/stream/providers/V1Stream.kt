package com.here.naksha.cli.stream.providers

import naksha.base.Action
import naksha.base.Id
import naksha.base.JvmMap
import naksha.base.NakshaError
import naksha.base.NakshaError.NakshaErrorCompanion.CLOSED
import naksha.base.NakshaError.NakshaErrorCompanion.EXCEPTION
import naksha.base.NakshaError.NakshaErrorCompanion.TIMEOUT
import naksha.base.NakshaException
import naksha.base.Platform
import naksha.base.Version
import naksha.model.streaming.Stream
import naksha.model.streaming.StreamChunk
import naksha.model.streaming.StreamException
import naksha.model.streaming.StreamRequest
import naksha.model.streaming.StreamTuple
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class V1Stream internal constructor(
    session: V1StreamSession,
    request: StreamRequest,
    private val conn: Connection,
    private val schema: String,
    private val table: String,
    hasHistory: Boolean,
) : Stream(session, request) {

    private class Pending(val chunk: StreamChunk, val part: String?, val txn: String?, val after: Long) {
        var acknowledged = false
    }

    private class Row(val tuple: StreamTuple, val i: Long, val part: String?, val txn: String?)

    private val head = quote(schema, table)
    private val hst = quote(schema, table + "_hst")
    private val readHistory = hasHistory && request.queryHistory
    private val live = if (request.queryDeleted) "" else " AND $NOT_DELETED"
    private val chunkSize = maxOf(1, request.chunkSize)
    private val defaultTimeout = session.options.stmtTimeout.let { if (it > 0) it.toLong() else 300_000L }
    private var part: String? = request.getRaw(PART) as? String
    private var txn: String? = request.getRaw(TXN) as? String
    private var reading: String? = null
    private var readAfter: Long = (request.getRaw(AFTER) as? Number)?.toLong() ?: Long.MIN_VALUE
    private var statement: PreparedStatement? = null
    private var rows: ResultSet? = null
    private var windowEnd = Long.MIN_VALUE
    private var window = WINDOW
    private var windowRows = 0
    private var lookahead: Row? = null
    private val buffer = ArrayDeque<Pending>()
    private var done = false
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val pending = ArrayDeque<Pending>()
    private var cursorPart: String? = part
    private var cursorTxn: String? = txn
    private var cursor = readAfter
    private var closed = false
    private var error: NakshaError? = null
    private var ackTuples = 0L
    private var unackTuples = 0L

    override val estimatedTuples: Long = estimate(schema, table, readHistory)

    private val headRange: Pair<Long, Long>? by lazy {
        conn.createStatement().use { st ->
            st.executeQuery("SELECT min(i), max(i) FROM $head").use { rs ->
                if (rs.next() && rs.getObject(1) != null) rs.getLong(1) to rs.getLong(2) else null
            }
        }
    }

    private val partitions: List<String> by lazy {
        conn.prepareStatement(
            "SELECT c.relname FROM pg_inherits h JOIN pg_class c ON c.oid = h.inhrelid WHERE h.inhparent = ?::regclass ORDER BY pg_get_expr(c.relpartbound, c.oid)"
        ).use { ps ->
            ps.setString(1, hst)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }.ifEmpty { listOf(table + "_hst") }
    }

    private val notInHistory: String by lazy {
        val key = conn.prepareStatement("SELECT pg_get_partkeydef(?::regclass)").use { ps ->
            ps.setString(1, hst)
            ps.executeQuery().use { if (it.next()) it.getString(1) else null }
        }
        val match = if (key != null && key.contains("naksha_json_txn_ts")) {
            "xyz_config.naksha_json_txn_ts(x.jsondata) = xyz_config.naksha_json_txn_ts(h.jsondata) " +
                "AND xyz_config.naksha_json_uuid(x.jsondata) = xyz_config.naksha_json_uuid(h.jsondata)"
        } else "x.i = h.i"
        " AND NOT EXISTS (SELECT 1 FROM $hst x WHERE $match OFFSET 0)"
    }

    private val hasTransactions: Boolean by lazy {
        conn.createStatement().use { st ->
            st.executeQuery("SELECT to_regclass('xyz_config.transactions') IS NOT NULL").use { it.next() && it.getBoolean(1) }
        }
    }

    private fun historyQuery(from: String, resume: Boolean): String {
        val txns = "(SELECT $TXN_OF AS txn, min(i) AS i FROM $from GROUP BY 1) x"
        val ranked = if (hasTransactions) {
            "SELECT x.txn, row_number() OVER (ORDER BY t.id NULLS LAST, x.i) AS n FROM $txns LEFT JOIN xyz_config.transactions t " +
                "ON t.txn = NULLIF(x.txn, '')::uuid AND t.\"schema\" = ? AND t.\"table\" = ?"
        } else "SELECT x.txn, row_number() OVER (ORDER BY x.i) AS n FROM $txns"
        val start = if (resume) " AND (o.n > coalesce((SELECT n FROM o WHERE txn = ?), 0) OR o.txn = ? AND i > ?)" else ""
        return "WITH o AS ($ranked) SELECT jsondata::text, regexp_replace(ST_AsGeoJSON(geo, 15), 'nan', '0', 'gi'), i, " +
            "CASE WHEN $DELETED THEN 'DELETE' ELSE $XYZ->>'action' END, o.txn FROM $from JOIN o ON o.txn = $TXN_OF " +
            "WHERE TRUE$start$live ORDER BY o.n, i"
    }

    private fun query(from: String, where: String): String =
        "SELECT jsondata::text, regexp_replace(ST_AsGeoJSON(geo, 15), 'nan', '0', 'gi'), i, " +
            "CASE WHEN $DELETED THEN 'DELETE' ELSE $XYZ->>'action' END FROM $from WHERE $where$live ORDER BY i"

    private fun execute(sql: String, vararg params: Any): ResultSet {
        val ps = conn.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)
        statement = ps
        ps.fetchSize = maxOf(chunkSize, 1000)
        params.forEachIndexed { n, p -> ps.setObject(n + 1, p) }
        val rs = ps.executeQuery()
        rows = rs
        return rs
    }

    private fun closeRows() {
        runCatching { rows?.close() }
        runCatching { statement?.close() }
        rows = null
        statement = null
    }

    private fun openWindow(finished: Boolean): Boolean {
        if (finished) {
            readAfter = windowEnd
            if (windowRows < chunkSize) window = minOf(window * 2, MAX_WINDOW)
        }
        val (min, max) = headRange ?: return false
        if (readAfter >= max) return false
        val lo = maxOf(readAfter, min - 1)
        windowEnd = if (max - lo <= window) max else lo + window
        windowRows = 0
        execute(query("$head h", "i > ? AND i <= ?" + if (readHistory) notInHistory else ""), lo, windowEnd)
        return true
    }

    private fun openPartition(finished: Boolean): Boolean {
        val current = reading ?: part
        val next = when {
            current == null -> partitions.firstOrNull()
            finished -> partitions.getOrNull(partitions.indexOf(current) + 1)
            current in partitions -> current
            else -> partitions.firstOrNull { it > current }
        } ?: return false
        reading = next
        val from = quote(schema, next)
        val resume = next == part && txn != null
        val params = ArrayList<Any>()
        if (hasTransactions) params.addAll(listOf(schema, table))
        if (resume) params.addAll(listOf(txn!!, txn!!, readAfter))
        execute(historyQuery(from, resume), *params.toTypedArray())
        return true
    }

    private fun open(finished: Boolean): Boolean {
        if (part == null && reading == null) {
            if (openWindow(finished)) return true
            if (!readHistory) return false
            return openPartition(false)
        }
        return openPartition(finished)
    }

    private fun nextRow(): Row? {
        lookahead?.let { lookahead = null; return it }
        while (true) {
            val rs = rows
            if (rs != null) {
                if (rs.next()) {
                    windowRows++
                    return toRow(rs, reading != null)
                }
                closeRows()
                conn.commit()
            }
            if (!open(finished = rs != null)) return null
        }
    }

    private fun toRow(rs: ResultSet, history: Boolean): Row {
        val i = rs.getLong(3)
        val feature = Platform.fromJSON(rs.getString(1)) as? JvmMap ?: throw NakshaException(EXCEPTION, "Invalid jsondata at i=$i")
        ((feature["properties"] as? JvmMap)?.get("@ns:com:here:xyz") as? JvmMap)?.let { xyz ->
            xyz.remove("puuid")
            if (xyz["changeCount"] == null) xyz["version"]?.let { xyz["changeCount"] = it }
        }
        rs.getString(2)?.let { feature["geometry"] = Platform.fromJSON(it) }
        val id = feature["id"] as? String ?: throw NakshaException(EXCEPTION, "Feature without id at i=$i")
        val action = when (rs.getString(4)) {
            "CREATE" -> Action.CREATE
            "UPDATE" -> Action.UPDATE
            "DELETE" -> Action.DELETE
            else -> null
        }
        return Row(StreamTuple(Id(id), feature, null, -1L, -1L, action = action), i, reading, if (history) rs.getString(5) else null)
    }

    private fun fetch() {
        var startPart = part
        var startTxn = txn
        var start = readAfter
        val tuples = ArrayList<StreamTuple>(chunkSize)
        val ids = HashSet<String>()
        while (true) {
            val row = nextRow()
            if (row == null) {
                done = true
                break
            }
            if (tuples.isEmpty()) {
                if (row.part != part || row.txn != txn) {
                    startPart = row.part
                    startTxn = row.txn
                    start = Long.MIN_VALUE
                }
            } else if (row.txn != txn || tuples.size >= (if (txn == null) chunkSize else MAX_TX_ROWS) || row.tuple.id.toString() in ids) {
                lookahead = row
                break
            }
            ids.add(row.tuple.id.toString())
            tuples.add(row.tuple)
            readAfter = row.i
            txn = row.txn
            if (row.part != null) part = row.part
        }
        if (tuples.isNotEmpty()) buffer.addLast(Pending(StreamChunk(this, tuples.toTypedArray()), startPart, startTxn, start))
        if (done) release()
    }

    private fun release() {
        closeRows()
        runCatching { conn.rollback() }
        runCatching { conn.close() }
    }

    private fun read() {
        try {
            while (buffer.isEmpty() && !done) fetch()
        } catch (e: NakshaException) {
            lock.withLock { fail(e.error) }
        } catch (e: Throwable) {
            lock.withLock { fail(NakshaError(EXCEPTION, e.message ?: e.toString(), e)) }
        }
        lock.withLock { updateCursorLocked() }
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
        release()
        changed.signalAll()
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
            updateCursorLocked()
            return p.chunk
        }
    }

    override fun acknowledge(chunk: StreamChunk) {
        lock.withLock {
            val p = pending.firstOrNull { it.chunk === chunk } ?: return
            if (p.acknowledged) return
            p.acknowledged = true
            ackTuples += chunk.tuples.size
            unackTuples -= chunk.tuples.size
            while (pending.firstOrNull()?.acknowledged == true) pending.removeFirst()
            changed.signalAll()
        }
    }

    override fun fail(chunk: StreamChunk, reason: NakshaError) = lock.withLock {
        if (error == null) error = reason
        changed.signalAll()
    }

    private fun updateCursorLocked() {
        val first = buffer.firstOrNull()
        cursorPart = if (first != null) first.part else part
        cursorTxn = if (first != null) first.txn else txn
        cursor = first?.after ?: readAfter
    }

    private fun recoveryRequestLocked(): StreamRequest {
        val first = pending.firstOrNull()
        val recoveryPart = if (first != null) first.part else cursorPart
        val recoveryTxn = if (first != null) first.txn else cursorTxn
        val after = first?.after ?: cursor
        val r = StreamRequest()
        r.putAll(request)
        r.remove(AFTER)
        r.remove(PART)
        r.remove(TXN)
        if (recoveryPart != null) r[PART] = recoveryPart
        if (recoveryTxn != null) r[TXN] = recoveryTxn
        if (after != Long.MIN_VALUE) r[AFTER] = after
        return r
    }

    private fun awaitAcknowledgedLocked(timeoutMillis: Long): Boolean {
        var nanos = TimeUnit.MILLISECONDS.toNanos(maxOf(0L, timeoutMillis))
        while (pending.isNotEmpty() && error == null) {
            if (nanos <= 0L) return false
            nanos = changed.awaitNanos(nanos)
        }
        return error == null
    }

    private fun estimate(schema: String, table: String, history: Boolean): Long = try {
        val names = if (history) listOf(table, table + "_hst") else listOf(table)
        conn.prepareStatement(
            "SELECT sum(c.reltuples)::int8, min(c.reltuples) FROM pg_class c WHERE c.relkind = 'r' AND (c.oid = ANY(?::regclass[]) " +
                "OR c.oid IN (SELECT inhrelid FROM pg_inherits WHERE inhparent = ANY(?::regclass[])))"
        ).use { ps ->
            val regs = conn.createArrayOf("text", names.map { quote(schema, it) }.toTypedArray())
            ps.setArray(1, regs)
            ps.setArray(2, regs)
            ps.executeQuery().use { rs -> if (rs.next() && rs.getDouble(2) >= 0) rs.getLong(1) else -1L }
        }
    } catch (_: Exception) {
        runCatching { conn.rollback() }
        -1L
    }

    override val minVersion: Version get() = Version(request.minVersion)
    override val unacknowledgedChunks: Array<StreamChunk>
        get() = lock.withLock { pending.filter { !it.acknowledged }.map { it.chunk }.toTypedArray() }
    override val acknowledgedChunks: Array<StreamChunk>
        get() = lock.withLock { pending.filter { it.acknowledged }.map { it.chunk }.toTypedArray() }
    override val estimatedChunks: Long
        get() = if (estimatedTuples < 0) -1L else (estimatedTuples + chunkSize - 1) / chunkSize
    override val acknowledgedTuples: Long get() = lock.withLock { ackTuples }
    override val unacknowledgedTuples: Long get() = lock.withLock { unackTuples }
    override val isRecoverable: Boolean get() = true

    override fun isAcknowledged(timeoutMillis: Long): Boolean = lock.withLock { awaitAcknowledgedLocked(timeoutMillis) }

    override fun isClosed(): Boolean = lock.withLock { closed }

    override fun close() {
        lock.withLock {
            if (closed) return
            if (!awaitAcknowledgedLocked(defaultTimeout)) fail(error ?: NakshaError(TIMEOUT, "Timeout waiting for acknowledgements"))
            val more = buffer.isNotEmpty() || !done
            val recovery = recoveryRequestLocked()
            shutdownLocked()
            if (more) throw StreamException(recovery, this, NakshaError(CLOSED, "Stream closed with unread chunks"))
        }
    }

    override fun closeForRecovery(): StreamRequest = lock.withLock {
        awaitAcknowledgedLocked(defaultTimeout)
        val recovery = recoveryRequestLocked()
        shutdownLocked()
        recovery
    }

    override fun getRecoveryRequest(): StreamRequest = lock.withLock { recoveryRequestLocked() }

    companion object {
        const val AFTER = "v1After"
        const val PART = "v1Part"
        const val TXN = "v1Txn"
        private const val MAX_TX_ROWS = 100_000
        private const val WINDOW = 100_000L
        private const val MAX_WINDOW = 10_000_000L

        private const val XYZ = "jsondata->'properties'->'@ns:com:here:xyz'"
        private const val DELETED = "($XYZ->>'action' = 'DELETE' OR $XYZ->'deleted' = 'true'::jsonb)"
        private const val NOT_DELETED = "$DELETED IS NOT TRUE"
        private const val TXN_OF = "coalesce($XYZ->>'txn', '')"

        internal fun quote(schema: String, table: String): String =
            "\"${schema.replace("\"", "\"\"")}\".\"${table.replace("\"", "\"\"")}\""
    }
}
