package naksha.psql

import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import naksha.base.Id
import naksha.base.NakshaError
import naksha.base.NakshaException
import naksha.base.illegalState
import naksha.psql.PgUtil.PgUtilCompanion.quoteIdent
import naksha.psql.PgUtil.PgUtilCompanion.quoteLiteral

/** Installs cluster-local pg_cron metadata after database bootstrap commits, using private user mappings for dblink credentials. Never changes server configuration, restarts PostgreSQL, or commits caller transactions. @since 3.0 */
internal object PgCron {
  internal const val SCHEDULE = "0 */8 * * *"
  internal const val PREFIX = "naksha-maintain-db-"
  internal const val CLEANUP = "naksha-maintenance-orphans"
  private const val MARKER = "-- naksha.psql.maintenance"
  private const val SERVER_MARKER = "naksha.psql.dblink.v1"
  private const val CONTROL = "naksha~cron"

  private class Target(val name: String, val oid: Long, val schema: Long, val version: Long,
    val cronDatabase: String, val serverAddress: String, val serverPort: Int)

  /** Ensure exactly one control-identity-owned job for this verified target plus one shared cleanup job. Initialization failures after database commit are safe to retry. @since 3.0 */
  fun ensure(
    instance: PgInstance,
    storageId: Id,
    sslMode: String = "prefer",
    maintenanceInstance: PgInstance? = null
  ) {
    try {
      val target = target(instance, storageId, sslMode)
      val controlInstance = controlInstance(target, instance, maintenanceInstance)
      connect(controlInstance, target.cronDatabase, sslMode).use { conn ->
        conn.autoCommit = false
        try {
          lockInstaller(conn)
          execute(conn, "CREATE EXTENSION IF NOT EXISTS pg_cron")
          ownControlSchema(conn)
          val localCommand = maintenanceCommand(target, storageId)
          // A separate maintenance identity cannot directly run target-owned maintenance SQL,
          // even when the target database is also pg_cron's control database.
          val command = if (target.name == target.cronDatabase && controlInstance.user == instance.user) localCommand else {
            val extension = prepareDblink(conn, target, instance, sslMode)
            // Fail before registering a job if server-side authentication or routing cannot reach the verified target.
            conn.prepareStatement("SELECT $extension.dblink_exec(?::text, ?::text)").use { query ->
              query.setString(1, PREFIX + target.oid)
              query.setString(2, "DO " + quoteLiteral("BEGIN\n${identityCheck(target, storageId)}\nEND"))
              query.execute()
            }
            remoteCommand(target, extension, localCommand)
          }
          reconcile(conn, CLEANUP, MARKER + "\n", cleanupCommand())
          reconcile(conn, PREFIX + target.oid, identityHeader(target), command)
          conn.commit()
        } catch (failure: Throwable) {
          conn.rollback()
          throw failure
        }
      }
    } catch (failure: Throwable) {
      // Do not retain JDBC causes, SQL text, connection configuration or server authentication diagnostics.
      val detail = if (failure is NakshaException) failure.error.msg else "SQLSTATE ${(failure as? SQLException)?.sqlState ?: "unavailable"}"
      throw NakshaException(NakshaError.INITIALIZATION_FAILED,
        "Naksha database initialization committed, but pg_cron maintenance setup failed ($detail). Configure preloaded pg_cron, its designated control database, a maintenance identity for shared cron objects, and server-side job authentication. Different target and maintenance identities require dblink, USAGE on dblink_fdw and password-authenticated server-side TCP. Then retry initialization; or explicitly set maintenanceJobs=false for external scheduling.")
    }
  }

  /** Remove only a verified target's managed job and its private dblink mapping; shared cleanup and unrelated jobs remain installed. @since 3.0 */
  fun remove(
    instance: PgInstance,
    storageId: Id,
    sslMode: String = "prefer",
    maintenanceInstance: PgInstance? = null
  ) {
    val target = target(instance, storageId, sslMode)
    val controlInstance = controlInstance(target, instance, maintenanceInstance)
    connect(controlInstance, target.cronDatabase, sslMode).use { conn ->
      conn.autoCommit = false
      try {
        lockInstaller(conn)
        verifyControlSchema(conn)
        conn.prepareStatement("SELECT jobid, database, command FROM cron.job WHERE jobname = ? AND username = current_user").use { query ->
          query.setString(1, PREFIX + target.oid)
          query.executeQuery().use { rows ->
            if (rows.next()) {
              val command = rows.getString("command")
              val valid = command.startsWith(identityHeader(target)) && rows.getString("database") == target.cronDatabase
              if (!valid) throw illegalState("Maintenance job identity does not match the target database")
              unschedule(conn, rows.getLong("jobid"))
            }
          }
        }
        dropServer(conn, PREFIX + target.oid)
        conn.commit()
      } catch (failure: Throwable) {
        conn.rollback()
        throw failure
      }
    }
  }

  private fun lockInstaller(conn: Connection) {
    execute(conn, "SET LOCAL lock_timeout = '10s'; SET LOCAL statement_timeout = '60s'; SET LOCAL row_security = on")
    execute(conn, "SELECT pg_catalog.pg_advisory_xact_lock(1852531051, 1668444014)")
  }

  private fun controlInstance(target: Target, targetInstance: PgInstance, configured: PgInstance?): PgInstance {
    if (configured != null && configured.database != target.cronDatabase) {
      throw illegalState("Maintenance instance database must match the configured pg_cron control database")
    }
    return configured ?: targetInstance
  }

  private fun target(instance: PgInstance, storageId: Id, sslMode: String): Target {
    connect(instance, instance.database, sslMode).use { conn ->
      conn.createStatement().use { query ->
        query.executeQuery("SELECT d.datname, d.oid::bigint AS db_oid, n.oid::bigint AS schema_oid, " +
          "pg_catalog.current_setting('cron.database_name', true) AS cron_db, " +
          "pg_catalog.current_setting('shared_preload_libraries') AS preload, " +
          "pg_catalog.host(pg_catalog.inet_server_addr()) AS server_address, pg_catalog.inet_server_port() AS server_port, " +
          "\"naksha~admin\".naksha_storage_id() AS storage_id, \"naksha~admin\".naksha_storage_number()::text AS storage_number, " +
          "\"naksha~admin\".naksha_version() AS admin_version " +
          "FROM pg_catalog.pg_database d CROSS JOIN pg_catalog.pg_namespace n " +
          "WHERE d.datname = current_database() AND n.nspname = 'naksha~admin'").use { rows ->
          if (!rows.next() || rows.getString("storage_id") != storageId.text || rows.getString("storage_number") != storageId.number.toString()) throw illegalState("Maintenance target is not the initialized Naksha storage")
          val cronDatabase = rows.getString("cron_db")
          if (cronDatabase.isNullOrEmpty() || !rows.getString("preload").split(',').any { it.trim().trim('"') == "pg_cron" }) throw illegalState("pg_cron must be configured in shared_preload_libraries before database installation; no server changes were made")
          return Target(rows.getString("datname"), rows.getLong("db_oid"), rows.getLong("schema_oid"), rows.getLong("admin_version"), cronDatabase,
            rows.getString("server_address"), rows.getInt("server_port"))
        }
      }
    }
  }

  private fun connect(instance: PgInstance, database: String, sslMode: String): Connection {
    if (sslMode !in setOf("disable", "allow", "prefer", "require", "verify-ca", "verify-full")) throw illegalState("Unsupported maintenanceSslMode")
    val properties = Properties()
    properties.setProperty("user", instance.user)
    properties.setProperty("password", instance.password)
    properties.setProperty("connectTimeout", "10")
    properties.setProperty("socketTimeout", "70")
    properties.setProperty("ApplicationName", "naksha-maintenance-install")
    properties.setProperty("sslmode", sslMode)
    properties.setProperty("logServerErrorDetail", "false")
    // PgInstance opens its native JDBC connection without SSL properties: its effective default is prefer.
    // Do not parse its informational URL (which contains ssl=true) or silently weaken an explicit policy.
    val host = if (instance.host.contains(':')) "[${instance.host}]" else instance.host
    val name = java.net.URLEncoder.encode(database, Charsets.UTF_8.name()).replace("+", "%20")
    return DriverManager.getConnection("jdbc:postgresql://$host:${instance.port}/$name", properties)
  }

  private fun ownControlSchema(conn: Connection) {
    conn.prepareStatement("SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?").use { query ->
      query.setString(1, CONTROL)
      query.executeQuery().use { rows ->
        if (!rows.next()) {
          execute(conn, "CREATE SCHEMA \"naksha~cron\"; REVOKE ALL ON SCHEMA \"naksha~cron\" FROM PUBLIC; COMMENT ON SCHEMA \"naksha~cron\" IS 'naksha.psql.cron.v1'")
        }
      }
    }
    verifyControlSchema(conn)
  }

  private fun verifyControlSchema(conn: Connection) {
    conn.createStatement().use { query ->
      query.executeQuery("SELECT n.nspowner = (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user) " +
        "AND pg_catalog.obj_description(n.oid, 'pg_namespace') = 'naksha.psql.cron.v1' AS owned " +
        "FROM pg_catalog.pg_namespace n WHERE n.nspname = 'naksha~cron'").use { rows ->
        if (!rows.next() || !rows.getBoolean("owned")) throw illegalState("The cron control schema must belong to the shared Naksha installer/maintenance role")
      }
    }
  }

  private fun prepareDblink(conn: Connection, target: Target, instance: PgInstance, sslMode: String): String {
    execute(conn, "CREATE EXTENSION IF NOT EXISTS dblink")
    val extension = conn.createStatement().use { query ->
      query.executeQuery("SELECT n.nspname FROM pg_catalog.pg_extension e JOIN pg_catalog.pg_namespace n ON n.oid = e.extnamespace WHERE e.extname = 'dblink'").use { rows ->
        if (!rows.next()) throw illegalState("dblink is unavailable in the cron database")
        quoteIdent(rows.getString(1))
      }
    }
    val name = PREFIX + target.oid
    if (!verifyServer(conn, name)) {
      execute(conn, "CREATE SERVER ${quoteIdent(name)} FOREIGN DATA WRAPPER dblink_fdw")
      execute(conn, "REVOKE ALL ON FOREIGN SERVER ${quoteIdent(name)} FROM PUBLIC")
      execute(conn, "COMMENT ON SERVER ${quoteIdent(name)} IS ${quoteLiteral(SERVER_MARKER)}")
    }
    // Keep the configured writer DNS endpoint so Aurora failover does not pin a former writer's IP.
    // A client-side loopback/forwarded port is not a server-side endpoint; use the observed backend listener there.
    val loopback = instance.host == "localhost" || instance.host == "::1" || instance.host.startsWith("127.")
    val options = linkedMapOf("host" to instance.host, "port" to instance.port.toString(), "dbname" to target.name,
      "sslmode" to sslMode, "connect_timeout" to "10", "options" to "-csearch_path=")
    if (loopback) {
      options["hostaddr"] = target.serverAddress
      options["port"] = target.serverPort.toString()
    }
    val oldOptions = HashMap<String, String>()
    conn.prepareStatement("SELECT o.option_name, o.option_value FROM pg_catalog.pg_foreign_server s, pg_catalog.pg_options_to_table(s.srvoptions) o WHERE s.srvname = ?").use { query ->
      query.setString(1, name)
      query.executeQuery().use { rows -> while (rows.next()) oldOptions[rows.getString(1)] = rows.getString(2) }
    }
    val changes = oldOptions.keys.filter { it !in options }.map { "DROP ${quoteIdent(it)}" } +
      options.filter { (key, value) -> oldOptions[key] != value }
        .map { (key, value) -> "${if (key in oldOptions) "SET" else "ADD"} ${quoteIdent(key)} ${quoteLiteral(value)}" }
    if (changes.isNotEmpty()) execute(conn, "ALTER SERVER ${quoteIdent(name)} OPTIONS (${changes.joinToString(", ")})")
    // Compare inside PostgreSQL: never return stored credentials to the installer, and avoid catalog churn on retries.
    conn.prepareStatement("SELECT m.umoptions @> ARRAY['user=' || ?, 'password=' || ?] AND cardinality(m.umoptions) = 2 " +
      "FROM pg_catalog.pg_user_mappings m WHERE m.srvname = ? AND m.usename = current_user").use { query ->
      query.setString(1, instance.user); query.setString(2, instance.password); query.setString(3, name)
      query.executeQuery().use { rows -> if (rows.next() && rows.getBoolean(1)) return extension }
    }
    // DDL cannot bind options. A temporary invoker function keeps the password out of frontend SQL/pg_stat_activity,
    // and catches dynamic-DDL errors before their SQL context escapes. Privileged parameter/audit logging must still
    // exclude this installer session, as with all password provisioning; the mapping itself is a protected catalog secret.
    execute(conn, """
CREATE OR REPLACE FUNCTION pg_temp.naksha_cron_mapping(server_name text, login_name text, login_password text)
RETURNS void LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS ${'$'}mapping${'$'}
BEGIN
  EXECUTE format('DROP USER MAPPING IF EXISTS FOR %I SERVER %I', current_user, server_name);
  EXECUTE format('CREATE USER MAPPING FOR %I SERVER %I OPTIONS (user %L, password %L)',
    current_user, server_name, login_name, login_password);
EXCEPTION WHEN OTHERS THEN
  RAISE EXCEPTION 'Naksha dblink credential setup failed (SQLSTATE %)', SQLSTATE USING ERRCODE = SQLSTATE;
END
${'$'}mapping${'$'}
""".trimIndent())
    conn.prepareStatement("SELECT pg_temp.naksha_cron_mapping(?, ?, ?)").use { query ->
      query.setString(1, name); query.setString(2, instance.user); query.setString(3, instance.password)
      query.execute()
    }
    return extension
  }

  /** Reject name collisions and grants/mappings that could expose installer credentials to another role. */
  private fun verifyServer(conn: Connection, name: String): Boolean {
    conn.prepareStatement("SELECT s.srvowner = (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user) " +
      "AND pg_catalog.obj_description(s.oid, 'pg_foreign_server') = ? AND w.fdwname = 'dblink_fdw' " +
      "AND NOT EXISTS (SELECT 1 FROM pg_catalog.aclexplode(COALESCE(s.srvacl, pg_catalog.acldefault('S', s.srvowner))) a WHERE a.grantee <> s.srvowner) " +
      "AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_user_mappings m WHERE m.srvid = s.oid AND m.umuser <> s.srvowner) AS owned " +
      "FROM pg_catalog.pg_foreign_server s JOIN pg_catalog.pg_foreign_data_wrapper w ON w.oid = s.srvfdw WHERE s.srvname = ?").use { query ->
      query.setString(1, SERVER_MARKER); query.setString(2, name)
      query.executeQuery().use { rows ->
        if (!rows.next()) return false
        if (!rows.getBoolean("owned")) throw illegalState("The maintenance foreign server must be private to the shared Naksha installer/maintenance role")
        return true
      }
    }
  }

  private fun dropServer(conn: Connection, name: String) {
    if (verifyServer(conn, name)) {
      execute(conn, "DROP USER MAPPING IF EXISTS FOR CURRENT_USER SERVER ${quoteIdent(name)}")
      execute(conn, "DROP SERVER ${quoteIdent(name)}")
    }
  }

  private fun reconcile(conn: Connection, name: String, header: String, command: String) {
    var inactiveJob: Long? = null
    conn.prepareStatement("SELECT jobid, schedule, command, database, active FROM cron.job WHERE jobname = ? AND username = current_user").use { query ->
      query.setString(1, name)
      query.executeQuery().use { rows ->
        if (rows.next()) {
          val oldCommand = rows.getString("command")
          // A target's OID-keyed name and identity header survive database renames.
          if (!oldCommand.startsWith(header)) {
            throw illegalState("A non-Naksha job or a different target occupies the maintenance job name")
          }
          if (rows.getString("database") != conn.catalog) throw illegalState("Maintenance jobs must execute in the cron control database")
          if (rows.getString("schedule") == SCHEDULE && oldCommand == command && rows.getBoolean("active")) return
          if (!rows.getBoolean("active")) inactiveJob = rows.getLong("jobid")
        }
      }
    }
    // schedule does not reactivate disabled jobs. Replace those rows atomically, retaining IDs for ordinary updates.
    if (inactiveJob != null) unschedule(conn, inactiveJob!!)
    conn.prepareStatement("SELECT cron.schedule(?, ?, ?)").use { query ->
      query.setString(1, name); query.setString(2, SCHEDULE); query.setString(3, command)
      query.execute()
    }
  }

  private fun unschedule(conn: Connection, job: Long) {
    conn.prepareStatement("SELECT cron.unschedule(?)").use { query -> query.setLong(1, job); query.execute() }
  }

  private fun execute(conn: Connection, sql: String) {
    conn.createStatement().use { it.execute(sql) }
  }

  private fun header(target: Target): String {
    val hex = target.name.toByteArray(Charsets.UTF_8).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    return "${identityHeader(target)}-- target-db-name-hex: $hex\n"
  }

  private fun identityHeader(target: Target): String = "$MARKER\n-- target-db-oid: ${target.oid}\n"

  private fun identityCheck(target: Target, storageId: Id): String = """
  IF (SELECT oid::bigint FROM pg_catalog.pg_database WHERE datname = current_database()) IS DISTINCT FROM ${target.oid}
     OR pg_catalog.to_regnamespace('"naksha~admin"')::bigint IS DISTINCT FROM ${target.schema} THEN
    RAISE EXCEPTION 'Naksha maintenance target was replaced; reinstall its maintenance job';
  END IF;
  IF "naksha~admin".naksha_storage_id() IS DISTINCT FROM ${quoteLiteral(storageId.text)}
     OR "naksha~admin".naksha_storage_number() IS DISTINCT FROM ${storageId.number}::bigint
     OR "naksha~admin".naksha_version() IS DISTINCT FROM ${target.version}::bigint THEN
    RAISE EXCEPTION 'Naksha maintenance storage identity or runtime changed; reconcile its maintenance job';
  END IF;
""".trimIndent()

  private fun maintenanceCommand(target: Target, storageId: Id): String {
    val body = """
DECLARE checked integer;
BEGIN
  ${identityCheck(target, storageId)}
  IF NOT pg_catalog.pg_try_advisory_xact_lock(1852531051, 1835100526) THEN
    RAISE LOG 'Naksha maintenance skipped: another sweep is running';
    RETURN;
  END IF;
  checked := "naksha~admin".naksha_maintain();
  RAISE LOG 'Naksha partition maintenance completed: % collections checked', checked;
END
""".trimIndent()
    return "${header(target)}SET statement_timeout = '30min'; SET lock_timeout = '1s'; DO ${quoteLiteral(body)};"
  }

  private fun remoteCommand(target: Target, extension: String, command: String): String {
    val body = """
BEGIN
  PERFORM $extension.dblink_exec(${quoteLiteral(PREFIX + target.oid)}::text, ${quoteLiteral(command)}::text);
EXCEPTION WHEN OTHERS THEN
  RAISE EXCEPTION 'Naksha remote maintenance failed (SQLSTATE %)', SQLSTATE USING ERRCODE = SQLSTATE;
END
""".trimIndent()
    return "${header(target)}SET statement_timeout = '31min'; SET lock_timeout = '1s'; DO ${quoteLiteral(body)};"
  }

  /** Uses cluster catalogs only. Target identity is independent of cron.job.database, which is always the control database. */
  internal fun cleanupCommand(): String = """
$MARKER
SET statement_timeout = '1min'; SET lock_timeout = '1s'; SET row_security = on;
DO ${'$'}naksha${'$'}
DECLARE job record; server record;
BEGIN
  IF NOT pg_catalog.pg_try_advisory_xact_lock(1852531051, 1668444014) THEN RETURN; END IF;
  FOR job IN SELECT j.jobid FROM cron.job j
    WHERE j.username = current_user AND j.jobname ~ '^naksha-maintain-db-[0-9]+${'$'}'
      AND pg_catalog.starts_with(j.command, ${quoteLiteral(MARKER + "\n")})
      AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_database d
        WHERE j.jobname = '$PREFIX' || d.oid::text AND
          pg_catalog.starts_with(j.command, ${quoteLiteral(MARKER + "\n-- target-db-oid: ")} || d.oid::text ||
            E'\n-- target-db-name-hex: ' || pg_catalog.encode(pg_catalog.convert_to(d.datname, 'UTF8'), 'hex') || E'\n'))
  LOOP
    PERFORM cron.unschedule(job.jobid);
  END LOOP;
  FOR server IN SELECT s.srvname FROM pg_catalog.pg_foreign_server s
    JOIN pg_catalog.pg_foreign_data_wrapper w ON w.oid = s.srvfdw
    WHERE s.srvowner = (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user)
      AND s.srvname ~ '^naksha-maintain-db-[0-9]+${'$'}' AND w.fdwname = 'dblink_fdw'
      AND pg_catalog.obj_description(s.oid, 'pg_foreign_server') = ${quoteLiteral(SERVER_MARKER)}
      AND NOT EXISTS (SELECT 1 FROM cron.job j WHERE j.username = current_user AND j.jobname = s.srvname)
      AND NOT EXISTS (SELECT 1 FROM pg_catalog.aclexplode(COALESCE(s.srvacl, pg_catalog.acldefault('S', s.srvowner))) a WHERE a.grantee <> s.srvowner)
      AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_user_mappings m WHERE m.srvid = s.oid AND m.umuser <> s.srvowner)
  LOOP
    EXECUTE format('DROP USER MAPPING IF EXISTS FOR %I SERVER %I', current_user, server.srvname);
    EXECUTE format('DROP SERVER %I', server.srvname);
  END LOOP;
  DELETE FROM cron.job_run_details r WHERE r.username = current_user
    AND r.end_time < pg_catalog.clock_timestamp() - interval '30 days'
    AND pg_catalog.starts_with(r.command, ${quoteLiteral(MARKER + "\n")});
END
${'$'}naksha${'$'};
""".trimIndent()
}
