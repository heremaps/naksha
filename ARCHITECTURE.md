# Architecture
This document grants an overview of the modules of the project and the basic architecture.

## Basic layout
The project persists out of modules. The convention is: `{domain}-{department}-{type}-{module}`, for example `here-naksha-lib-core`. Some modules (`common-http`, `cli`) do not use a listed type.

The **domain** is the TLD (top level domain) of the organisation that contributes a module, and normally the one that maintains it. The TLD is written in reverse order notation. For example `here.com` becomes `com.here`. If the domain ends with `.com` this can be left away, therefore `com.here` is shortened to `here`.

The **department** is an arbitrary separation within the organisation, like `naksha` is the Naksha team within the [HERE](https://here.com) organisation.

The **type** is the module type, currently the following types are allowed:
- **app**: For applications that can be run at the console (CLI aka command-line-interface) or desktop.
- **service**: For services installed for example into [systemd](https://en.wikipedia.org/wiki/Systemd) that provide APIs.
- **lib**: For libraries.
- **handler**: For handlers used in the Naksha services.
- **storage**: For storage implementations.
- **data**: For data import/export implementations. None exist in v3 yet.

## Module map (v3)
Modules are the ones included in `settings.gradle.kts`. Dependencies are the project dependencies in each module's `build.gradle.kts`. Every module has a README with details where one exists.

```text
lib-base  <-  lib-auth, lib-diff, lib-psql, lib-mm-util, lib-circuit-breaker
lib-base  <-  lib-core  <-  lib-ext-manager, lib-view
lib-core + lib-view + storage-http (+ lib-auth, lib-circuit-breaker)  <-  lib-handlers
lib-core + lib-psql + lib-handlers + lib-ext-manager  <-  lib-hub
lib-core + lib-psql + lib-handlers + lib-diff  <-  handler-activitylog
lib-base + lib-core + common-http (+ lib-circuit-breaker)  <-  storage-http
app-service  ->  lib-core, lib-psql, storage-http, lib-hub, common-http, lib-diff, handler-activitylog, lib-mm-util (+ lib-auth)
cli  ->  lib-base, lib-psql, lib-core
```

## Applications and Services
- [app-service](here-naksha-app-service): The Naksha-Hub service that offers a REST API (OpenAPI document: `src/jvmMain/resources/swagger/openapi.yaml`). Build with `./gradlew :here-naksha-app-service:shadowJar`. It can install the PLV8 storage into PostgreSQL databases and uses the PSQL storage to access them. See the [README](README.md#build-and-run).
- [cli](here-naksha-cli): The Naksha command-line tool. See its [README](here-naksha-cli/README.md).

## Handlers
- [handler-activitylog](here-naksha-handler-activitylog/README.md): The activity-log handler, which provides downward compatibility with the Data-Hub activity log. It returns Naksha history in the older format, including JSON patches, using [lib-diff](here-naksha-lib-diff).
- Default handlers (`DefaultStorageHandler`, `DefaultViewHandler`, `AuthorizationEventHandler`, `TagFilterHandler`, `SourceIdHandler`) live in [lib-handlers](here-naksha-lib-handlers/README.md), not in separate handler modules.

## Storages
- [lib-psql](here-naksha-lib-psql): The PostgreSQL storage implementation (see Libraries).
- [storage-http](here-naksha-storage-http/README.md): A JVM library that implements a remote storage accessed via HTTP.

## Libraries
- [lib-base](here-naksha-lib-base/README.md): A multi-platform framework written in Kotlin (JVM and JS) that provides the type-agnostic in-memory data model with runtime proxies and JSON serialization. It also contains the packages `naksha.model` (shared data model and core APIs such as `IStorage` and `ISession`), `naksha.geo` (GeoJSON proxies) and `naksha.jbon` (JBON2 binary encoding). Older documentation referred to these as the modules `lib-model`, `lib-geo` and `lib-jbon`; they are not separate modules in v3.
- [lib-core](here-naksha-lib-core/README.md): A JVM-only Java library with the event pipeline, handler interfaces and server-side models, on top of lib-base.
- [lib-psql](here-naksha-lib-psql): A multi-platform library that implements the lib-base storage API using PostgreSQL. It works via JDBC and inside the database when the [PLV8 JavaScript Extension](https://plv8.github.io/) is installed.
- [lib-auth](here-naksha-lib-auth/README.md): A multi-platform library that matches user rights against required access rights.
- [lib-diff](here-naksha-lib-diff/README.md): A multi-platform library that calculates differences between objects, applies patches and renders JSON patches.
- [lib-hub](here-naksha-lib-hub/README.md): The NakshaHub implementation: admin and space storages, configuration and event pipelines.
- [lib-handlers](here-naksha-lib-handlers/README.md): Default event handlers and their base class.
- [lib-ext-manager](here-naksha-lib-ext-manager/README.md): Loads extensions into isolated class loaders.
- [lib-view](here-naksha-lib-view): A JVM library that combines multiple collections into a logical collection (a view).
- [lib-mm-util](here-naksha-lib-mm-util/README.md): Tools for handling common Map Object Model namespaces such as delta and meta.
- [lib-circuit-breaker](here-naksha-lib-circuit-breaker): A JVM circuit-breaker library used by storage-http and lib-handlers. See the [circuit breaker guide](docs/HTTP_STORAGE_CIRCUIT_BREAKER.md).
- [common-http](here-naksha-common-http): Shared HTTP code used by app-service and storage-http.

