# handler-activitylog
JVM event handler that provides backward compatibility with the Data-Hub activity log: it returns Naksha history in the older activity-log format, including the JSON patch (`diff`) and the `original` object.

## Dependencies
- `api`: `lib-core`, `lib-psql`, `lib-handlers`, `lib-diff`.
- Used by `app-service`.

## Key types
Source is in `src/jvmMain`.
- `ActivityLogHandler` (extends `AbstractEventHandler` from `lib-handlers`): the handler class. Its public API is the constructor and the `AbstractEventHandler` methods.
- `ActivityLogHandlerProperties`: handler configuration.
- `ActivityLogRequestTranslationUtil`: translates activity-log requests into Naksha requests.
- `ActivityLogEnhancer`, `ActivityLogComparator`: add the activity-log fields to features and order results.
- `ReversePatch`, `ReversePatchUtil`: restore previous states from history using `lib-diff`.
- `NakshaActivityLog` and `Original` (Kotlin): the activity-log data stored in feature properties.

## Build and test
```bash
./gradlew :here-naksha-handler-activitylog:jvmTest
```
See the root [README](../README.md#testing) for the shared test environment.
