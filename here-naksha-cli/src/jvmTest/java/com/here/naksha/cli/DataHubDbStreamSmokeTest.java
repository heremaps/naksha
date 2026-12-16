package com.here.naksha.cli;

import com.here.naksha.cli.stream.CliContext;
import com.here.naksha.cli.stream.StorageProviders;
import naksha.base.Platform;
import naksha.model.IStorage;
import naksha.model.Naksha;
import naksha.model.NakshaContext;
import naksha.model.objects.NakshaFeature;
import naksha.model.objects.NakshaStorage;
import naksha.psql.PgConfig;
import naksha.psql.PgInstanceConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import picocli.CommandLine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DataHubDbStreamSmokeTest {
    private static final String SPACE = "smoke-space";
    private static PgInstanceConfig master;
    private static String triggers;

    @TempDir
    Path home;
    private String schema;
    private boolean versioned;
    private long version;
    private final Map<String, String> uuids = new HashMap<>();
    private final Map<String, Long> created = new HashMap<>();

    private record Run(int exitCode, String out, String err) {}

    @BeforeAll
    static void database() throws IOException {
        NakshaContext.currentContext().withAppId("datahub-db-smoke");
        String url = System.getenv("NAKSHA_TEST_PSQL_DB_URL");
        if (url != null) {
            master = PgInstanceConfig.PgInstanceConfig_C.fromUri(url);
        } else {
            NakshaStorage config = NakshaStorage.fromJSON("{\"id\":\"" + Platform.getTestStorageId() + "\",\"className\":\"naksha.psql.PsqlTestStorage\"}");
            IStorage storage = Naksha.useStorage(config);
            master = Platform.javaProxy(storage.getConfig().platformObject(), PgConfig.class).getMaster();
        }
        try (InputStream in = DataHubDbStreamSmokeTest.class.getResourceAsStream("/datahub/history-triggers.sql")) {
            triggers = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + master.getHost() + ":" + master.getPort() + "/" + master.getDb() + "?sslmode=disable",
                master.getUser(), master.getPassword());
    }

    @BeforeEach
    void createSchema() throws SQLException {
        schema = "dhsmoke_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("CREATE EXTENSION IF NOT EXISTS postgis");
            st.execute("CREATE SCHEMA " + schema);
            st.execute("SET search_path = " + schema + ", public");
            st.execute(triggers);
        }
    }

    @AfterEach
    void dropSchema() throws SQLException {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private String table() {
        return schema + ".\"" + SPACE + "\"";
    }

    private void sql(String sql, Object... params) throws SQLException {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int n = 0; n < params.length; n++) ps.setObject(n + 1, params[n]);
            ps.execute();
        }
    }

    private void createSpace(String mode) throws SQLException {
        versioned = mode.equals("versioned");
        sql("CREATE TABLE " + table() + " (jsondata jsonb, geo geometry(GeometryZ, 4326), i BIGSERIAL)");
        sql("CREATE TABLE " + schema + ".\"" + SPACE + "_hst\" (uuid text NOT NULL, jsondata jsonb, geo geometry(GeometryZ, 4326)," +
                (versioned ? " vid text," : "") + " CONSTRAINT \"" + SPACE + "_pkey\" PRIMARY KEY (uuid))");
        String trigger = switch (mode) {
            case "versioned" -> "AFTER INSERT OR UPDATE ON " + table() + " FOR EACH ROW EXECUTE PROCEDURE " + schema + ".xyz_trigger_historywriter_versioned()";
            case "full" -> "BEFORE INSERT OR UPDATE OR DELETE ON " + table() + " FOR EACH ROW EXECUTE PROCEDURE " + schema + ".xyz_trigger_historywriter_full()";
            default -> "BEFORE UPDATE OR DELETE ON " + table() + " FOR EACH ROW EXECUTE PROCEDURE " + schema + ".xyz_trigger_historywriter()";
        };
        sql("CREATE TRIGGER \"TR_" + SPACE + "_HISTORY_WRITER\" " + trigger);
    }

    private String json(String id, long ts, String puuid) {
        String uuid = UUID.randomUUID().toString();
        uuids.put(id, uuid);
        return "{\"id\":\"" + id + "\",\"type\":\"Feature\",\"properties\":{\"name\":\"" + id + "@" + ts + "\",\"@ns:com:here:xyz\":{\"space\":\"" + SPACE +
                "\",\"createdAt\":" + created.get(id) + ",\"updatedAt\":" + ts + ",\"uuid\":\"" + uuid + "\"" +
                (puuid != null ? ",\"puuid\":\"" + puuid + "\"" : "") + ",\"tags\":[\"t1\"]" + (versioned ? ",\"version\":" + version : "") + "}}}";
    }

    private void insert(long ts, String... ids) throws SQLException {
        version++;
        for (String id : ids) {
            created.put(id, ts);
            sql("INSERT INTO " + table() + " (jsondata, geo) VALUES (?::jsonb, ST_SetSRID(ST_MakePoint(13.4, 52.5, 1.5), 4326))", json(id, ts, null));
        }
    }

    private void update(long ts, String... ids) throws SQLException {
        version++;
        for (String id : ids) sql("UPDATE " + table() + " SET jsondata = ?::jsonb WHERE jsondata->>'id' = ?", json(id, ts, uuids.get(id)), id);
    }

    private void delete(long ts, String id) throws SQLException {
        version++;
        if (!versioned) {
            sql("DELETE FROM " + table() + " WHERE jsondata->>'id' = ?", id);
            return;
        }
        sql("UPDATE " + table() + " SET jsondata = jsonb_set(jsondata, '{properties,@ns:com:here:xyz}', ((jsondata->'properties'->'@ns:com:here:xyz')::jsonb " +
                "|| format('{\"uuid\": \"%s_deleted\"}', jsondata->'properties'->'@ns:com:here:xyz'->>'uuid')::jsonb) " +
                "|| format('{\"version\": %s}', ?::int8)::jsonb || format('{\"updatedAt\": %s}', ?::int8)::jsonb || '{\"deleted\": true}'::jsonb) " +
                "WHERE jsondata->>'id' = ?", version, ts, id);
    }

    private Run run(String input, String... args) {
        CliContext ctx = new CliContext(StorageProviders.load(), home, new BufferedReader(new StringReader(input)), null);
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cmd = new CommandLine(new NakshaCliCommand(), new CommandFactory(() -> ctx));
        cmd.setOut(new PrintWriter(out));
        cmd.setErr(new PrintWriter(err));
        int code = cmd.execute(args);
        return new Run(code, out.toString(), err.toString());
    }

    private static void assertOk(Run r) {
        assertEquals(0, r.exitCode(), r.out() + r.err());
    }

    private static Map<?, ?> xyz(NakshaFeature f) {
        return (Map<?, ?>) f.getProperties().get("@ns:com:here:xyz");
    }

    @ParameterizedTest
    @CsvSource({"compact,2 1 1 2 1,2000", "full,2 1 1 2 1,2000", "versioned,2 1 1 1 1 1,4000"})
    void syncIntoV3(String mode, String transactionSizes, long deletedAt) throws SQLException {
        createSpace(mode);
        insert(1000, "a", "b");
        update(2000, "a");
        insert(3000, "c");
        update(3000, "b");
        delete(4000, "a");
        update(5000, "c");

        V3TestTarget v3 = new V3TestTarget();
        String source = String.join("\n", master.getHost(), master.getDb(), String.valueOf(master.getPort()), master.getUser(), master.getPassword()) + "\n";
        assertOk(run(source, "config", "create", "--name", "dh", "--provider", "datahub-db"));
        assertOk(run(v3.configAnswers(), "config", "create", "--name", "v3", "--provider", "v3"));
        assertOk(run(String.join("\n", "dh", schema, SPACE, "v3", v3.catalog, "", "", "", "", "n", "7") + "\n", "stream", "create", "--name", "migrate"));

        Run r = run("", "sync", "migrate");
        assertOk(r);
        assertTrue(r.out().contains("Success! Copied 7 tuples."), r.out());

        Map<String, NakshaFeature> live = v3.read(SPACE);
        assertEquals(List.of("b", "c"), live.keySet().stream().sorted().toList());
        assertEquals("b@3000", live.get("b").getProperties().get("name"));
        assertEquals("c@5000", live.get("c").getProperties().get("name"));
        assertEquals(1000L, ((Number) xyz(live.get("b")).get("createdAt")).longValue());
        assertEquals(3000L, ((Number) xyz(live.get("b")).get("updatedAt")).longValue());
        assertFalse(xyz(live.get("c")).containsKey("puuid"));

        Map<Long, Integer> transactions = new TreeMap<>();
        for (NakshaFeature f : v3.history(SPACE)) transactions.merge(f.getTupleNumber().version & ~3L, 1, Integer::sum);
        assertEquals(Arrays.stream(transactionSizes.split(" ")).map(Integer::valueOf).toList(), List.copyOf(transactions.values()));

        Map<?, ?> tombstone = xyz(v3.read(SPACE, true).get("a"));
        assertEquals("DELETE", tombstone.get("action"));
        assertEquals(1000L, ((Number) tombstone.get("createdAt")).longValue());
        assertEquals(deletedAt, ((Number) tombstone.get("updatedAt")).longValue());
        assertEquals(3, ((Number) tombstone.get("changeCount")).intValue());
        assertFalse(tombstone.containsKey("puuid"));

        r = run("", "sync", "migrate", "--continue");
        assertOk(r);
        assertTrue(r.out().contains("Success! Copied 0 tuples."), r.out());
    }
}
