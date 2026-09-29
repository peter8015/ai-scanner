/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for the {@link ScanServer} HTTP endpoints.
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
class ScanServerTest {

    @RegisterExtension
    static final TimingExtension TIMING = new TimingExtension();

    private static final Path PROJECT = Path.of("/Users/haibingzhang/d/gitrepo/ai/springboot-ai-rag-tutorial");

    private static ScanServer server;
    private static HttpClient client;

    @BeforeAll
    static void setUp() throws IOException {
        Assumptions.assumeTrue(Files.isDirectory(PROJECT), "springboot-ai-rag-tutorial not present; skipping");
        server = new ScanServer(0); // random available port
        server.start();
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    private static String baseUrl() {
        return "http://localhost:" + server.getPort();
    }

    @Test
    void shouldServeIndexPage() throws Exception {
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("AIscanner"));
    }

    @Test
    void shouldScanViaApi() throws Exception {
        int expectedFiles;
        try (Stream<Path> walk = Files.walk(PROJECT)) {
            expectedFiles = (int) walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java")).count();
        }

        HttpResponse<String> resp = client.send(HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl() + "/api/scan"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "path=" + PROJECT + "&threads=2"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("\"typeCount\":" + expectedFiles));
        assertTrue(resp.body().contains("\"sequentialMs\":"));
        assertTrue(resp.body().contains("\"concurrentMs\":"));
        assertTrue(resp.body().contains("\"threadsUsed\":2"));
        assertTrue(resp.body().contains("ChatController"));
    }

    @Test
    void shouldRejectMissingPath() throws Exception {
        HttpResponse<String> resp = client.send(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + "/api/scan"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("path=/nonexistent/path/xyz"))
                .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(400, resp.statusCode());
        assertTrue(resp.body().contains("\"code\":\"PATH_NOT_FOUND\""),
                "should return the specific code PATH_NOT_FOUND, got: " + resp.body());
        assertTrue(resp.body().contains("does not exist") || resp.body().contains("Path"));
        assertTrue(resp.body().contains("/nonexistent/path/xyz"));
    }

    @Test
    void shouldRejectEmptyPath() throws Exception {
        HttpResponse<String> resp = client.send(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + "/api/scan"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("path="))
                .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(400, resp.statusCode());
        assertTrue(resp.body().contains("\"code\":\"PATH_EMPTY\""));
    }

    @Test
    void shouldRejectFileInsteadOfDirectory() throws Exception {
        Path file = PROJECT.resolve("build.gradle");
        Assumptions.assumeTrue(Files.isRegularFile(file), "build.gradle not present; skipping");

        HttpResponse<String> resp = client.send(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + "/api/scan"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("path=" + file))
                .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(400, resp.statusCode());
        assertTrue(resp.body().contains("\"code\":\"PATH_NOT_DIRECTORY\""));
    }

    @Test
    void shouldRejectDirectoryWithoutJavaFiles() throws Exception {
        HttpResponse<String> resp = client.send(HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + "/api/scan"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("path=" + createEmptyDir()))
                .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(400, resp.statusCode());
        assertTrue(resp.body().contains("\"code\":\"NO_JAVA_FILES\""));
    }

    @Test
    void shouldBrowseHomeDirectoryByDefault() throws Exception {
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + "/api/browse")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("\"current\":\"\"".replace("\\\"", "\"")) || resp.body().contains("current"));
        assertTrue(resp.body().contains("directories"));
    }

    @Test
    void shouldBrowseExternalProjectDirectory() throws Exception {
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + "/api/browse?path=" + PROJECT)).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("src"), "should list the src subdirectory: " + resp.body());
    }

    @Test
    void shouldRejectBrowseMissingPath() throws Exception {
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + "/api/browse?path=/nonexistent/xyz")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(400, resp.statusCode());
        assertTrue(resp.body().contains("PATH_NOT_FOUND"));
    }

    private static Path createEmptyDir() throws IOException {
        return Files.createTempDirectory("aiscanner-empty");
    }
}
