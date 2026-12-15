# lib-core
JVM-only Java library that adds server-side code on top of [lib-base](../here-naksha-lib-base/README.md): the event-pipeline framework, the older storage interfaces and the POJO models used by the Hub, handlers and storages.

## Dependencies
- `api`: `here-naksha-lib-base`.
- Used (directly or transitively) by `lib-hub`, `lib-handlers`, `lib-view`, `lib-ext-manager`, `storage-http`, `handler-activitylog`, `cli` and `app-service`.

## Contents
Source is in `src/jvmMain/java`.

| Package | Contents |
| --- | --- |
| `com.here.naksha.lib.core` | `INaksha` (access to the Naksha instance), `IEventHandler`, `IExtendedEventHandler`, `EventPipeline`, `EndPipelineHandler`, `IExtensionInit`, `NakshaCoreContext`, request-limit manager, `lambdas` (functional interfaces). |
| `com.here.naksha.lib.core.storage` | Transaction and result-set interfaces (`IReadTransaction`, `IMasterTransaction`, `IFeatureReader`, `IFeatureWriter`, `IResultSet`). |
| `com.here.naksha.lib.core.models` | Event, feature, GeoJSON, payload, indexing and transaction models. |
| `com.here.naksha.lib.core.view` | View-related types. |
| `naksha.model`, `naksha.geo` (Java) | Response and statistics types, `XyzFeatureCollection`, `XyzProperties`. These share package names with `lib-base` classes; do not confuse the two. |

## Known pitfalls
- Many files in `naksha.model` and `naksha.geo` have the extension `.javabak`. They are disabled and not compiled. Types with a `BAK` suffix (`IStorageBAK`, `ISessionBAK`) and `NakshaContextOld` are legacy. New code should use `naksha.model.IStorage`, `ISession` and `NakshaContext` from `lib-base`.
- Do not add new multi-platform code here. It is JVM only; put shared model code in `lib-base`.

## Build and test
```bash
./gradlew :here-naksha-lib-core:jvmTest
```
Root [README](../README.md#testing) describes the test environment.
