package naksha.psql

import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import naksha.base.Id
import naksha.base.NakshaException
import naksha.model.Naksha
import naksha.model.objects.NakshaBook
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@EnabledIfEnvironmentVariable(named = "NAKSHA_TEST_GLOBAL_BOOK_ISOLATION_DB_URL", matches = ".+")
class PgGlobalBookIsolationTest {
  @Test
  fun concurrentDuplicatePublicationHasOneWinnerAndCachesAreDatabaseScoped() {
    assertTrue(System.getenv("NAKSHA_TEST_PSQL_DB_URL").isNullOrEmpty())
    assertTrue(System.getProperty("naksha.test.psql.db.url").isNullOrEmpty())
    val url = System.getenv("NAKSHA_TEST_GLOBAL_BOOK_ISOLATION_DB_URL")
    val otherDatabase = "naksha_book_isolation_" + UUID.randomUUID().toString().replace("-", "").take(12)
    DriverManager.getConnection(url).use { jdbc ->
      jdbc.createStatement().use { sql ->
        sql.executeQuery("SELECT 1 FROM pg_namespace WHERE nspname = 'naksha~admin'").use { rows ->
          assertFalse(rows.next(), "requires a fresh disposable database")
        }
        sql.execute("CREATE DATABASE ${PgUtil.quoteIdent(otherDatabase)} TEMPLATE template0")
      }
    }
    val peerUrl = PgInstanceConfig.fromUri(url).withDb(otherDatabase).toJdbcUri(true).replace("ssl=true", "ssl=false")
    val firstConfig = config("global_book_isolation_first", url)
    val secondConfig = config("global_book_isolation_second", peerUrl)
    val first = PgStorage(firstConfig, true, false)
    val second = PgStorage(secondConfig, true, false)
    val key = Id("42")
    val options = Naksha.useAdminOptions()
    val ready = CountDownLatch(2)
    val start = CountDownLatch(1)
    val executor = Executors.newFixedThreadPool(2)
    val results = try {
      val changes = listOf("first candidate", "second candidate").map { label ->
        executor.submit(Callable<Pair<String, NakshaException?>> {
          // Separate database-cache instances so only the database can arbitrate the initial contention.
          PgStorage(firstConfig, false, false).newSession(options, false).use { writer ->
            ready.countDown()
            assertTrue(start.await(30, TimeUnit.SECONDS))
            val failure = try {
              writer.storeGlobalBook(NakshaBook(key.text).apply { memberValues.add(label) })
              writer.commit()
              null
            } catch (e: NakshaException) {
              writer.rollback()
              e
            }
            label to failure
          }
        })
      }
      assertTrue(ready.await(30, TimeUnit.SECONDS))
      start.countDown()
      changes.map { it.get(60, TimeUnit.SECONDS) }
    } finally {
      executor.shutdownNow()
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS))
    }
    val winner = results.single { it.second == null }.first
    val rejected = results.single { it.second != null }.second
    assertIs<NakshaException>(rejected)
    first.newSession(options, true).use { reader -> assertEquals(winner, reader.getGlobalBook(key)?.get(0)) }
    second.newSession(options, true).use { reader -> assertNull(reader.getGlobalBook(key)) }
    second.newSession(options, false).use { writer ->
      writer.storeGlobalBook(NakshaBook(key.text).apply { memberValues.add("same number, other database") })
      writer.commit()
    }
    first.newSession(options, true).use { reader -> assertEquals(winner, reader.getGlobalBook(key)?.get(0)) }
    second.newSession(options, true).use { reader -> assertEquals("same number, other database", reader.getGlobalBook(key)?.get(0)) }
  }

  private fun config(id: String, uri: String) = PgConfig(id).apply {
    className = "naksha.psql.PgStorage"
    master = PgInstanceConfig.fromUri(uri)
    maintenanceJobs = false
  }
}
