# storage-http
JVM library with `HttpStorage`, a Naksha storage (`AbstractStorage<NakshaStorage>`) that forwards requests to a remote service over HTTP.

## Dependencies
- `api`: `lib-base`, `lib-core`, `common-http`.
- `implementation`: `lib-circuit-breaker`.
- Used by `lib-handlers` and `app-service`.

## Key types
Source is in `src/jvmMain/java/com/here/naksha/storage/http`.
- `HttpStorage`: the storage. It reads its settings from `HttpStorageProperties` of the `NakshaStorage` configuration.
- `HttpStorageReadSession` and `HttpStorageWriteSession`: sessions, which delegate to a `RequestSender`.
- `connector/ConnectorInterfaceReadExecute` and `ConnectorInterfaceWriteExecute`: requests in the Data-Hub connector style. `ffw/FfwInterfaceReadExecute`: the other supported read interface. `HttpInterface` is the common interface behind them.
- `cache`: `RequestSenderCache` and `CircuitBreakerCache`.

Failure handling is described in the [HTTP storage circuit breaker](../docs/HTTP_STORAGE_CIRCUIT_BREAKER.md) guide.

## Build and test
```bash
./gradlew :here-naksha-storage-http:jvmTest
```
Tests that call external services run only with `runConnectorIntegrationTests=true` and external fixtures; see the root [README](../README.md#test-environment-variables).
