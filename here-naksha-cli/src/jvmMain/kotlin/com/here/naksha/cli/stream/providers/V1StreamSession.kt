package com.here.naksha.cli.stream.providers

import naksha.base.NakshaError.NakshaErrorCompanion.CLOSED
import naksha.base.NakshaError.NakshaErrorCompanion.COLLECTION_NOT_FOUND
import naksha.base.NakshaError.NakshaErrorCompanion.EXCEPTION
import naksha.base.NakshaError.NakshaErrorCompanion.ILLEGAL_ARGUMENT
import naksha.base.NakshaException
import naksha.base.Platform
import naksha.base.Version
import naksha.base.unsupportedOp
import naksha.model.IStorage
import naksha.model.IStreamSession
import naksha.model.SessionOptions
import naksha.model.streaming.Stream
import naksha.model.streaming.StreamChunk
import naksha.model.streaming.StreamRequest
import naksha.psql.PgConfig
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties

class V1StreamSession(
    override val storage: IStorage,
    override val options: SessionOptions,
) : IStreamSession {
    override var socketTimeout: Int = options.socketTimeout
    override var stmtTimeout: Int = options.stmtTimeout
    override var lockTimeout: Int = options.lockTimeout

    @Volatile
    private var closed = false

    override val mayRead: Boolean get() = true
    override val mayWrite: Boolean get() = false

    override fun read(request: StreamRequest): Stream {
        if (closed) throw NakshaException(CLOSED, "Session closed")
        if (request.version != Version.HEAD.number) {
            throw NakshaException(ILLEGAL_ARGUMENT, "Naksha V1 has no global versions, only the latest state or the whole history can be read")
        }
        val schema = request.catalogId.toString()
        val table = request.collectionId.toString()
        if (!request.ignoreTransactions) {
            log.warn("Transactions of Naksha V1 are not read yet, streaming {}.{} per feature", schema, table)
        }
        val conn = connect()
        try {
            if (!exists(conn, V1Stream.quote(schema, table))) throw NakshaException(COLLECTION_NOT_FOUND, "Naksha V1 table not found: $schema.$table")
            val history = exists(conn, V1Stream.quote(schema, table + "_hst"))
            if (request.queryHistory && !history) log.warn("Naksha V1 table {}.{} has no history, streaming its latest state only", schema, table)
            return V1Stream(this, request, conn, schema, table, history)
        } catch (e: Throwable) {
            conn.close()
            if (e is SQLException) throw NakshaException(EXCEPTION, "Naksha V1 read of $schema.$table failed: ${e.message}", e)
            throw e
        }
    }

    private fun connect(): Connection {
        val master = Platform.proxy(storage.config.properties, PgConfig::class).master
        val props = Properties()
        props.setProperty("user", master.user)
        props.setProperty("password", master.password)
        props.setProperty("ApplicationName", "naksha-cli-v1-reader")
        props.setProperty("connectTimeout", maxOf(1, options.connectTimeout / 1000).toString())
        props.setProperty("tcpKeepAlive", "true")
        val host = if (master.host.contains(':')) "[${master.host}]" else master.host
        val conn = try {
            DriverManager.getConnection("jdbc:postgresql://$host:${master.port}/${master.db}", props)
        } catch (e: SQLException) {
            throw NakshaException(EXCEPTION, "Cannot connect to Naksha V1 at $host:${master.port}/${master.db}: ${e.message}", e)
        }
        try {
            if (lockTimeout > 0) conn.createStatement().use { it.execute("SET lock_timeout = $lockTimeout") }
            if (stmtTimeout > 0) conn.createStatement().use { it.execute("SET statement_timeout = $stmtTimeout") }
            if (socketTimeout > 0) conn.setNetworkTimeout({ it.run() }, maxOf(socketTimeout, stmtTimeout + 10_000))
            conn.isReadOnly = true
            conn.autoCommit = false
        } catch (e: SQLException) {
            conn.close()
            throw NakshaException(EXCEPTION, "Cannot set up the Naksha V1 connection: ${e.message}", e)
        }
        return conn
    }

    private fun exists(conn: Connection, qualified: String): Boolean =
        conn.prepareStatement("SELECT to_regclass(?) IS NOT NULL").use { ps ->
            ps.setString(1, qualified)
            ps.executeQuery().use { it.next() && it.getBoolean(1) }
        }

    override fun write(chunk: StreamChunk): Unit = throw unsupportedOp("write")

    override fun isClosed(): Boolean = closed

    override fun close() {
        closed = true
    }

    private companion object {
        val log = LoggerFactory.getLogger(V1StreamSession::class.java)
    }
}
