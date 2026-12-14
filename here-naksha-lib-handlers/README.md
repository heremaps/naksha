# lib-handlers
JVM library with the default Naksha event handlers and the base class for writing new ones. Handlers are the steps of an event pipeline (`EventPipeline` in `lib-core`).

## Dependencies
- `api`: `lib-core`, `lib-base`, `lib-view`, `storage-http`.
- `implementation`: `lib-auth`, `lib-circuit-breaker`.
- Used by `lib-hub` and `handler-activitylog`.
- JVM target 17 (see `gradle.properties`).

## Key types
Source is in `src/jvmMain/java/com/here/naksha/lib/handlers`.
- `AbstractEventHandler`: base class for handlers.
- `DefaultStorageHandler`: executes requests against a storage (with `DefaultStorageHandlerProperties`).
- `DefaultViewHandler`: combines several layers into a view using `lib-view` (with `DefaultViewHandlerProperties`).
- `AuthorizationEventHandler`: checks access rights using `lib-auth`.
- `TagFilterHandler`, `SourceIdHandler`: filter by tags and set the source ID.
- `internal`: handlers for admin data (`IntHandlerForSpaces`, `IntHandlerForStorageConfigs`, `IntHandlerForEventHandlerConfigs`, `IntHandlerForExtensions`, `IntHandlerForSubscriptions`, `IntHandlerForConfigs`, `AdminFeatureEventHandler`) with their validation helpers.
- `val`: handlers used for validation and testing (`EchoHandler`, `EndorsementHandler`, `MockValidationHandler`, `MockContextLoaderHandler`).

## Adding a handler
Extend `AbstractEventHandler` (constructor takes an `INaksha`), choose per request via `processingStrategyFor(IEvent)` whether to process it or send it upstream unchanged, and implement `process(IEvent)`. `SourceIdHandler` is a small example. Handlers that need configuration use a properties class extending `NakshaProperties` (see `TagFilterHandlerProperties`). How a handler is registered in the admin database was not verified for this README.

## Build and test
```bash
./gradlew :here-naksha-lib-handlers:jvmTest
```
Tests need PostgreSQL; follow the [test setup](../README.md#testing).
