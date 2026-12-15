# lib-auth
Multi-platform (JVM and JS) library for authorization checks. It compares what a request is allowed to do (the user's rights) with what a service requires (the access rights).

## Dependencies
- `implementation`: `here-naksha-lib-base`.
- Used by `lib-handlers` (`AuthorizationEventHandler`) and `app-service`.

## Key types
Source is in `src/commonMain/kotlin/naksha/auth`.
- `AccessRightsMatrix`: built by the service for a request. It lists, per service name (default `naksha`, see `NAKSHA_SERVICE_NAME`), the actions and resource attributes that access requires. Use `useNaksha()` or `useService(name)`.
- `UserRightsMatrix`: the rights a user holds, in the same per-service shape. `matches(accessRightsMatrix)` decides whether access is granted.
- `action`: action definitions per resource type (`FeaturesActions`, `CollectionsActions`, `SpacesActions`, `StoragesActions`, `EventHandlersActions`) and `ActionsByName`.
- `attribute`: resource attributes that rights can constrain (`FeatureAttributes`, `CollectionAttributes`, `SpaceAttributes`, `StorageAttributes`, `EventHandlerAttributes`, ...).
- `check`: attribute checks (`EqualsCheck`, `StartsWithCheck`, `EndsWithCheck`, `UndefinedCheck`, `ComposedCheck`) and `CheckCompiler`, which builds them from rights definitions.

The matrices are `MapProxy` types and are `@JsExport`ed, so the same logic can run in JavaScript.

## Build and test
```bash
./gradlew :here-naksha-lib-auth:jvmTest
./gradlew :here-naksha-lib-auth:jsNodeTest
```
No database is required.
