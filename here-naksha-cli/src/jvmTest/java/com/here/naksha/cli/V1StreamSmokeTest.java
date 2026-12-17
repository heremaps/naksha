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
import org.junit.jupiter.api.Test;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class V1StreamSmokeTest {
    private static final String TABLE = "utm-dev:maptask";
    private static final int HEAD = 30;
    private static final int UPDATED = 5;
    private static final int SOFT_DELETED = 2;
    private static final int DELETED = 3;
    private static final int ALL = HEAD + DELETED + UPDATED + SOFT_DELETED + DELETED;
    private static PgInstanceConfig master;

    @TempDir
    Path home;

    private String schema;

    private record Run(int exitCode, String out, String err) {}

    @BeforeAll
    static void installV1() throws SQLException, IOException {
        NakshaContext.currentContext().withAppId("v1-smoke");
        String url = System.getenv("NAKSHA_TEST_PSQL_DB_URL");
        if (url != null) {
            master = PgInstanceConfig.PgInstanceConfig_C.fromUri(url);
        } else {
            NakshaStorage config = NakshaStorage.fromJSON("{\"id\":\"" + Platform.getTestStorageId() + "\",\"className\":\"naksha.psql.PsqlTestStorage\"}");
            IStorage storage = Naksha.useStorage(config);
            master = Platform.javaProxy(storage.getConfig().platformObject(), PgConfig.class).getMaster();
        }
        String sql;
        try (InputStream in = V1StreamSmokeTest.class.getResourceAsStream("/v1/naksha_ext.sql")) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("CREATE EXTENSION IF NOT EXISTS hstore");
            st.execute(sql);
            st.execute("SELECT xyz_config.naksha_tx_ensure()");
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + master.getHost() + ":" + master.getPort() + "/" + master.getDb() + "?sslmode=disable",
                master.getUser(), master.getPassword());
    }

    @BeforeEach
    void seed() throws SQLException {
        schema = "v1smoke_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA " + schema);
            st.execute("SELECT xyz_config.naksha_space_ensure_with_history('" + schema + "', '" + TABLE + "')");
            st.execute("SELECT xyz_config.naksha_space_enable_history('" + schema + "', '" + TABLE + "')");
            insert(st, 0, HEAD + DELETED);
            st.execute("UPDATE " + table() + " SET jsondata = jsonb_set(jsondata, '{properties,name}', '\"updated\"') "
                    + "WHERE " + N + " < " + UPDATED);
            st.execute("SELECT xyz_config.naksha_bulk_soft_delete('" + schema + "', '" + TABLE + "', array_fill(2::bigint, ARRAY[" + SOFT_DELETED + "]), "
                    + "ARRAY(SELECT jsondata->>'id' FROM " + table() + " WHERE " + N + " >= " + UPDATED + " AND " + N + " < " + (UPDATED + SOFT_DELETED) + "), null)");
            st.execute("SELECT xyz_config.naksha_tx_set_author('\"deleter\"'), xyz_config.naksha_tx_set_app_id('\"deleter-app\"'); "
                    + "DELETE FROM " + table() + " WHERE " + N + " >= " + HEAD);
        }
    }

    @AfterEach
    void dropSchema() throws SQLException {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static final String N = "(jsondata->'properties'->>'n')::int";

    private String table() {
        return schema + ".\"" + TABLE + "\"";
    }

    private void insert(Statement st, int from, int count) throws SQLException {
        st.execute("INSERT INTO " + table() + " (jsondata, geo) SELECT jsonb_build_object('id', 'urn:here::here:maptask:' || n, 'type', 'Feature', "
                + "'properties', jsonb_build_object('name', 'created', 'n', n)), ST_SetSRID(ST_MakePoint(n % 180, n % 90, n % 7 * 1.5), 4326) "
                + "FROM generate_series(" + from + ", " + (from + count - 1) + ") n");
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

    private void createStream(boolean history, boolean deleted) {
        String v1 = String.join("\n", master.getHost(), master.getDb(), String.valueOf(master.getPort()),
                master.getUser(), master.getPassword()) + "\n";
        assertOk(run(v1, "config", "create", "--name", "src", "--provider", "naksha-v1"));
        assertOk(run("", "config", "create", "--name", "null", "--provider", "null"));
        String answers = String.join("\n", "src", schema, TABLE, "null", "", "", "",
                history ? "" : "n", deleted ? "" : "n", "n", "7") + "\n";
        assertOk(run(answers, "stream", "create", "--name", "smoke"));
    }

    private static void assertOk(Run r) {
        assertEquals(0, r.exitCode(), r.out() + r.err());
    }

    private void assertCopied(int tuples, String... args) {
        Run r = run("", args);
        assertOk(r);
        assertTrue(r.out().contains("Success! Copied " + tuples + " tuples."), r.out());
    }

    @Test
    void syncAndContinueWithNewData() throws SQLException {
        createStream(true, true);

        assertCopied(ALL, "sync", "smoke");
        assertCopied(0, "sync", "smoke", "--continue");

        try (Connection c = connect(); Statement st = c.createStatement()) {
            insert(st, 1000, 10);
        }
        assertCopied(10, "sync", "smoke", "--continue");
    }

    @Test
    void syncIntoV3() throws SQLException {
        V3TestTarget v3 = new V3TestTarget();
        String v1 = String.join("\n", master.getHost(), master.getDb(), String.valueOf(master.getPort()),
                master.getUser(), master.getPassword()) + "\n";
        assertOk(run(v1, "config", "create", "--name", "src", "--provider", "naksha-v1"));
        assertOk(run(v3.configAnswers(), "config", "create", "--name", "v3", "--provider", "v3"));
        assertOk(run(String.join("\n", "src", schema, TABLE, "v3", v3.catalog, "", "", "", "", "n", "7") + "\n", "stream", "create", "--name", "migrate"));

        assertCopied(ALL, "sync", "migrate");

        Map<String, NakshaFeature> live = v3.read(TABLE);
        assertEquals(HEAD - SOFT_DELETED, live.size());
        for (int n = 0; n < HEAD + DELETED; n++) {
            NakshaFeature f = live.get("urn:here::here:maptask:" + n);
            boolean deleted = n >= HEAD || (n >= UPDATED && n < UPDATED + SOFT_DELETED);
            assertEquals(!deleted, f != null, "feature " + n);
            if (f == null) continue;
            assertEquals(n < UPDATED ? "updated" : "created", f.getProperties().get("name"));
            List<?> coordinates = (List<?>) ((Map<?, ?>) f.get("geometry")).get("coordinates");
            assertEquals(n % 7 * 1.5, ((Number) coordinates.get(2)).doubleValue(), "z of " + n);
        }

        Map<Long, Integer> transactions = new TreeMap<>();
        for (NakshaFeature f : v3.history(TABLE)) transactions.merge(f.getTupleNumber().version & ~3L, 1, Integer::sum);
        assertEquals(List.of(HEAD + DELETED, UPDATED, SOFT_DELETED, DELETED), List.copyOf(transactions.values()));

        Map<String, NakshaFeature> all = v3.read(TABLE, true);
        for (int n = HEAD; n < HEAD + DELETED; n++) {
            Map<?, ?> xyz = (Map<?, ?>) all.get("urn:here::here:maptask:" + n).getProperties().get("@ns:com:here:xyz");
            assertEquals("DELETE", xyz.get("action"), "action of " + n);
            assertEquals("deleter", xyz.get("author"), "author of " + n);
            assertEquals("deleter-app", xyz.get("appId"), "appId of " + n);
            assertEquals(2, ((Number) xyz.get("changeCount")).intValue(), "changeCount of " + n);
            assertFalse(xyz.containsKey("puuid"), "puuid of " + n);
        }

        try (Connection c = connect(); Statement st = c.createStatement()) {
            insert(st, 1000, 10);
        }
        assertCopied(10, "sync", "migrate", "--continue");
        assertEquals(HEAD - SOFT_DELETED + 10, v3.read(TABLE).size());
    }

    @ParameterizedTest(name = "history={0}, deleted={1}")
    @CsvSource({
            "true,  true,  " + ALL,
            "true,  false, " + (ALL - SOFT_DELETED - DELETED),
            "false, true,  " + HEAD,
            "false, false, " + (HEAD - SOFT_DELETED),
    })
    void syncHistoryAndDeletedOptions(boolean history, boolean deleted, int expected) {
        createStream(history, deleted);

        assertCopied(expected, "sync", "smoke");
    }
}
