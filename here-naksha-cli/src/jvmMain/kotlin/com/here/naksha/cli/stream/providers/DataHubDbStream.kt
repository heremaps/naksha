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

class DataHubDbStream internal constructor(
    session: DataHubDbStreamSession,
    request: StreamRequest,
    private val conn: Connection,
    private val schema: String,
    private val table: String,
    mode: History,
) : Stream(session, request) {

    enum class History { NONE, VERSIONED, TIMED }

    private data class Position(val key: Long, val deletes: Int, val id: String?)

    private class Pending(val chunk: StreamChunk, val after: Position?, val i: Long) {
        var acknowledged = false
    }

    private class Row(val tuple: StreamTuple, val i: Long, val group: Position?)

    private val head = quote(schema, table)
    private val hst = quote(schema, table + "_hst")
    private val history = if (request.queryHistory) mode else History.NONE
    private val chunkSize = maxOf(1, request.chunkSize)
    private val defaultTimeout = session.options.stmtTimeout.let { if (it > 0) it.toLong() else 300_000L }
    private var readAfter: Long = (request.getRaw(AFTER) as? Number)?.toLong() ?: Long.MIN_VALUE
    private var position: Position? = (request.getRaw(KEY) as? Number)?.let {
        Position(it.toLong(), (request.getRaw(DELETES) as? Number)?.toInt() ?: 0, request.getRaw(ID) as? String)
    }
    private var statement: PreparedStatement? = null
    private var rows: ResultSet? = null
    private var windowEnd = Long.MIN_VALUE
    private var window = if (history == History.TIMED) DAY else WINDOW
    private var windowRows = 0
    private var lookahead: Row? = null
    private val buffer = ArrayDeque<Pending>()
    private var done = false
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val pending = ArrayDeque<Pending>()
    private var cursor: Position? = position
    private var cursorI = readAfter
    private var closed = false
    private var error: NakshaError? = null
    private var ackTuples = 0L
    private var unackTuples = 0L

    override val estimatedTuples: Long = estimate()

    private val range: Pair<Long, Long>? by lazy {
        val ts = "$XYZ->'updatedAt'"
        val v = "$XYZ->'version'"
        val last = "$XYZ->'lastVersion'"
        val sql = when (history) {
            History.NONE -> "SELECT min(i), max(i) FROM $head"
            History.VERSIONED -> "SELECT least(${edge(hst, v, true, " AND $v > '0'::jsonb")}, ${edge(hst, last, true)}), " +
                "greatest(${edge(hst, v, false)}, ${edge(hst, last, false)})"
            History.TIMED -> "SELECT least(${edge(hst, ts, true)}, ${edge(head, ts, true)}), greatest(${edge(hst, ts, false)}, ${edge(head, ts, false)})"
        }
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> if (rs.next() && rs.getObject(1) != null) rs.getLong(1) to rs.getLong(2) else null }
        }
    }

    private fun edge(from: String, expr: String, first: Boolean, where: String = ""): String =
        "(SELECT ($expr)::text::int8 FROM $from WHERE $expr IS NOT NULL$where ORDER BY $expr${if (first) "" else " DESC"} LIMIT 1)"

    private fun windowQuery(resume: Boolean): String {
        val geo = "regexp_replace(ST_AsGeoJSON(geo, 15), 'nan', '0', 'gi')"
        val start = if (resume) " AND (k > ? OR k = ? AND (d > ? OR d = ? AND id > ?))" else ""
        return when (history) {
            History.NONE -> "SELECT jsondata::text, $geo, i FROM $head WHERE i > ? AND i <= ? ORDER BY i"
            History.VERSIONED -> {
                val where = "($XYZ->'version' > to_jsonb(?::int8) AND $XYZ->'version' <= to_jsonb(?::int8) " +
                    "OR $XYZ->'version' = '0'::jsonb AND $XYZ->'lastVersion' > to_jsonb(?::int8) AND $XYZ->'lastVersion' <= to_jsonb(?::int8))" +
                    if (request.queryDeleted) "" else " AND $NOT_DELETED"
                "SELECT j, g, 0, k, d, id, false FROM (SELECT jsondata::text j, $geo g, " +
                    "coalesce(nullif($XYZ->'version', '0'::jsonb), $XYZ->'lastVersion')::text::int8 k, " +
                    "CASE WHEN $DELETED THEN 1 ELSE 0 END d, jsondata->>'id' id FROM $hst WHERE $where) x WHERE TRUE$start ORDER BY k, d, id"
            }
            History.TIMED -> {
                val window = "$XYZ->'updatedAt' > to_jsonb(?::int8) AND $XYZ->'updatedAt' <= to_jsonb(?::int8)"
                val ts = "($XYZ->>'updatedAt')::int8"
                val deletes = if (request.queryDeleted) " UNION ALL SELECT jsondata::text, $geo, $ts, 1, jsondata->>'id', false FROM $hst WHERE $window AND $DELETED" else ""
                "SELECT j, g, 0, k, d, id, strip FROM (" +
                    "SELECT jsondata::text j, $geo g, $ts k, 0 d, jsondata->>'id' id, $DELETED strip FROM $hst " +
                    "WHERE $window AND NOT ($DELETED AND uuid LIKE '%\\_deleted')$deletes" +
                    " UNION ALL SELECT jsondata::text, $geo, $ts, 0, jsondata->>'id', false FROM $head t WHERE $window " +
                    "AND NOT EXISTS (SELECT 1 FROM $hst x WHERE x.uuid = t.$XYZ->>'uuid')" +
                    ") x WHERE TRUE$start ORDER BY k, d, id"
            }
        }
    }

    private fun windows(): Int = when (history) {
        History.TIMED -> if (request.queryDeleted) 3 else 2
        History.VERSIONED -> 2
        History.NONE -> 1
    }

    private fun execute(sql: String, params: List<Any>): ResultSet {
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

    private fun open(finished: Boolean): Boolean {
        val (min, max) = range ?: return false
        val resumeAt = position
        val lo = if (finished) {
            if (windowRows < chunkSize) window = minOf(window * 2, if (history == History.TIMED) MAX_DAYS * DAY else MAX_WINDOW)
            else if (windowRows > 10 * chunkSize) window = maxOf(window / 4, 1)
            windowEnd
        } else if (history == History.NONE) {
            maxOf(readAfter, min - 1)
        } else {
            maxOf((resumeAt?.key ?: min) - 1, min - 1)
        }
        if (lo >= max) return false
        windowEnd = if (max - lo <= window) max else lo + window
        windowRows = 0
        val resume = !finished && history != History.NONE && resumeAt != null
        val params = ArrayList<Any>()
        repeat(windows()) { params.addAll(listOf(lo, windowEnd)) }
        if (resume) params.addAll(listOf(resumeAt!!.key, resumeAt.key, resumeAt.deletes, resumeAt.deletes, resumeAt.id ?: ""))
        execute(windowQuery(resume), params)
        return true
    }

    private fun nextRow(): Row? {
        lookahead?.let { lookahead = null; return it }
        var finished = false
        while (true) {
            val rs = rows
            if (rs != null) {
                if (rs.next()) {
                    windowRows++
                    return toRow(rs)
                }
                closeRows()
                conn.commit()
                finished = true
            }
            if (!open(finished)) return null
        }
    }

    private fun toRow(rs: ResultSet): Row {
        val feature = Platform.fromJSON(rs.getString(1)) as? JvmMap ?: throw NakshaException(EXCEPTION, "Invalid jsondata in $schema.$table")
        val id = feature["id"] as? String ?: throw NakshaException(EXCEPTION, "Feature without id in $schema.$table")
        rs.getString(2)?.let { feature["geometry"] = Platform.fromJSON(it) }
        val xyz = (feature["properties"] as? JvmMap)?.get(XYZ_NS) as? JvmMap
        val created = xyz?.get("puuid") == null
        xyz?.remove("puuid")
        if (history == History.NONE) return Row(StreamTuple(Id(id), feature, null, -1L, -1L), rs.getLong(3), null)
        val deletes = rs.getInt(5)
        if (rs.getBoolean(7)) xyz?.remove("deleted")
        if (history == History.VERSIONED && xyz != null && (xyz["version"] as? Number)?.toLong() == 0L) xyz["lastVersion"]?.let { xyz["version"] = it; xyz.remove("lastVersion") }
        val action = when {
            deletes == 1 -> Action.DELETE
            created -> Action.CREATE
            else -> Action.UPDATE
        }
        return Row(StreamTuple(Id(id), feature, null, -1L, -1L, action = action), readAfter, Position(rs.getLong(4), deletes, id))
    }

    private fun sameGroup(a: Position?, b: Position?): Boolean = a?.key == b?.key && a?.deletes == b?.deletes

    private fun fetch() {
        val start = position
        val startI = readAfter
        val tuples = ArrayList<StreamTuple>(chunkSize)
        val ids = HashSet<String>()
        var group: Position? = null
        while (true) {
            val row = nextRow()
            if (row == null) {
                done = true
                break
            }
            if (tuples.isEmpty()) {
                group = row.group
            } else if (!sameGroup(row.group, group) || tuples.size >= (if (group == null) chunkSize else MAX_TX_ROWS) || row.tuple.id.toString() in ids) {
                lookahead = row
                break
            }
            ids.add(row.tuple.id.toString())
            tuples.add(row.tuple)
            if (row.group != null) position = row.group else readAfter = row.i
        }
        if (tuples.isNotEmpty()) buffer.addLast(Pending(StreamChunk(this, tuples.toTypedArray()), start, startI))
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
        cursor = if (first != null) first.after else position
        cursorI = first?.i ?: readAfter
    }

    private fun recoveryRequestLocked(): StreamRequest {
        val first = pending.firstOrNull()
        val at = if (first != null) first.after else cursor
        val i = first?.i ?: cursorI
        val r = StreamRequest()
        r.putAll(request)
        for (key in listOf(AFTER, KEY, DELETES, ID)) r.remove(key)
        if (at != null) {
            r[KEY] = at.key
            r[DELETES] = at.deletes
            if (at.id != null) r[ID] = at.id
        }
        if (i != Long.MIN_VALUE) r[AFTER] = i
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

    private fun estimate(): Long = try {
        val names = if (history == History.NONE) listOf(head) else listOf(head, hst)
        conn.prepareStatement("SELECT sum(reltuples)::int8, min(reltuples) FROM pg_class WHERE oid = ANY(?::regclass[])").use { ps ->
            ps.setArray(1, conn.createArrayOf("text", names.toTypedArray()))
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
        const val AFTER = "datahubAfter"
        const val KEY = "datahubKey"
        const val DELETES = "datahubDeletes"
        const val ID = "datahubId"
        private const val MAX_TX_ROWS = 100_000
        private const val WINDOW = 100_000L
        private const val MAX_WINDOW = 10_000_000L
        private const val DAY = 86_400_000L
        private const val MAX_DAYS = 365L
        private const val XYZ_NS = "@ns:com:here:xyz"

        private const val XYZ = "jsondata->'properties'->'@ns:com:here:xyz'"
        private const val DELETED = "($XYZ->'deleted' = 'true'::jsonb)"
        private const val NOT_DELETED = "$DELETED IS NOT TRUE"

        internal fun quote(schema: String, table: String): String =
            "\"${schema.replace("\"", "\"\"")}\".\"${table.replace("\"", "\"\"")}\""
    }
}
