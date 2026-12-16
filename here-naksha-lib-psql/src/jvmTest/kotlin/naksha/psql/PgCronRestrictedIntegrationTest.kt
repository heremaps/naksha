package naksha.psql

import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import naksha.base.Id
import naksha.base.NakshaException
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Needs a fresh isolated cron control database, separately from PgCronIntegrationTest. All target objects are test probes. */
@EnabledIfEnvironmentVariable(named = "NAKSHA_TEST_CRON_RESTRICTED_CONTROL_URL", matches = ".+")
class PgCronRestrictedIntegrationTest {
  @Test
  fun schedulesLocallyAndAcrossDatabasesWithoutPrivilegedCronApis() {
    val controlUrl = System.getenv("NAKSHA_TEST_CRON_RESTRICTED_CONTROL_URL")
    val base = PgInstanceConfig.fromUri(controlUrl)
    val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
    val localRole = "naksha_cron_local_$suffix"
    val remoteRole = "naksha_cron_remote_$suffix"
    val secondRole = "naksha_cron_second_$suffix"
    val maintenanceRole = "naksha_cron_owner_$suffix"
    val otherRole = "naksha_cron_other_$suffix"
    val remoteName = "naksha_cron_remote_$suffix"
    val secondName = "naksha_cron_second_$suffix"
    val localSecret = "local_'\\_$suffix"
    val remoteSecret = "remote_'\\_$suffix"
    val secondSecret = "second_'\\_$suffix"
    val maintenanceSecret = "maintenance_'\\_$suffix"
    val localId = Id("cron_local")
    val remoteId = Id("cron_remote")
    val secondId = Id("cron_second")
    val localConfig = base.copy<PgInstanceConfig>().withUser(localRole).withPassword(localSecret)
    val remoteConfig = base.copy<PgInstanceConfig>().withDb(remoteName).withUser(remoteRole).withPassword(remoteSecret)
    val secondConfig = base.copy<PgInstanceConfig>().withDb(secondName).withUser(secondRole).withPassword(secondSecret)
    val maintenanceConfig = base.copy<PgInstanceConfig>().withUser(maintenanceRole).withPassword(maintenanceSecret)
    val local = PgInstance.of(localConfig)
    val remote = PgInstance.of(remoteConfig)
    val second = PgInstance.of(secondConfig)
    val maintenance = PgInstance.of(maintenanceConfig)
    DriverManager.getConnection(controlUrl).use { admin ->
      assertEquals("0", text(admin, "SELECT count(*) FROM pg_namespace WHERE nspname IN ('naksha~admin', 'naksha~cron')"), "Use a fresh dedicated cron fixture for this test")
      sql(admin, "CREATE EXTENSION IF NOT EXISTS pg_cron; CREATE EXTENSION IF NOT EXISTS dblink")
      sql(admin, "CREATE ROLE ${q(localRole)} LOGIN PASSWORD ${l(localSecret)}; " +
          "CREATE ROLE ${q(remoteRole)} LOGIN PASSWORD ${l(remoteSecret)}; " +
          "CREATE ROLE ${q(secondRole)} LOGIN PASSWORD ${l(secondSecret)}; " +
          "CREATE ROLE ${q(maintenanceRole)} LOGIN PASSWORD ${l(maintenanceSecret)}; " +
          "CREATE ROLE ${q(otherRole)}")
      for (role in listOf(localRole, remoteRole, secondRole)) {
        sql(admin, "GRANT pg_read_all_settings TO ${q(role)}; ALTER ROLE ${q(role)} SET row_security = on")
      }
      sql(admin, "GRANT CONNECT, CREATE ON DATABASE ${q(base.db)} TO ${q(localRole)}; " +
          "GRANT CONNECT, CREATE ON DATABASE ${q(base.db)} TO ${q(maintenanceRole)}; " +
          "GRANT USAGE ON SCHEMA cron TO ${q(maintenanceRole)}; " +
          "GRANT USAGE ON FOREIGN DATA WRAPPER dblink_fdw TO ${q(maintenanceRole)}")
      sql(admin, "CREATE DATABASE ${q(remoteName)} OWNER ${q(remoteRole)} TEMPLATE template0")
      sql(admin, "CREATE DATABASE ${q(secondName)} OWNER ${q(secondRole)} TEMPLATE template0")
      // Simulate Aurora's restricted APIs. This deliberately changes ACLs only on the dedicated disposable fixture.
      val restrictedFunctions = ArrayList<String>()
      admin.createStatement().use { query ->
        query.executeQuery("SELECT p.oid::regprocedure::text FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE n.nspname = 'cron' AND p.proname IN ('schedule_in_database', 'alter_job')").use { rows ->
          while (rows.next()) restrictedFunctions.add(rows.getString(1))
        }
      }
      assertTrue(restrictedFunctions.isNotEmpty())
      for (function in restrictedFunctions) sql(admin, "REVOKE EXECUTE ON FUNCTION $function FROM PUBLIC, ${q(maintenanceRole)}")
      connect(maintenanceConfig).use { control ->
        assertEquals("false", text(control, "SELECT rolsuper::text FROM pg_roles WHERE rolname = current_user"))
        assertEquals("0", text(control, "SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE n.nspname = 'cron' AND p.proname IN ('schedule_in_database', 'alter_job') AND has_function_privilege(p.oid, 'EXECUTE')"))
        connect(localConfig).use { installProbe(it, localId) }
        connect(remoteConfig).use { installProbe(it, remoteId) }
        connect(secondConfig).use { installProbe(it, secondId) }
        assertEquals("prefer", PgConfig().maintenanceSslMode)
        PgCron.ensure(local, localId, maintenanceInstance = maintenance)
        PgCron.ensure(remote, remoteId, maintenanceInstance = maintenance)
        PgCron.ensure(second, secondId, maintenanceInstance = maintenance)
        val localName = PgCron.PREFIX + oid(control, base.db)
        val remoteJobName = PgCron.PREFIX + oid(control, remoteName)
        val secondJobName = PgCron.PREFIX + oid(control, secondName)
        var remoteJob = job(control, remoteJobName)
        val localJob = job(control, localName)
        assertEquals("4", text(control, "SELECT count(*) FROM cron.job WHERE username = current_user"))
        assertEquals("0", text(control, "SELECT count(*) FROM cron.job WHERE username = current_user AND database <> current_database()"))
        assertTrue(command(control, localName).contains("dblink_exec"))
        assertTrue(command(control, remoteJobName).contains("dblink_exec"))
        assertEquals("3", text(control, "SELECT count(*) FROM pg_foreign_server WHERE srvowner = (SELECT oid FROM pg_roles WHERE rolname = current_user)"))
        assertFalse(command(control, remoteJobName).contains(remoteSecret))
        assertEquals(remoteName, text(control, "SELECT o.option_value FROM pg_foreign_server s, pg_options_to_table(s.srvoptions) o WHERE s.srvname = ${l(remoteJobName)} AND o.option_name = 'dbname'"))
        assertEquals(remoteRole, text(control, "SELECT o.option_value FROM pg_user_mappings m, pg_options_to_table(m.umoptions) o WHERE m.srvname = ${l(remoteJobName)} AND m.usename = current_user AND o.option_name = 'user'"))
        assertEquals("prefer", text(control, "SELECT o.option_value FROM pg_foreign_server s, pg_options_to_table(s.srvoptions) o WHERE s.srvname = ${l(remoteJobName)} AND o.option_name = 'sslmode'"))
        assertEquals("0", text(admin, "SELECT count(*) FROM pg_foreign_server s WHERE has_server_privilege(${l(otherRole)}, s.oid, 'USAGE') AND s.srvname IN (${l(remoteJobName)}, ${l(secondJobName)})"))

        // Ordinary schedule updates are sufficient even when alter_job is unavailable.
        accelerate(control, localName)
        accelerate(control, remoteJobName)
        await("Restricted cron workers must execute dblink commands using each target identity") {
          connect(localConfig).use { countRuns(it) > 0 } && connect(remoteConfig).use { countRuns(it) > 0 }
        }
        PgCron.ensure(local, localId, maintenanceInstance = maintenance)
        PgCron.ensure(remote, remoteId, maintenanceInstance = maintenance)
        assertEquals(localJob, job(control, localName))
        assertEquals(remoteJob, job(control, remoteJobName))
        await("A completed dblink worker must be observable") {
          text(admin, "SELECT count(*) FROM cron.job_run_details WHERE jobid = $remoteJob AND status = 'succeeded'").toInt() > 0
        }

        val mappingOid = text(control, "SELECT umid FROM pg_user_mappings WHERE srvname = ${l(remoteJobName)} AND usename = current_user")
        val serverVersion = text(control, "SELECT xmin::text FROM pg_foreign_server WHERE srvname = ${l(remoteJobName)}")
        val pool = Executors.newFixedThreadPool(3)
        try {
          val tasks = (0 until 3).map { pool.submit(Callable { PgCron.ensure(remote, remoteId, maintenanceInstance = maintenance) }) }
          tasks.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
          pool.shutdownNow()
          assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        }
        assertEquals(remoteJob, job(control, remoteJobName))
        assertEquals(mappingOid, text(control, "SELECT umid FROM pg_user_mappings WHERE srvname = ${l(remoteJobName)} AND usename = current_user"))
        assertEquals(serverVersion, text(control, "SELECT xmin::text FROM pg_foreign_server WHERE srvname = ${l(remoteJobName)}"))

        // A similar marker is not a managed job. Reconciliation, removal and cleanup must leave it untouched.
        val managedCommand = command(control, remoteJobName)
        val unrecognizedCommand = "-- naksha.psql.maintenance-unrecognized\nSELECT 1"
        sql(admin, "UPDATE cron.job SET command = ${l(unrecognizedCommand)} WHERE jobid = $remoteJob")
        assertFailsWith<NakshaException> { PgCron.ensure(remote, remoteId, maintenanceInstance = maintenance) }
        assertFailsWith<NakshaException> { PgCron.remove(remote, remoteId, maintenanceInstance = maintenance) }
        sql(control, PgCron.cleanupCommand())
        assertEquals(unrecognizedCommand, command(control, remoteJobName))
        assertEquals(remoteJob, job(control, remoteJobName))
        sql(admin, "UPDATE cron.job SET command = ${l(managedCommand)} WHERE jobid = $remoteJob")

        // Current jobs always execute in the control database; unexpected routing is not silently adopted.
        sql(admin, "UPDATE cron.job SET database = ${l(remoteName)} WHERE jobid = $remoteJob")
        assertFailsWith<NakshaException> { PgCron.ensure(remote, remoteId, maintenanceInstance = maintenance) }
        assertFailsWith<NakshaException> { PgCron.remove(remote, remoteId, maintenanceInstance = maintenance) }
        assertEquals(remoteName, text(control, "SELECT database FROM cron.job WHERE jobid = $remoteJob"))
        sql(admin, "UPDATE cron.job SET database = ${l(base.db)} WHERE jobid = $remoteJob")

        // Disabled current jobs are recreated without alter_job privileges.
        sql(admin, "UPDATE cron.job SET active = false WHERE jobid = $remoteJob")
        PgCron.ensure(remote, remoteId, maintenanceInstance = maintenance)
        assertTrue(job(control, remoteJobName) != remoteJob, "Disabled jobs require replacement because schedule does not reactivate")
        remoteJob = job(control, remoteJobName)
        assertEquals("true", text(control, "SELECT active::text FROM cron.job WHERE jobid = $remoteJob"))

        // Ownership and ACL collisions must not be adopted or leak a new password into an exposed server.
        sql(control, "GRANT USAGE ON FOREIGN SERVER ${q(remoteJobName)} TO ${q(otherRole)}")
        assertFailsWith<NakshaException> { PgCron.ensure(remote, remoteId, maintenanceInstance = maintenance) }
        sql(control, "REVOKE USAGE ON FOREIGN SERVER ${q(remoteJobName)} FROM ${q(otherRole)}")
        sql(control, "COMMENT ON SERVER ${q(remoteJobName)} IS 'unrelated'")
        assertFailsWith<NakshaException> { PgCron.ensure(remote, remoteId, maintenanceInstance = maintenance) }
        sql(control, "COMMENT ON SERVER ${q(remoteJobName)} IS 'naksha.psql.dblink.v1'")

        // Existing connections remain usable after rotation. Reconciliation refreshes only the requested target mapping.
        val newSecret = "rotated_'\\_$suffix"
        sql(admin, "ALTER ROLE ${q(remoteRole)} PASSWORD ${l(newSecret)}")
        val rotated = remoteConfig.copy<PgInstanceConfig>().withPassword(newSecret)
        PgCron.ensure(PgInstance.of(rotated), remoteId, maintenanceInstance = maintenance)
        assertEquals(newSecret, mappingPassword(control, remoteJobName))
        assertEquals(secondSecret, mappingPassword(control, secondJobName))
        assertFalse(command(control, remoteJobName).contains(newSecret))
        sql(control, command(control, remoteJobName))
        PgCron.ensure(second, secondId, maintenanceInstance = maintenance)
        sql(control, command(control, secondJobName))

        // The target identity guard must still reject a changed runtime through dblink.
        connect(rotated.copy<PgInstanceConfig>().withDb(remoteName)).use { target ->
          sql(target, "CREATE OR REPLACE FUNCTION \"naksha~admin\".naksha_version() RETURNS bigint LANGUAGE sql AS 'SELECT 2::bigint'")
          val failure = assertFailsWith<java.sql.SQLException> { sql(control, command(control, remoteJobName)) }
          assertFalse(failure.message.orEmpty().contains(newSecret))
        }
        val remoteRotated = PgInstance.of(rotated.copy<PgInstanceConfig>().withDb(remoteName))
        PgCron.ensure(remoteRotated, remoteId, maintenanceInstance = maintenance)
        sql(control, command(control, remoteJobName))

        // Renaming preserves the OID; reinitialization must immediately repair the route and name guard.
        val renamedName = remoteName + "_renamed"
        sql(admin, "ALTER DATABASE ${q(remoteName)} RENAME TO ${q(renamedName)}")
        val renamed = PgInstance.of(rotated.copy<PgInstanceConfig>().withDb(renamedName))
        PgCron.ensure(renamed, remoteId, maintenanceInstance = maintenance)
        assertEquals(remoteJob, job(control, remoteJobName))
        sql(control, command(control, remoteJobName))

        sql(admin, "DROP DATABASE ${q(secondName)} WITH (FORCE)")
        sql(admin, "CREATE DATABASE ${q(secondName)} OWNER ${q(secondRole)} TEMPLATE template0")
        sql(control, PgCron.cleanupCommand())
        assertEquals("0", text(control, "SELECT count(*) FROM cron.job WHERE jobname = ${l(secondJobName)}"))
        assertEquals("0", text(control, "SELECT count(*) FROM pg_foreign_server WHERE srvname = ${l(secondJobName)}"))
        assertEquals(remoteJob, job(control, remoteJobName))
        PgCron.remove(renamed, remoteId, maintenanceInstance = maintenance)
        PgCron.remove(renamed, remoteId, maintenanceInstance = maintenance)
        PgCron.remove(local, localId, maintenanceInstance = maintenance)
        assertEquals("0", text(control, "SELECT count(*) FROM pg_foreign_server WHERE srvname IN (${l(remoteJobName)}, ${l(secondJobName)})"))
        assertEquals("1", text(control, "SELECT count(*) FROM cron.job WHERE username = current_user"))
      }
    }
  }

  private fun installProbe(conn: Connection, id: Id) {
    sql(conn, "CREATE SCHEMA \"naksha~admin\"; CREATE TABLE \"naksha~admin\".runs (created_at timestamptz DEFAULT clock_timestamp())")
    sql(conn, "CREATE FUNCTION \"naksha~admin\".naksha_storage_id() RETURNS text LANGUAGE sql AS ${l("SELECT ${l(id.text)}::text")}")
    sql(conn, "CREATE FUNCTION \"naksha~admin\".naksha_storage_number() RETURNS bigint LANGUAGE sql AS ${l("SELECT ${id.number}::bigint")}")
    sql(conn, "CREATE FUNCTION \"naksha~admin\".naksha_version() RETURNS bigint LANGUAGE sql AS 'SELECT 1::bigint'")
    sql(conn, "CREATE FUNCTION \"naksha~admin\".naksha_maintain() RETURNS integer LANGUAGE plpgsql AS ${l("BEGIN INSERT INTO \"naksha~admin\".runs DEFAULT VALUES; RETURN 1; END")}")
  }

  private fun connect(config: PgInstanceConfig): Connection = DriverManager.getConnection(config.toJdbcUri(true).replace("ssl=true", "sslmode=prefer"))
  private fun accelerate(conn: Connection, name: String) {
    conn.prepareStatement("SELECT cron.schedule(?, '1 second', ?)").use { query ->
      query.setString(1, name); query.setString(2, command(conn, name)); query.execute()
    }
  }
  private fun mappingPassword(conn: Connection, name: String): String = text(conn, "SELECT o.option_value FROM pg_user_mappings m, pg_options_to_table(m.umoptions) o WHERE m.srvname = ${l(name)} AND m.usename = current_user AND o.option_name = 'password'")
  private fun countRuns(conn: Connection): Int = text(conn, "SELECT count(*) FROM \"naksha~admin\".runs").toInt()
  private fun command(conn: Connection, name: String): String = text(conn, "SELECT command FROM cron.job WHERE username = current_user AND jobname = ${l(name)}")
  private fun job(conn: Connection, name: String): Long = text(conn, "SELECT jobid FROM cron.job WHERE username = current_user AND jobname = ${l(name)}").toLong()
  private fun oid(conn: Connection, name: String): Long = text(conn, "SELECT oid FROM pg_database WHERE datname = ${l(name)}").toLong()
  private fun text(conn: Connection, sql: String): String = conn.createStatement().use { query ->
    query.executeQuery(sql).use { rows -> assertTrue(rows.next()); assertNotNull(rows.getString(1)) }
  }
  private fun sql(conn: Connection, sql: String) { conn.createStatement().use { it.execute(sql) } }
  private fun q(value: String): String = PgUtil.quoteIdent(value)
  private fun l(value: String): String = PgUtil.quoteLiteral(value)
  private fun await(message: String, ready: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
    while (System.nanoTime() < deadline) {
      if (ready()) return
      Thread.sleep(250)
    }
    assertTrue(ready(), message)
  }
}
