package com.here.naksha.cli.stream.providers

import naksha.model.IStorage
import naksha.model.IStorageConfigBuilder
import naksha.model.IStorageProvider

class V1StorageProvider : IStorageProvider {
    override val name = "naksha-v1"
    override val description = "Reads spaces from a Naksha V1 PostgreSQL database."

    override fun newConfigBuilder(): IStorageConfigBuilder = V2ConfigBuilder("NAKSHA_STREAM_V1_")

    override fun getStorage(config: String): IStorage =
        StreamOnlyStorage.use(name, V1Storage::class.java, config)
}
