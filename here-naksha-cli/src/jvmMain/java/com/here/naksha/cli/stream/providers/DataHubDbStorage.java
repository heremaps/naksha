package com.here.naksha.cli.stream.providers;

import naksha.model.IStreamSession;
import naksha.model.SessionOptions;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public final class DataHubDbStorage extends StreamOnlyStorage {
    @Override
    public @NotNull IStreamSession newStreamSession(@Nullable SessionOptions options) {
        return new DataHubDbStreamSession(this, orDefault(options));
    }
}
