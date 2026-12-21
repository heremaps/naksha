# lib-diff
Multi-platform (JVM and JS) library that calculates the difference between two JSON-like object trees, applies a difference as a patch, and renders a difference as a JSON patch.

## Dependencies
- `api`: `here-naksha-lib-base`.
- Used by `handler-activitylog` and `app-service`.

## Key types
Source is in `src/commonMain/kotlin/naksha/diff`.
- `DifferenceCalculator.calculateDifference(...)`: compares two objects and returns a `Difference`. `DifferenceFilter` and `DiffContext` control what is compared.
- `Difference` with the implementations `MapDiff`, `ListDiff` and `PrimitiveDiff`. Changes are `InsertOp`, `UpdateOp` and `RemoveOp`.
- `Patcher.patch(toBePatched, diff)`: applies a `Difference` to an object. The KDoc on the method has an example.
- `jsonpatch.JsonPatchFactory.jsonPatch(difference)`: renders a `Difference` as a JSON patch string (`JsonPatchAdd`, `JsonPatchRemove`, `JsonPatchReplace`).

## Build and test
```bash
./gradlew :here-naksha-lib-diff:jvmTest
./gradlew :here-naksha-lib-diff:jsNodeTest
```
No database is required.
