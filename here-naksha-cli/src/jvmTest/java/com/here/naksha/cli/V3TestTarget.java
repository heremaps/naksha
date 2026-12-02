package com.here.naksha.cli;

import naksha.base.Platform;
import naksha.model.IReadSession;
import naksha.model.IStorage;
import naksha.model.IStreamSession;
import naksha.model.Naksha;
import naksha.model.NakshaContext;
import naksha.model.SessionOptions;
import naksha.model.objects.NakshaCatalog;
import naksha.model.objects.NakshaFeature;
import naksha.model.objects.NakshaStorage;
import naksha.model.request.ReadFeatures;
import naksha.model.request.Response;
import naksha.model.request.SuccessResponse;
import naksha.model.request.Write;
import naksha.model.request.WriteRequest;
import naksha.psql.PgConfig;
import naksha.psql.PgInstanceConfig;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

public final class V3TestTarget {
    public final @NotNull String catalog = "e2e-" + UUID.randomUUID();
    private final IStorage storage;
    private final SessionOptions options = SessionOptions.from(NakshaContext.currentContext());

    public V3TestTarget() {
        storage = Naksha.useStorage(NakshaStorage.fromJSON("{\"id\":\"" + Platform.getTestStorageId() + "\",\"className\":\"naksha.psql.PsqlTestStorage\"}"));
        storage.useWriteSession(options, session -> {
            Response response = session.execute(new WriteRequest().add(new Write().createMap(new NakshaCatalog().withId(catalog))));
            assertInstanceOf(SuccessResponse.class, response, () -> Platform.toJSON(response));
            session.commit();
            return null;
        });
    }

    public @NotNull String configAnswers() {
        PgInstanceConfig master = Platform.javaProxy(storage.getConfig().platformObject(), PgConfig.class).getMaster();
        return String.join("\n", Platform.getTestStorageId(), master.getHost(), String.valueOf(master.getPort()),
                master.getDb(), master.getUser(), master.getPassword()) + "\n";
    }

    public @NotNull IStreamSession streamSession() {
        return storage.newStreamSession(options);
    }

    public @NotNull Map<String, NakshaFeature> read(@NotNull String collection) {
        return read(collection, false);
    }

    public @NotNull Map<String, NakshaFeature> read(@NotNull String collection, boolean deleted) {
        Map<String, NakshaFeature> features = new HashMap<>();
        for (NakshaFeature f : execute(collection, deleted, false)) features.put(f.getId(), f);
        return features;
    }

    public @NotNull List<NakshaFeature> history(@NotNull String collection) {
        return execute(collection, true, true);
    }

    private @NotNull List<NakshaFeature> execute(@NotNull String collection, boolean deleted, boolean history) {
        ReadFeatures request = new ReadFeatures();
        request.setCatalogId(catalog);
        request.setCollectionId(collection);
        request.setQueryDeleted(deleted);
        request.setQueryHistory(history);
        if (history) request.setVersions(1000);
        try (IReadSession session = storage.newReadSession(options)) {
            Response response = session.execute(request);
            assertInstanceOf(SuccessResponse.class, response, () -> Platform.toJSON(response));
            return new ArrayList<>(((SuccessResponse) response).getFeatures());
        }
    }
}
