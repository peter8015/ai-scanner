/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for the {@link ScanServer} invoker endpoint (/api/invoke).
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
class InvokeServerTest {

    @RegisterExtension
    static final TimingExtension TIMING = new TimingExtension();

    @TempDir
    Path projectDir;

    private ScanServer server;
    private HttpClient client;

    @BeforeEach
    void setUp() throws IOException {
        Path pkg = projectDir.resolve("src/app");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Greeter.java"), """
                package app;

                public class Greeter {
                    public String greet(String name) { return "hi " + name; }
                }
                """);
        Files.writeString(pkg.resolve("GreeterClient.java"), """
                package app;

                public class GreeterClient {
                    private final Greeter greeter = new Greeter();

                    public String run() { return greeter.greet("world"); }
                }
                """);

        server = new ScanServer(0);
        server.start();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    private String baseUrl() {
        return "http://localhost:" + server.getPort();
    }

    private HttpResponse<String> invoke(String path, String query) throws Exception {
        return client.send(HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl() + "/api/invoke"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "path=" + path + "&query=" + query))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void shouldReturnStructureAndCallRelations() throws Exception {
        HttpResponse<String> resp = invoke(projectDir.toString(), "GreeterClient");

        assertEquals(200, resp.statusCode(), resp.body());
        String body = resp.body();
        assertTrue(body.contains("\"matchCount\": 1"), body);
        assertTrue(body.contains("\"name\": \"app.GreeterClient\""), body);
        assertTrue(body.contains("\"kind\": \"class\""), body);
        assertTrue(body.contains("\"layer\": \"other\""), body);
        assertTrue(body.contains("GreeterClient.java"), body);
        assertTrue(body.contains("\"callsOut\": [{\"from\": \"app.GreeterClient\""), body);
        assertTrue(body.contains("\"to\": \"app.Greeter\""), body);
        assertTrue(body.contains("\"toMethod\": \"greet(java.lang.String)" + "\""), body);
        assertTrue(body.contains("\"cached\": false"), body);
    }

    @Test
    void shouldFindCallersOfTypeAndCacheIndex() throws Exception {
        invoke(projectDir.toString(), "GreeterClient"); // warm the index
        HttpResponse<String> resp = invoke(projectDir.toString(), "Greeter.java");

        assertEquals(200, resp.statusCode(), resp.body());
        String body = resp.body();
        assertTrue(body.contains("\"matchCount\": 1"), body);
        assertTrue(body.contains("\"matchKind\": \"file name\""), body);
        assertTrue(body.contains("\"calledBy\": [{\"from\": \"app.GreeterClient\""), body);
        assertTrue(body.contains("\"cached\": true"), body);
    }

    @Test
    void shouldReturnEmptyMatchesForUnknownType() throws Exception {
        HttpResponse<String> resp = invoke(projectDir.toString(), "NoSuchType");

        assertEquals(200, resp.statusCode(), resp.body());
        assertTrue(resp.body().contains("\"matchCount\": 0"), resp.body());
        assertTrue(resp.body().contains("\"matches\": []"), resp.body());
    }

    @Test
    void shouldRejectEmptyQuery() throws Exception {
        HttpResponse<String> resp = invoke(projectDir.toString(), "");

        assertEquals(400, resp.statusCode(), resp.body());
        assertTrue(resp.body().contains("\"code\":\"QUERY_EMPTY\""), resp.body());
    }

    @Test
    void shouldRejectMissingProjectPath() throws Exception {
        HttpResponse<String> resp = invoke("/nonexistent/xyz", "Greeter");

        assertEquals(400, resp.statusCode(), resp.body());
        assertTrue(resp.body().contains("PATH_NOT_FOUND"), resp.body());
    }

    @Test
    void shouldRejectGetMethod() throws Exception {
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + "/api/invoke")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(405, resp.statusCode());
    }

    @Test
    void indexPageShouldContainBothTabs() throws Exception {
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("id=\"tab-scanner\""), "scanner tab missing");
        assertTrue(resp.body().contains("id=\"tab-invoker\""), "invoker tab missing");
        assertTrue(resp.body().contains("id=\"pane-invoker\""), "invoker pane missing");
        assertTrue(resp.body().contains("id=\"pane-scanner\""), "scanner pane missing");
        assertTrue(resp.body().contains("/api/invoke"), "invoker endpoint not wired in the page");
    }
}
