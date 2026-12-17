package com.here.naksha.cli.stream.providers

import com.here.naksha.lib.core.util.Hasher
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

class DataHubDbStreamSession(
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
            throw NakshaException(ILLEGAL_ARGUMENT, "Only the latest state or the whole history of a DataHub space can be read")
        }
        val schema = request.catalogId.toString()
        val space = request.collectionId.toString()
        val conn = connect()
        try {
            val table = listOf(space, Hasher.getHash(space)).firstOrNull { exists(conn, DataHubDbStream.quote(schema, it)) }
                ?: throw NakshaException(COLLECTION_NOT_FOUND, "DataHub space not found: $schema.$space")
            val mode = when {
                !exists(conn, DataHubDbStream.quote(schema, table + "_hst")) -> DataHubDbStream.History.NONE
                hasVid(conn, DataHubDbStream.quote(schema, table + "_hst")) -> DataHubDbStream.History.VERSIONED
                else -> DataHubDbStream.History.TIMED
            }
            if (request.queryHistory && mode == DataHubDbStream.History.NONE) {
                log.warn("DataHub space {} has no history, streaming its latest state only", space)
            }
            return DataHubDbStream(this, request, conn, schema, table, mode)
        } catch (e: Throwable) {
            conn.close()
            if (e is SQLException) throw NakshaException(EXCEPTION, "DataHub read of $schema.$space failed: ${e.message}", e)
            throw e
        }
    }

    private fun connect(): Connection {
        val master = Platform.proxy(storage.config.properties, PgConfig::class).master
        val props = Properties()
        props.setProperty("user", master.user)
        props.setProperty("password", master.password)
        props.setProperty("ApplicationName", "naksha-cli-datahub-reader")
        props.setProperty("connectTimeout", maxOf(1, options.connectTimeout / 1000).toString())
        props.setProperty("tcpKeepAlive", "true")
        val host = if (master.host.contains(':')) "[${master.host}]" else master.host
        val conn = try {
            DriverManager.getConnection("jdbc:postgresql://$host:${master.port}/${master.db}", props)
        } catch (e: SQLException) {
            throw NakshaException(EXCEPTION, "Cannot connect to DataHub at $host:${master.port}/${master.db}: ${e.message}", e)
        }
        try {
            if (lockTimeout > 0) conn.createStatement().use { it.execute("SET lock_timeout = $lockTimeout") }
            if (stmtTimeout > 0) conn.createStatement().use { it.execute("SET statement_timeout = $stmtTimeout") }
            if (socketTimeout > 0) conn.setNetworkTimeout({ it.run() }, maxOf(socketTimeout, stmtTimeout + 10_000))
            conn.isReadOnly = true
            conn.autoCommit = false
        } catch (e: SQLException) {
            conn.close()
            throw NakshaException(EXCEPTION, "Cannot set up the DataHub connection: ${e.message}", e)
        }
        return conn
    }

    private fun exists(conn: Connection, qualified: String): Boolean =
        conn.prepareStatement("SELECT to_regclass(?) IS NOT NULL").use { ps ->
            ps.setString(1, qualified)
            ps.executeQuery().use { it.next() && it.getBoolean(1) }
        }

    private fun hasVid(conn: Connection, qualified: String): Boolean =
        conn.prepareStatement("SELECT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = ?::regclass AND attname = 'vid' AND NOT attisdropped)").use { ps ->
            ps.setString(1, qualified)
            ps.executeQuery().use { it.next() && it.getBoolean(1) }
        }

    override fun write(chunk: StreamChunk): Unit = throw unsupportedOp("write")

    override fun isClosed(): Boolean = closed

    override fun close() {
        closed = true
    }

    private companion object {
        val log = LoggerFactory.getLogger(DataHubDbStreamSession::class.java)
    }
}
