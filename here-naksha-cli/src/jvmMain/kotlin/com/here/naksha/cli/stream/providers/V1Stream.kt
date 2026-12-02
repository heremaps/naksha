package com.here.naksha.cli.stream.providers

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

/** Streams a V1 space in `i` order on one server-side cursor; recovery resumes after the oldest unacknowledged chunk. */
class V1Stream internal constructor(
    session: V1StreamSession,
    request: StreamRequest,
    private val conn: Connection,
    schema: String,
    table: String,
    hasHistory: Boolean,
) : Stream(session, request) {

    private class Pending(val chunk: StreamChunk, val after: Long) {
        var acknowledged = false
    }

    private class Row(val tuple: StreamTuple, val i: Long)

    private val sql = sql(quote(schema, table), quote(schema, table + "_hst"), hasHistory, request)
    private val chunkSize = maxOf(1, request.chunkSize)
    private val defaultTimeout = session.options.stmtTimeout.let { if (it > 0) it.toLong() else 300_000L }
    private var readAfter: Long = (request.getRaw(AFTER) as? Number)?.toLong() ?: Long.MIN_VALUE
    private var statement: PreparedStatement? = null
    private var rows: ResultSet? = null
    private var lookahead: Row? = null
    private val buffer = ArrayDeque<Pending>()
    private var done = false
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val pending = ArrayDeque<Pending>()
    private var cursor = readAfter
    private var closed = false
    private var error: NakshaError? = null
    private var ackTuples = 0L
    private var unackTuples = 0L

    override val estimatedTuples: Long = estimate(schema, table, hasHistory && request.queryHistory)

    private fun open(): ResultSet {
        val ps = conn.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)
        statement = ps
        ps.fetchSize = maxOf(chunkSize, 1000)
        for (p in 1..sql.count { it == '?' }) ps.setLong(p, readAfter)
        return ps.executeQuery().also { rows = it }
    }

    private fun nextRow(rs: ResultSet): Row? {
        lookahead?.let { lookahead = null; return it }
        if (!rs.next()) return null
        val i = rs.getLong(3)
        val feature = Platform.fromJSON(rs.getString(1)) as? JvmMap ?: throw NakshaException(EXCEPTION, "Invalid jsondata at i=$i")
        rs.getString(2)?.let { feature["geometry"] = Platform.fromJSON(it) }
        val id = feature["id"] as? String ?: throw NakshaException(EXCEPTION, "Feature without id at i=$i")
        return Row(StreamTuple(Id(id), feature, null, -1L, -1L), i)
    }

    private fun fetch() {
        val rs = rows ?: open()
        val start = readAfter
        val tuples = ArrayList<StreamTuple>(chunkSize)
        val ids = HashSet<String>()
        while (tuples.size < chunkSize) {
            val row = nextRow(rs)
            if (row == null) {
                done = true
                break
            }
            if (!ids.add(row.tuple.id.toString())) {
                lookahead = row
                break
            }
            tuples.add(row.tuple)
            readAfter = row.i
        }
        if (tuples.isNotEmpty()) buffer.addLast(Pending(StreamChunk(this, tuples.toTypedArray()), start))
        if (done) release()
    }

    private fun release() {
        runCatching { rows?.close() }
        runCatching { statement?.close() }
        runCatching { conn.rollback() }
        runCatching { conn.close() }
        rows = null
        statement = null
    }

    private fun read() {
        try {
            while (buffer.isEmpty() && !done) fetch()
        } catch (e: NakshaException) {
            lock.withLock { fail(e.error) }
        } catch (e: Throwable) {
            lock.withLock { fail(NakshaError(EXCEPTION, e.message ?: e.toString(), e)) }
        }
        lock.withLock { cursor = buffer.firstOrNull()?.after ?: readAfter }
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
            cursor = buffer.firstOrNull()?.after ?: readAfter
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

    private fun recoveryRequestLocked(): StreamRequest {
        val after = pending.firstOrNull()?.after ?: cursor
        val r = StreamRequest()
        r.putAll(request)
        r.remove(AFTER)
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

        private const val ACTION = "jsondata->'properties'->'@ns:com:here:xyz'->>'action'"

        internal fun quote(schema: String, table: String): String =
            "\"${schema.replace("\"", "\"\"")}\".\"${table.replace("\"", "\"\"")}\""

        private fun sql(head: String, hst: String, hasHistory: Boolean, request: StreamRequest): String {
            val parts = ArrayList<String>()
            if (hasHistory && request.queryHistory) {
                val notDeleted = if (request.queryDeleted) "" else " AND ($ACTION) IS DISTINCT FROM 'DELETE'"
                parts.add("SELECT jsondata, geo, i FROM $hst WHERE i > ?$notDeleted")
                parts.add("SELECT jsondata, geo, i FROM $head h WHERE i > ? AND NOT EXISTS (SELECT 1 FROM $hst x WHERE x.i = h.i)")
            } else {
                parts.add("SELECT jsondata, geo, i FROM $head WHERE i > ?")
                if (hasHistory && request.queryDeleted) {
                    parts.add(
                        "SELECT jsondata, geo, i FROM (SELECT DISTINCT ON (jsondata->>'id') jsondata, geo, i FROM $hst " +
                            "ORDER BY jsondata->>'id', i DESC) d WHERE i > ? AND ($ACTION) = 'DELETE' " +
                            "AND NOT EXISTS (SELECT 1 FROM $head h WHERE h.jsondata->>'id' = d.jsondata->>'id')"
                    )
                }
            }
            return "SELECT jsondata::text, ST_AsGeoJSON(geo, 15), i FROM (${parts.joinToString(" UNION ALL ")}) u ORDER BY i"
        }
    }
}
