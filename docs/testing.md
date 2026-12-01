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

Run `naksha.psql.PgCronRestrictedIntegrationTest` on a **separate fresh fixture**, with `NAKSHA_TEST_CRON_RESTRICTED_CONTROL_URL` set to its superuser JDBC control URL. The control database must not contain `naksha~admin` or `naksha~cron`. This test creates a login role without superuser privileges (with `pg_read_all_settings` for cluster discovery), revokes public access to `cron.schedule_in_database` and `cron.alter_job`, and installs small maintenance probes in the control database and two targets. It verifies real direct/dblink workers, default `prefer` TLS policy, job collision/routing rejection, inactive-job repair, concurrent retries without metadata churn, private mapping permissions, password rotation, database renames and target cleanup. Its server-side TCP authentication must request a password (SCRAM or MD5), including connections from the database server itself. Set only the matching URL variable when running each suite; all created test databases, roles and ACL changes remain for inspection on these disposable fixtures.

## Benchmarks

Run benchmarks separately from test and build jobs. Select the corresponding class with `:here-naksha-lib-psql:jvmTest --tests 'naksha.psql.<class>' --rerun`.

| Test | Setup |
| --- | --- |
| `TupleCodecCpuTest` | `NAKSHA_TEST_CODEC_CPU=true`; no database needed. |
| `PgMutationThroughputTest` | Set both `NAKSHA_TEST_THROUGHPUT_DB_URL` and `NAKSHA_TEST_PSQL_DB_URL` to a fresh disposable database. |
| `PgMutationPlanProfileTest` | Use the same two URL variables for a separate fresh database, and set `NAKSHA_TEST_MUTATION_PROFILE_DIR` to a private output directory. |

For CPU profiling, `NAKSHA_TEST_CPU_PROFILE_DIR` enables JFR output in a private directory. Keep credentials, recordings, and captured database plans out of Git and shared logs. `NAKSHA_SUPPRESS_PERF_TEST=true` disables only tests explicitly marked with that switch.

### JBON2 codec comparison and soak

Benchmarks and soak tests using externally supplied JBON fixtures are marked `@JbonBucketFixtures`. Set `NAKSHA_JBON_BUCKET_TESTS=true` in addition to the per-suite variables below. These tests read local files; they do not download data or read S3 credentials. Synthetic codec, retention, and parallelism regressions do not use this flag.

For ad hoc inspection on a database with admin SQL version `3.0.0-beta.56` or later, pass a typed collection row, not just its `feature` column:

```sql
SELECT "naksha~admin".naksha_feature(t.*)
FROM my_catalog.my_collection AS t
LIMIT 10;
```

`naksha_feature(t)` is equivalent. The helper uses the row's collection layout and stored `gbfn` and returns `jsonb`, including column-backed fields and GeoJSON geometry. It runs with the caller's permissions, so the caller also needs access to the relevant collection metadata and any referenced book. It does read lookups per row and is not intended for bulk scans. Large integers are exact PostgreSQL JSON numbers on PLV8 with lossless JSON number support (verified with PLV8 3.2.5); JavaScript clients that parse the output using ordinary `JSON.parse` can still round them. `PgGlobalBookTest` covers the installed whole-row helper.

New PostgreSQL feature columns use `STORAGE EXTERNAL` (out-of-line storage is allowed, but PostgreSQL does not compress the payload). For other binary members, set `Member.storageCompression` to `true` for PostgreSQL `EXTENDED` or `false` for `EXTERNAL`; omit it to keep the member type's existing default. These settings are part of the create-only collection layout. Write sessions default to client GZIP level 9 from 128 bytes, with raw fallback when GZIP would not save space; `SessionOptions.withJbonGzipPolicy(...)` can select an alternate cutoff and level.

`PgRetainWriteTest` exercises all three retain modes on matching and mismatched values, checks optional binary storage and verified write ordering/rollback for large requests. Use `NAKSHA_TEST_RETAIN_DB_URL` and `NAKSHA_TEST_PSQL_DB_URL` pointing to the same fresh, disposable PostgreSQL database. The owning session performs preparation, member processors and all SQL. The JVM writer passes windows of up to 512 prepared payloads to `Platform.runParallelAdaptive`. It encodes eight samples exactly once, then estimates balanced 25 ms chunks from their median duration. When only one chunk is needed, the caller finishes serially. `Platform.maxParallelWorkers` caps the adaptive participants including the caller, and background workers share a process-wide budget. The caller must not share mutable backing maps/lists between features or mutate the inputs during a parallel write; use `SessionOptions.parallel=false` for shared graphs. There is no preflight alias scan. JBON2 walks raw backing entries, not overridden proxy views. Metadata writes, unknown book types and JS stay serial. The separate `runParallel` method submits one task per entry on JVM. JDK 27+ selects virtual workers; JS runs both methods sequentially.

`PgWriterEncodingBenchmarkTest` compares the actual public writer with `parallel` false and true, in alternating order on fresh collections. Set `NAKSHA_TEST_WRITER_ENCODING_DB_URL`, `NAKSHA_TEST_PSQL_DB_URL` and `NAKSHA_JBON_INGEST_DIR` to a disposable database and private disjoint fixtures (at least 128 held-out rows each). This measures request execution and commit including tuple generation, not prepared insert time. A process-wide nonblocking worker budget prevents each concurrent writer from starting an additional encoder when the workers are occupied.

Prepare disjoint `train.jsonl` and `holdout.jsonl` files with one feature Object per line in a private local directory. Neither suite prints feature contents. `JbonLz4SampleTest` needs `NAKSHA_JBON_SAMPLE_DIR` and a disposable `NAKSHA_TEST_PSQL_DB_URL`; its separate temporary tables measure the stored PostgreSQL LZ4 baseline versus raw JBON2, book-backed JBON2, and GZIP-wrapped JBON2. Include some features large enough to trigger actual LZ4 compression under the target TOAST settings.

`JbonCodecSoakTest` needs `NAKSHA_JBON_SAMPLE_DIR` and `NAKSHA_JBON_SOAK_SECONDS`. It runs a single worker without database writes, repeatedly exercises the holdout features, and reports aggregate timing and heap observations. Test a short duration first.

`PgJbonIngestBenchmark` compares the regular Naksha PostgreSQL `UNNEST` writer with and without a collection default global book. Set `NAKSHA_JBON_INGEST_DIR` to a private directory with one fixture subdirectory per dataset, each containing disjoint `train.jsonl` and `holdout.jsonl` files with unique holdout IDs. The benchmark defaults to at most 512 features per file; `NAKSHA_JBON_INGEST_ROW_LIMIT` can select up to 4,096, and each file is limited to 32 MiB. The default is 64 features per committed batch; `NAKSHA_JBON_INGEST_BATCH_SIZE` can select 1–4,096. The benchmark reports the largest summed JBON2 payload bytes of any batch as a lower bound on data held for insertion, not as a heap or wire measurement. Set `NAKSHA_TEST_JBON_INGEST_DB_URL` and `NAKSHA_TEST_PSQL_DB_URL` to the same **fresh, disposable PostgreSQL database** and set `NAKSHA_TEST_MAINTENANCE_JOBS=false`. The benchmark creates persistent collections and never clears schemas; discard the test database afterward.

Optional: set `NAKSHA_JBON_BENCHMARK_GZIP=true` to compare JVM GZIP levels 1, 3, 6, and 9 against the same book-backed payloads after the ingest/read measurements. This keeps the production compression threshold and raw fallback, verifies round trips, and reports compression-only time and resulting payload bytes without changing the configured write path. A separate level-6 buffer comparison verifies that the output bytes stay identical.

Optional: set `NAKSHA_JBON_BENCHMARK_PREFIXES=true` to train the global book on colon-delimited prefixes as well as exact strings. Compare with the default on identical training and holdout files; prefix training remains off by default.

When training in code, pass a `JbBookBuilderConfig` to each `JbBookBuilder`. Share the same configuration object across sampling workers: `JbBookBuilder.merge` rejects distinct instances even when their settings are equal. Builders created without an explicit configuration share the default instance.

Optional: set `NAKSHA_JBON_BENCHMARK_STRUCTURES=true` to train on small repeated objects and arrays as well. This is off by default and excludes the feature's geometry subtree from structured training. `NAKSHA_JBON_BENCHMARK_STRUCTURE_SLOTS` sets the structured slot budget (default 128, zero disables it), limited only by the total book size. Compare write throughput and stored holdout payload bytes with the same total book slot limit; the benchmark also reports the standalone encoded book size and the WAL used to publish it.

Set `NAKSHA_JBON_BENCHMARK_MATCH_STRUCTURES=false` to use the same trained book but skip object/array matching when encoding. This models `JbEncoding.enableStructuredReferences=false` for an offline encode, or `SessionOptions.withStructuredReferences(false)` for a database write session. It does not disable string references or alter how previously stored tuples are read.

For physical size comparisons, use `NAKSHA_JBON_BENCHMARK_GZIP_MIN_BYTES` and `NAKSHA_JBON_BENCHMARK_GZIP_LEVEL` to select the per-feature policy (defaults 1,000 and 6). The production counterparts are `JbEncoding.gzipPolicy` and `SessionOptions.withJbonGzipPolicy(...)`. `NAKSHA_JBON_BENCHMARK_GEO_LZ4=true` changes only the disposable fixture tables to PostgreSQL `EXTENDED`/LZ4 storage for TWKB. It reports the compressed value count and geometry column bytes separately; it never wraps TWKB in GZIP or changes production `geo` storage.

`NAKSHA_JBON_BENCHMARK_FEATURE_LZ4=true` instead disables GZIP and sends raw JBON2 to PostgreSQL, where the disposable `feature` column uses `EXTENDED`/LZ4. It reports actual compressed-row counts and compressed value bytes, retaining raw payload sizes for rows PostgreSQL did not compress. In this variant LZ4 work happens during insertion. This is independent of the geometry option and does not add an LZ4 wrapper to the JBON2 wire format.

For a **client-side** compression comparison, set `NAKSHA_JBON_BENCHMARK_EXTERNAL_BYTEA=true` for a GZIP control or `NAKSHA_JBON_BENCHMARK_CLIENT_LZ4=fast`/`hc` for benchmark-only LZ4 frames. All fixture `bytea` columns then use `STORAGE EXTERNAL`, and the benchmark checks that PostgreSQL did not compress any values. The client LZ4 variants use independent 64 KiB blocks, a content size and checksum, and keep raw bytes below 128 bytes or if the frame would not shrink the value. Readback unwraps LZ4 only inside the benchmark; this is not production wire support. `payloadBytes` counts feature bytes passed to the driver, not SQL protocol overhead. Optional `NAKSHA_JBON_BENCHMARK_BACKEND_CPU=true` reads the writer backend's `/proc` CPU ticks on a disposable Linux PostgreSQL superuser connection; it excludes background workers and is coarse for tiny batches.

`JbonOfflineEncodeBenchmark` isolates CPU scaling without PostgreSQL or an upload. Point `NAKSHA_JBON_OFFLINE_DIR` at the same disjoint fixture layout and run `./gradlew :here-naksha-lib-psql:jvmTest --tests naksha.psql.JbonOfflineEncodeBenchmark --rerun --console=plain` after the compilation gates. It measures ordered tuples and separate TWKB payloads with 0, 1, 2, 4 and 8 encoding workers, using the same book with matching on and off. `NAKSHA_JBON_OFFLINE_STRUCTURE_SLOTS` sets the structured slot budget (default 128, zero disables it), limited by the total book size. `NAKSHA_JBON_OFFLINE_SECONDS` is the minimum active duration per repetition (1–15; default 2). The benchmark reports output bytes, but does not define an archive format or measure upload throughput.

`JbonLayerSizingTest` measures held-out raw JBON2, the current GZIP policy and denser GZIP trials. Set `NAKSHA_JBON_LAYER_FIXTURES` to a private fixture root with three-digit dataset directories containing `train.jsonl` and `holdout.jsonl`. Set `NAKSHA_JBON_LAYER_EXTENDED_PROFILES=true` to also try a 4,096-slot string-only book and a 512-slot book capped at 16 structured entries, or set `NAKSHA_JBON_LAYER_DEFAULT_PROFILE=true` to add the current unmodified `JbBookBuilder` defaults. When tuning, prefer a third source-separated split: size the same trained book on tuning data to choose a profile, then report that profile on the final holdout. The test reports compact JSON, JBON2, TWKB, stored hashed-ID text, fixed-column bytes and the standalone book separately. Missing samples should be labeled as unmeasured; these logical byte totals do not include heap/TOAST/index allocation, historical version growth, or downstream import overhead. No database or S3 is used.

`JbonLayerLz4Test` uses the same holdouts to measure actual PostgreSQL LZ4 for compact JSON in a session-local `bytea` table. Set `NAKSHA_JBON_LAYER_LZ4_URL` and `NAKSHA_TEST_PSQL_DB_URL` to the same disposable database. This comparator reports value bytes and actual LZ4 row counts, not a historical JSONB deployment or physical production relation size.

`PgJbonHistoryFootprintTest` writes one head and two successive versions through `PgWriter`, including implicit indexes and a spatial GiST. Set `NAKSHA_JBON_HISTORY_DB_URL` and `NAKSHA_TEST_PSQL_DB_URL` to the same fresh, disposable database and point `NAKSHA_JBON_LAYER_FIXTURES` at a small fixture root. It reports head versus archived payload bytes and allocated relation/index space after each commit phase. The measured updates change a small field; the allocation includes dead space and is not a forecast of the real change mix, retention policy, or vacuum behavior.

Optional: set `NAKSHA_JBON_INGEST_WORKERS=0` for a pre-parsed serial baseline, or 1–8 to use workers with a single transaction-owning writer. Set `NAKSHA_JBON_INGEST_PREFETCH_BATCHES=1` to parallelize only within a batch, or use the default of 2 to overlap encoding and commits. The default 16 MiB source JSON budget can be set to 1–32 with `NAKSHA_JBON_INGEST_PREFETCH_MIB`; it is not a heap cap. Compare `JBON pipeline` rates for elapsed encode-and-commit throughput. `tupleNs` is summed worker elapsed time in parallel mode, not the elapsed time of the pipeline. JSON parsing and full readback are outside this timer. This is a benchmark, not automatic `PgWriter` concurrency.

Run `./gradlew :here-naksha-lib-psql:jvmTest --tests naksha.psql.PgJbonIngestBenchmark --rerun --console=plain` after the compilation gates. It times tuple generation, insertion of the prepared tuples through `rows_insert`, and commit separately; JSON parsing, collection setup and book training/publication are outside those timings. Features per second are computed from the sum of the timed batches for tuple generation, insert only, and insert plus commit. Insertion includes the production bind step, which converts the tuple's spatial member to TWKB. The benchmark verifies that the dedicated `geo` column holds decodable TWKB and reports its size separately from the JBON2 `feature` payload, including a separate count of local-book suffix bytes. Both read passes load rows from PostgreSQL and fully decode them; the first uses a fresh Naksha storage instance, not a cold PostgreSQL buffer cache. The test also reports allocated table/TOAST/index bytes and WAL insertion-LSN deltas. WAL is instance-wide and can include background activity; use an otherwise idle PostgreSQL container. This is a bounded single-writer comparison, not a PostgreSQL LZ4 baseline or a downstream capacity test.
