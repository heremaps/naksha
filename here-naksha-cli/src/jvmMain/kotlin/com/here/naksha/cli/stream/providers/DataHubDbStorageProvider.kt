package com.here.naksha.cli.stream.providers

import naksha.model.IStorage
import naksha.model.IStorageConfigBuilder
import naksha.model.IStorageProvider

class DataHubDbStorageProvider : IStorageProvider {
    override val name = "datahub-db"
    override val description = "Reads spaces and their history from a DataHub (XYZ Hub 1.24) PostgreSQL database."

    override fun newConfigBuilder(): IStorageConfigBuilder = V2ConfigBuilder("NAKSHA_STREAM_DATAHUB_DB_")

    override fun getStorage(config: String): IStorage =
        StreamOnlyStorage.use(name, DataHubDbStorage::class.java, config)
}
