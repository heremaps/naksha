package com.here.naksha.cli;

import com.here.naksha.cli.stream.StorageProviders;
import com.here.naksha.cli.stream.SyncService;
import naksha.base.Id;
import naksha.base.Platform;
import naksha.model.IStorage;
import naksha.model.IStorageConfigBuilder;
import naksha.model.IStorageProvider;
import naksha.model.Naksha;
import naksha.model.NakshaContext;
import naksha.model.SessionOptions;
import naksha.model.objects.NakshaFeature;
import naksha.model.objects.NakshaStorage;
import naksha.model.streaming.StreamRequestBuilder;
import naksha.psql.PgConfig;
import naksha.psql.PgInstanceConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class V1MaptaskSamplesTest {
    private static final String TABLE = "utm-e2e:maptask";
    private static final List<String> KEPT = List.of("createdAt", "updatedAt", "author", "appId", "tags", "rtcts", "rtuts", "txn", "version", "space", "deleted");
    private static PgInstanceConfig master;
    private static List<Map<String, Object>> samples;
    private String schema;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void load() throws IOException {
        NakshaContext.currentContext().withAppId("v1-samples");
        String url = System.getenv("NAKSHA_TEST_PSQL_DB_URL");
        if (url != null) {
            master = PgInstanceConfig.PgInstanceConfig_C.fromUri(url);
        } else {
            NakshaStorage config = NakshaStorage.fromJSON("{\"id\":\"" + Platform.getTestStorageId() + "\",\"className\":\"naksha.psql.PsqlTestStorage\"}");
            IStorage storage = Naksha.useStorage(config);
            master = Platform.javaProxy(storage.getConfig().platformObject(), PgConfig.class).getMaster();
        }
        try (InputStream in = V1MaptaskSamplesTest.class.getResourceAsStream("/v1/maptask-history-samples.json")) {
            samples = (List<Map<String, Object>>) Platform.fromJSON(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + master.getHost() + ":" + master.getPort() + "/" + master.getDb() + "?sslmode=disable",
                master.getUser(), master.getPassword());
    }

    @BeforeEach
    void createV1Space() throws SQLException {
        schema = "v1samples_" + UUID.randomUUID().toString().replace("-", "");
        String table = schema + ".\"" + TABLE + "\"";
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("CREATE EXTENSION IF NOT EXISTS postgis");
            st.execute("CREATE SCHEMA " + schema);
            st.execute("CREATE TABLE " + table + " (jsondata jsonb, geo geometry(GeometryZ, 4326), i int8 NOT NULL)");
            st.execute("CREATE TABLE " + schema + ".\"" + TABLE + "_hst\" (jsondata jsonb, geo geometry(GeometryZ, 4326), i int8 NOT NULL) PARTITION BY RANGE (i)");
            st.execute("CREATE TABLE " + schema + ".\"" + TABLE + "_hst_all\" PARTITION OF " + schema + ".\"" + TABLE + "_hst\" FOR VALUES FROM (MINVALUE) TO (MAXVALUE)");
            st.execute("CREATE SCHEMA IF NOT EXISTS xyz_config; CREATE TABLE IF NOT EXISTS xyz_config.transactions (i BIGSERIAL PRIMARY KEY NOT NULL, "
                    + "txid int8 NOT NULL, txi int8 NOT NULL, txts timestamptz NOT NULL, txn uuid NOT NULL, \"schema\" text COLLATE \"C\" NOT NULL, "
                    + "\"table\" text COLLATE \"C\" NOT NULL, commit_msg text COLLATE \"C\", commit_json jsonb, space text COLLATE \"C\", id int8, ts timestamptz)");
        }
        Map<String, Map<String, Object>> head = new LinkedHashMap<>();
        Map<String, Long> commits = new TreeMap<>();
        try (Connection c = connect();
             PreparedStatement hst = c.prepareStatement("INSERT INTO " + schema + ".\"" + TABLE + "_hst\" (jsondata, geo, i) VALUES (?::jsonb, ST_Force3D(ST_SetSRID(ST_GeomFromGeoJSON(?), 4326)), ?)")) {
            for (Map<String, Object> s : samples) {
                Map<?, ?> f = (Map<?, ?>) s.get("jsondata");
                hst.setString(1, Platform.toJSON(f));
                hst.setString(2, Platform.toJSON(s.get("geometry")));
                hst.setLong(3, ((Number) s.get("i")).longValue());
                hst.executeUpdate();
                head.put((String) f.get("id"), s);
                commits.put((String) xyz(f).get("txn"), ((Number) s.get("commitId")).longValue());
            }
        }
        try (Connection c = connect();
             PreparedStatement h = c.prepareStatement("INSERT INTO " + schema + ".\"" + TABLE + "\" (jsondata, geo, i) VALUES (?::jsonb, ST_Force3D(ST_SetSRID(ST_GeomFromGeoJSON(?), 4326)), ?)");
             PreparedStatement t = c.prepareStatement("INSERT INTO xyz_config.transactions (txid, txi, txts, txn, \"schema\", \"table\", id) VALUES (0, 0, now(), ?::uuid, ?, ?, ?)")) {
            for (Map<String, Object> s : head.values()) {
                h.setString(1, Platform.toJSON(s.get("jsondata")));
                h.setString(2, Platform.toJSON(s.get("geometry")));
                h.setLong(3, ((Number) s.get("i")).longValue());
                h.executeUpdate();
            }
            for (Map.Entry<String, Long> e : commits.entrySet()) {
                t.setString(1, e.getKey());
                t.setString(2, schema);
                t.setString(3, TABLE);
                t.setLong(4, e.getValue());
                t.executeUpdate();
            }
        }
    }

    @AfterEach
    void dropV1Space() throws SQLException {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM xyz_config.transactions WHERE \"schema\" = '" + schema + "'");
            st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static Map<?, ?> xyz(Map<?, ?> feature) {
        return (Map<?, ?>) ((Map<?, ?>) feature.get("properties")).get("@ns:com:here:xyz");
    }

    private static Object normalized(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        if (o instanceof Map<?, ?> m) {
            TreeMap<String, Object> r = new TreeMap<>();
            m.forEach((k, v) -> r.put(String.valueOf(k), normalized(v)));
            return r;
        }
        if (o instanceof List<?> l) return l.stream().map(V1MaptaskSamplesTest::normalized).toList();
        return o;
    }

    private void migrate(V3TestTarget v3) {
        IStorageProvider provider = StorageProviders.load().get("naksha-v1");
        IStorageConfigBuilder builder = provider.newConfigBuilder();
        for (String answer : List.of(master.getHost(), master.getDb(), String.valueOf(master.getPort()), master.getUser(), master.getPassword())) {
            builder.answer(answer);
        }
        SessionOptions options = SessionOptions.from(NakshaContext.currentContext());
        var request = new StreamRequestBuilder("v1", schema, TABLE).withQueryHistory(true).withQueryDeleted(true).withChunkSize(1000).build();
        var source = provider.getStorage(builder.build()).newStreamSession(options);
        var result = new SyncService(1000, r -> {}, s -> {}).sync(source.read(request), List.of(new SyncService.Target(v3.streamSession(), new Id(v3.catalog), new Id(TABLE))));
        assertEquals((long) samples.size(), assertInstanceOf(SyncService.Done.class, result).tuples());
    }

    @Test
    void keepsTheMetadataAndTheTransactionsOfRealMaptasks() {
        V3TestTarget v3 = new V3TestTarget();
        migrate(v3);
        List<NakshaFeature> history = v3.history(TABLE);
        assertEquals(samples.size(), history.size());

        Map<String, NakshaFeature> byState = new HashMap<>();
        for (NakshaFeature f : history) byState.put(f.getId() + "@" + xyz(f).get("version"), f);
        Map<String, Long> v3TransactionOfTxn = new HashMap<>();
        Map<Long, Integer> statesOfV3Transaction = new TreeMap<>();
        for (Map<String, Object> s : samples) {
            Map<?, ?> v1 = (Map<?, ?>) s.get("jsondata");
            Map<?, ?> v1Xyz = xyz(v1);
            NakshaFeature v3State = byState.get(v1.get("id") + "@" + v1Xyz.get("version"));
            assertNotNull(v3State, "state " + v1.get("id") + "@" + v1Xyz.get("version"));
            Map<?, ?> v3Xyz = xyz(v3State);
            String state = v1.get("id") + " version " + v1Xyz.get("version");
            for (String key : KEPT) assertEquals(normalized(v1Xyz.get(key)), normalized(v3Xyz.get(key)), key + " of " + state);
            assertFalse(v3Xyz.containsKey("puuid"), "puuid of " + state);
            assertNotEquals(v1Xyz.get("uuid"), v3Xyz.get("uuid"), "uuid of " + state);
            assertEquals(((Number) v1Xyz.get("version")).intValue(), ((Number) v3Xyz.get("changeCount")).intValue(), "changeCount of " + state);

            Map<String, Object> v1Content = new HashMap<>((Map<String, Object>) v1.get("properties"));
            Map<String, Object> v3Content = new HashMap<>(v3State.getProperties());
            v1Content.remove("@ns:com:here:xyz");
            v3Content.remove("@ns:com:here:xyz");
            assertEquals(normalized(v1Content), normalized(v3Content), "properties of " + state);
            assertEquals(normalized(s.get("geometry")), normalized(v3State.get("geometry")), "geometry of " + state);

            long v3Transaction = v3State.getTupleNumber().version & ~3L;
            Long previous = v3TransactionOfTxn.put((String) v1Xyz.get("txn"), v3Transaction);
            assertTrue(previous == null || previous == v3Transaction, "V1 transaction " + v1Xyz.get("txn") + " split over V3 transactions");
            statesOfV3Transaction.merge(v3Transaction, 1, Integer::sum);
        }
        assertEquals(List.of(3, 1, 1, 1, 1, 1, 1), List.copyOf(statesOfV3Transaction.values()));

        List<Map<String, Object>> byCommit = new ArrayList<>(samples);
        byCommit.sort(Comparator.comparingLong(s -> ((Number) s.get("commitId")).longValue()));
        long last = Long.MIN_VALUE;
        for (Map<String, Object> s : byCommit) {
            long v3Transaction = v3TransactionOfTxn.get((String) xyz((Map<?, ?>) s.get("jsondata")).get("txn"));
            assertTrue(v3Transaction >= last, "V3 transactions follow the V1 commit order");
            last = v3Transaction;
        }

        Map<String, NakshaFeature> head = v3.read(TABLE);
        assertEquals(3, head.size());
        for (NakshaFeature f : head.values()) {
            List<NakshaFeature> states = history.stream().filter(h -> h.getId().equals(f.getId()))
                    .sorted(Comparator.comparingInt(h -> ((Number) xyz(h).get("version")).intValue())).toList();
            assertEquals(xyz(states.get(states.size() - 1)).get("uuid"), xyz(f).get("uuid"), "head of " + f.getId());
            for (int n = 0; n + 1 < states.size(); n++) {
                assertEquals(xyz(states.get(n + 1)).get("uuid"), xyz(states.get(n)).get("nuuid"), "next state of " + f.getId() + " version " + (n + 1));
            }
            assertEquals(3, ((Number) xyz(f).get("version")).intValue());
        }
    }
}
