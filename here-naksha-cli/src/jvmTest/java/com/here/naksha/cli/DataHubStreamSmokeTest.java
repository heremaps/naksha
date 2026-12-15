package com.here.naksha.cli;

import com.here.naksha.cli.stream.CliContext;
import com.here.naksha.cli.stream.StorageProviders;
import com.here.naksha.cli.stream.providers.FakeDataHub;
import naksha.model.NakshaContext;
import naksha.model.objects.NakshaFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.BufferedReader;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DataHubStreamSmokeTest {
    private final FakeDataHub hub = new FakeDataHub();

    @TempDir
    Path home;

    @AfterEach
    void stop() {
        hub.close();
    }

    private String run(String input, String... args) {
        CliContext ctx = new CliContext(StorageProviders.load(), home, new BufferedReader(new StringReader(input)), null);
        StringWriter out = new StringWriter();
        CommandLine cmd = new CommandLine(new NakshaCliCommand(), new CommandFactory(() -> ctx));
        cmd.setOut(new PrintWriter(out));
        cmd.setErr(new PrintWriter(out));
        int code = cmd.execute(args);
        assertEquals(0, code, out.toString());
        return out.toString();
    }

    @Test
    void syncIntoV3() {
        NakshaContext.currentContext().withAppId("datahub-smoke");
        hub.space("s1", 57, false);
        V3TestTarget v3 = new V3TestTarget();
        run(String.join("\n", hub.getUrl(), FakeDataHub.TOKEN, "10") + "\n", "config", "create", "--name", "hub", "--provider", "datahub");
        run(v3.configAnswers(), "config", "create", "--name", "v3", "--provider", "v3");
        run(String.join("\n", "hub", "default", "s1", "v3", v3.catalog, "", "", "n", "", "", "8") + "\n", "stream", "create", "--name", "migrate");

        assertTrue(run("", "sync", "migrate").contains("Success! Copied 57 tuples."));

        Map<String, NakshaFeature> live = v3.read("s1");
        assertEquals(new HashSet<>(hub.ids("s1")), live.keySet());
        for (String id : hub.ids("s1")) assertEquals("name-" + id, live.get(id).getProperties().get("name"), id);

        assertTrue(run("", "sync", "migrate", "--continue").contains("Success! Copied 0 tuples."));
        assertEquals(57, v3.read("s1").size());
    }
}
