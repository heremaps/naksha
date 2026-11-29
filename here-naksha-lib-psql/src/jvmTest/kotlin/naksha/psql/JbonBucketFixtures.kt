package naksha.psql

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/** Enables benchmarks that consume externally supplied sample files, never downloads them. @since 3.0 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@EnabledIfEnvironmentVariable(named = "NAKSHA_JBON_BUCKET_TESTS", matches = "true")
internal annotation class JbonBucketFixtures
