# Advanced Naksha testing

Use the [README testing setup](../README.md#testing) for the ordinary JVM and Node checks. This page covers focused opt-in runs. Use disposable databases: these tests can create, modify, and drop database fixtures. Do not use a database you need to keep.

## Isolated PostgreSQL suites

Create a **fresh separate database for each suite** using the PostgreSQL 18.6 test image or an equivalently configured instance. Export its JDBC URL both as `NAKSHA_TEST_PSQL_DB_URL` and as the table's `NAKSHA_TEST_<SUITE>_DB_URL`. Do not export multiple suite URLs pointing at one database; some tests require an empty database or check initialization and locking directly. Disable maintenance-job registration for these non-cron runs.

For example, after creating the disposable database, put its JDBC URL in `SUITE_DB_URL` and run:

```bash
NAKSHA_TEST_PSQL_DB_URL="$SUITE_DB_URL" \
NAKSHA_TEST_PLV8_DB_URL="$SUITE_DB_URL" \
NAKSHA_TEST_MAINTENANCE_JOBS=false \
./gradlew :here-naksha-lib-psql:jvmTest --tests 'naksha.psql.PgPlv8MaintenanceTest' --rerun --console=plain
```

| `<SUITE>` | Test class (under `naksha.psql`) |
| --- | --- |
| `BOOTSTRAP` | `PgBootstrapTest` |
| `BOOTSTRAP_LOCK` | `PgBootstrapConcurrencyTest` |
| `BATCH` | `PgBatchMutationTest` |
| `CATALOG` | `PgCatalogCreationTest` |
| `CREATE` | `PgCreateFlowTest` |
| `DROP` | `PgDatabaseDropTest` |
| `INSERT` | `PgDatabaseInsertTest` |
| `UPDATE` | `PgDatabaseUpdateUpsertTest` |
| `MUTATION` | `PgDatabaseMutationCorrectnessTest` |
| `SESSION` | `PgSessionMutationTest` |
| `EMPTY_TOMBSTONE` | `PgEmptyTombstoneReadTest` |
| `READ` | `PgReadFlowTest` |
| `QUERY` | `PgQueryHistoryPartitionTest` |
| `WRITER` | `PgWriterOrderingRegressionTest` |
| `COVERAGE` | `PgWriterCoverageTest` |
| `CONCURRENCY` | `PgMaintenanceConcurrencyTest` |
| `PERMISSIONS` | `PgMaintenancePermissionsTest` |
| `PLV8` | `PgPlv8MaintenanceTest` |
| `GLOBAL_BOOK` | `PgGlobalBookTest` |

For `PgGlobalBookIsolationTest`, set only `NAKSHA_TEST_GLOBAL_BOOK_ISOLATION_DB_URL` to a fresh disposable database on a cluster where the role can create another database. Leave `NAKSHA_TEST_PSQL_DB_URL` and `naksha.test.psql.db.url` unset: this test must use two distinct databases.

### Cron integration

Run `naksha.psql.PgCronIntegrationTest` separately with `NAKSHA_TEST_CRON_CONTROL_URL` set to the JDBC URL of the designated cron control database on a dedicated test cluster. The cluster must preload `pg_cron`, allow the test role to create databases, install `dblink` and schedule jobs, and allow the job workers to connect. Leave `NAKSHA_TEST_PSQL_DB_URL`, `naksha.test.psql.db.url` and the maintenance-job opt-out unset. This suite creates its own databases and runs real workers, including actual partition repair in another database over dblink; do not use a shared service cluster for it.

Run `naksha.psql.PgCronRestrictedIntegrationTest` on a **separate fresh fixture**, with `NAKSHA_TEST_CRON_RESTRICTED_CONTROL_URL` set to its superuser JDBC control URL. The control database must not contain `naksha~admin` or `naksha~cron`. This test creates distinct target-admin roles and a non-superuser maintenance role, revokes public access to `cron.schedule_in_database` and `cron.alter_job`, and installs small maintenance probes in the control database and two targets. It verifies real dblink workers (including when target and control databases are the same but their roles differ), default `prefer` TLS policy, job collision/routing rejection, inactive-job repair, concurrent retries without metadata churn, private mappings owned by the maintenance role but authenticated as each target admin, password rotation, database renames and target cleanup. Its server-side TCP authentication must request a password (SCRAM or MD5), including connections from the database server itself. Set only the matching URL variable when running each suite; all created test databases, roles and ACL changes remain for inspection on these disposable fixtures.

## Benchmarks

Run benchmarks separately from test and build jobs. Select the corresponding class with `:here-naksha-lib-psql:jvmTest --tests 'naksha.psql.<class>' --rerun`.

| Test | Setup |
| --- | --- |
| `TupleCodecCpuTest` | `NAKSHA_TEST_CODEC_CPU=true`; no database needed. |
| `PgMutationThroughputTest` | Set both `NAKSHA_TEST_THROUGHPUT_DB_URL` and `NAKSHA_TEST_PSQL_DB_URL` to a fresh disposable database. |
| `PgMutationPlanProfileTest` | Use the same two URL variables for a separate fresh database, and set `NAKSHA_TEST_MUTATION_PROFILE_DIR` to a private output directory. |

For CPU profiling, `NAKSHA_TEST_CPU_PROFILE_DIR` enables JFR output in a private directory. Keep credentials, recordings, and captured database plans out of Git and shared logs. `NAKSHA_SUPPRESS_PERF_TEST=true` disables only tests explicitly marked with that switch.

## Synthetic JBON2 global book tests

`JbSyntheticFeatureTest` generates road segments, lane groups, and places in memory through `RandomFeatures.seeded(seed)`. It uses different fixed seeds for training and held-out features. The test checks that encoding uses the trained book, that features round-trip correctly, and that the decoder can seek to the feature ID. It needs no external data, credentials, or database.

When training in code, pass a `JbBookBuilderConfig` to each `JbBookBuilder`. Share the same configuration object across sampling workers: `JbBookBuilder.merge` rejects distinct instances even when their settings are equal. Builders created without an explicit configuration share the default instance.

## Inspect stored feature rows

For ad hoc inspection on a database with admin SQL version `3.0.0-beta.56` or later, pass a typed collection row, not just its `feature` column:

```sql
SELECT "naksha~admin".naksha_feature(t.*)
FROM my_catalog.my_collection AS t
LIMIT 10;
```

`naksha_feature(t)` is equivalent. The helper uses the row's collection layout and stored `gbfn` and returns `jsonb`, including column-backed fields and GeoJSON geometry. It runs with the caller's permissions, so the caller also needs access to the relevant collection metadata and any referenced book. It does read lookups per row and is not intended for bulk scans. Large integers are exact PostgreSQL JSON numbers on PLV8 with lossless JSON number support (verified with PLV8 3.2.5); JavaScript clients that parse the output using ordinary `JSON.parse` can still round them. `PgGlobalBookTest` covers the installed whole-row helper.

New PostgreSQL feature columns use `STORAGE EXTERNAL` (out-of-line storage is allowed, but PostgreSQL does not compress the payload). For other binary members, set `Member.storageCompression` to `true` for PostgreSQL `EXTENDED` or `false` for `EXTERNAL`; omit it to keep the member type's existing default. These settings are part of the create-only collection layout. Write sessions default to client GZIP level 9 from 128 bytes, with raw fallback when GZIP would not save space; `SessionOptions.withJbonGzipPolicy(...)` can select an alternate cutoff and level.

`PgRetainWriteTest` exercises all three retain modes on matching and mismatched values, checks optional binary storage and verified write ordering/rollback for large requests. Use `NAKSHA_TEST_RETAIN_DB_URL` and `NAKSHA_TEST_PSQL_DB_URL` pointing to the same fresh, disposable PostgreSQL database. The owning session performs preparation, member processors and all SQL. The JVM writer passes windows of up to 512 prepared payloads to `Platform.runParallelAdaptive`. It encodes eight samples exactly once, then estimates balanced 25 ms chunks from their median duration. When only one chunk is needed, the caller finishes serially. `Platform.maxParallelWorkers` caps the adaptive participants including the caller, and background workers share a process-wide budget. The caller must not share mutable backing maps/lists between features or mutate the inputs during a parallel write; use `SessionOptions.parallel=false` for shared graphs. There is no preflight alias scan. JBON2 walks raw backing entries, not overridden proxy views. Metadata writes, unknown book types and JS stay serial. The separate `runParallel` method submits one task per entry on JVM. JDK 27+ selects virtual workers; JS runs both methods sequentially.
