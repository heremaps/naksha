# lib-hub
JVM library with the NakshaHub implementation. `NakshaHub` implements `INaksha` and provides access to the Naksha admin database (collections, storages, spaces, event-handler configurations) and to space storages. It also builds the event pipelines that process requests.

## Dependencies
- `api`: `lib-core`, `lib-base`, `lib-psql`, `lib-handlers`, `lib-ext-manager`.
- Used by `app-service`.
- JVM target 23 (see `gradle.properties`).

## Key types
Source is in `src/jvmMain/java/com/here/naksha/lib/hub`.
- `NakshaHub`, `NakshaHubFactory`: create and operate the hub.
- `NakshaHubConfig`: service configuration. Defaults are in `src/jvmMain/resources/config/default-config.json`; see the root [README](../README.md#service-configuration) for how configuration files are located.
- `storages`: `NHAdminStorage` (reader and writer) for collections and features in the admin database, and `NHSpaceStorage` (reader and writer) for space data.
- `EventPipelineFactory`, `NakshaEventPipelineFactory`: assemble the pipeline of handlers for a request, including handlers loaded by `lib-ext-manager`.
- `NakshaHubAdminStorageIdentifiers`, `ExtensionConfigParams`, `util/ConfigUtil`: identifiers and configuration helpers.

## Build and test
```bash
./gradlew :here-naksha-lib-hub:jvmTest
```
Tests need PostgreSQL; follow the [test setup](../README.md#testing).
