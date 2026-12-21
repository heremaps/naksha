# lib-ext-manager
JVM library that loads Naksha extensions (custom handlers and other plugins packaged as JARs) into isolated class loaders.

## Dependencies
- `api`: `here-naksha-lib-core`.
- Used by `lib-hub`.

## Key types
Source is in `src/jvmMain/java/com/here/naksha/lib/extmanager`.
- `IExtensionManager`: `getClassLoader(extensionId)` returns the isolated class loader for an extension.
- `ExtensionManager`: implementation. It is created with an `INaksha` instance, keeps loaded extensions in `ExtensionCache`, and refreshes them in a background thread (`ScheduledTask`).
- `helpers`: `FileClientFactory` and `FileClient` implementations (including `AmazonS3Helper`) fetch extension files; `ClassLoaderHelper` builds the class loaders.

`lib-hub` wires the manager in; see `ExtensionConfigParams` there. The extension configuration format was not verified for this README.

## Build and test
```bash
./gradlew :here-naksha-lib-ext-manager:jvmTest
```
See the root [README](../README.md#testing) for the shared test environment.
