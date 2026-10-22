/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import spoon.reflect.declaration.CtType;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Embedded scan server: serves the web UI and the /api/scan endpoint.
 *
 * <p>Start with:
 * <pre>
 *   java -cp target/aiscanner-1.0.0-SNAPSHOT.jar com.future.ScanServer [port]
 * </pre>
 *
 * <p>UI address: http://localhost:8080/
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
public class ScanServer {

    public static final int DEFAULT_PORT = 8080;

    /** Maximum number of cached project indexes (one per distinct path); the cache is cleared beyond it. */
    private static final int MAX_CACHED_INDEXES = 8;

    private final int port;
    private HttpServer server;
    private final FileClassifier classifier = new FileClassifier();
    private final RuleEngine ruleEngine = new RuleEngine();

    /** Spoon indexes for the invoker tab, keyed by absolute project path and validated by fingerprint. */
    private final Map<String, CachedIndex> indexCache = new ConcurrentHashMap<>();

    private record CachedIndex(long fingerprint, Invoker.Index index) {
    }

    public ScanServer(int port) {
        this.port = port;
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;
        ScanServer scanServer = new ScanServer(port);
        scanServer.start();
        System.out.println("Scan server started: http://localhost:" + port + "/");
    }

    /** Starts the HTTP server (listening on background threads). */
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", this::handleIndex);
        server.createContext("/api/scan", this::handleScan);
        server.createContext("/api/invoke", this::handleInvoke);
        server.createContext("/api/browse", this::handleBrowse);
        // Separate thread pool for pages/static resources so slow scans do not block the UI
        ExecutorService uiPool = Executors.newFixedThreadPool(4);
        server.setExecutor(uiPool);
        server.start();
    }

    /** Stops the server (used by tests). */
    public void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** Returns the actual listening port (a random OS-assigned port when constructed with 0). */
    public int getPort() {
        return server != null ? server.getAddress().getPort() : port;
    }

    private void handleIndex(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendText(exchange, 405, "Method Not Allowed");
            return;
        }
        byte[] body = readIndexHtml();
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void handleScan(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendText(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> form = parseForm(readBody(exchange));
            String pathStr = form.getOrDefault("path", "").trim();
            int threads = parseInt(form.get("threads"), 0);

            // ---- Pre-checks: a specific reason for each failure ----
            Path path = validateProjectPath(pathStr);
            int javaFileCount = countJavaFiles(path);

            long start = System.nanoTime();
            List<CtType<?>> types;
            List<String> warnings = new ArrayList<>();
            long sequentialMs;
            long concurrentMs;
            int threadsUsed;
            try {
                JavaFileReader reader = new JavaFileReader();

                // Sequential scan
                long t1 = System.nanoTime();
                JavaFileReader.ScanResult seqResult = reader.parseDirectoryDetailed(path);
                sequentialMs = (System.nanoTime() - t1) / 1_000_000;

                // Concurrent scan
                long t2 = System.nanoTime();
                threadsUsed = resolveThreads(threads, javaFileCount);
                JavaFileReader.ScanResult conResult =
                        reader.parseDirectoryConcurrentDetailed(path, threadsUsed, 0);
                concurrentMs = (System.nanoTime() - t2) / 1_000_000;
                JavaFileReader.ScanResult result = conResult.getTypes().isEmpty() ? seqResult : conResult;
                types = result.getTypes();
                warnings = result.getWarnings();
            } catch (IOException e) {
                throw new ScanException(ScanException.ErrorCode.PARSE_ERROR,
                        "Spoon parsing failed: " + e.getMessage(), e);
            }
            long totalMs = (System.nanoTime() - start) / 1_000_000;

            // Rule checks
            long ruleStart = System.nanoTime();
            List<Issue> issues = ruleEngine.check(types);
            long ruleMs = (System.nanoTime() - ruleStart) / 1_000_000;

            sendJson(exchange, 200,
                    buildScanResult(pathStr, types, sequentialMs, concurrentMs, totalMs, threadsUsed, warnings,
                            issues, ruleMs));
        } catch (ScanException e) {
            System.err.println("[Scan failed] " + e.getCode() + ": " + e.getMessage());
            sendJson(exchange, 400, buildErrorJson(e));
        } catch (Exception e) {
            // Catch-all: any unexpected exception is returned as structured JSON instead of dropping the connection
            System.err.println("[Internal error] " + e);
            sendJson(exchange, 500, "{\"error\":{\"code\":\"INTERNAL_ERROR\","
                    + "\"label\":\"Internal error\",\"message\":\""
                    + jsonEscape(String.valueOf(e.getMessage())) + "\","
                    + "\"type\":\"" + e.getClass().getSimpleName() + "\"}}");
        }
    }

    /**
     * Validates the project path for a scan or an invoker lookup and returns it.
     * Each failure carries its own error code so the page can explain the reason.
     */
    private Path validateProjectPath(String pathStr) throws IOException {
        if (pathStr.isEmpty()) {
            throw new ScanException(ScanException.ErrorCode.PATH_EMPTY,
                    "Request parameter path is empty; enter the project path to scan");
        }
        Path path = Path.of(pathStr);
        if (!Files.exists(path)) {
            throw new ScanException(ScanException.ErrorCode.PATH_NOT_FOUND,
                    "Path does not exist: " + path.toAbsolutePath()
                            + " (check the spelling; the current working directory is "
                            + Path.of("").toAbsolutePath() + ")");
        }
        if (!Files.isDirectory(path)) {
            throw new ScanException(ScanException.ErrorCode.PATH_NOT_DIRECTORY,
                    "Path is not a directory: " + path.toAbsolutePath()
                            + " (pass the project root directory, not a file)");
        }
        if (!Files.isReadable(path)) {
            throw new ScanException(ScanException.ErrorCode.PATH_NOT_READABLE,
                    "No read permission for the directory: " + path.toAbsolutePath());
        }
        if (countJavaFiles(path) == 0) {
            throw new ScanException(ScanException.ErrorCode.NO_JAVA_FILES,
                    "No .java files found under: " + path.toAbsolutePath()
                            + " (the whole tree was scanned; pass the source root if sources live elsewhere)");
        }
        return path;
    }

    /**
     * POST /api/invoke — looks up a type by class name or file name in the Spoon
     * index of a project and returns its structure plus call relations.
     * The parsed index is cached per path and rebuilt when files change.
     */
    private void handleInvoke(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendText(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, String> form = parseForm(readBody(exchange));
            String pathStr = form.getOrDefault("path", "").trim();
            String query = form.getOrDefault("query", "").trim();

            Path path = validateProjectPath(pathStr);
            if (query.isEmpty()) {
                throw new ScanException(ScanException.ErrorCode.QUERY_EMPTY,
                        "Query is empty; enter a class name (OrderService) or a file name (OrderService.java)");
            }

            long start = System.nanoTime();
            Invoker invoker = new Invoker();
            String cacheKey = path.toAbsolutePath().normalize().toString();
            long fingerprint = Invoker.fingerprint(path);
            CachedIndex cached = indexCache.get(cacheKey);
            boolean cacheHit = cached != null && cached.fingerprint() == fingerprint;

            Invoker.Index index;
            if (cacheHit) {
                index = cached.index();
            } else {
                index = invoker.build(path);
                if (indexCache.size() >= MAX_CACHED_INDEXES) {
                    indexCache.clear();
                }
                indexCache.put(cacheKey, new CachedIndex(fingerprint, index));
            }

            List<Invoker.Match> matches = invoker.find(index, query);
            List<Invoker.Details> details = new ArrayList<>();
            for (Invoker.Match match : matches) {
                details.add(invoker.describe(index, match));
            }
            long queryMs = (System.nanoTime() - start) / 1_000_000;

            sendJson(exchange, 200, buildInvokeResult(pathStr, query, index, details, cacheHit, queryMs));
        } catch (ScanException e) {
            System.err.println("[Invoke failed] " + e.getCode() + ": " + e.getMessage());
            sendJson(exchange, 400, buildErrorJson(e));
        } catch (Exception e) {
            System.err.println("[Invoke internal error] " + e);
            sendJson(exchange, 500, "{\"error\":{\"code\":\"INTERNAL_ERROR\","
                    + "\"label\":\"Internal error\",\"message\":\""
                    + jsonEscape(String.valueOf(e.getMessage())) + "\","
                    + "\"type\":\"" + e.getClass().getSimpleName() + "\"}}");
        }
    }

    /**
     * GET /api/browse?path=... — lists subdirectories of the given directory with
     * .java file counts, used by the Browse button on the page. When path is empty
     * or missing, the user home directory is returned.
     */
    private void handleBrowse(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendText(exchange, 405, "Method Not Allowed");
                return;
            }
            Map<String, List<String>> params = parseQuery(exchange.getRequestURI().getRawQuery());
            String pathStr = params.getOrDefault("path", List.of()).stream().findFirst().orElse("").trim();

            Path dir;
            if (pathStr.isEmpty()) {
                dir = Path.of(System.getProperty("user.home"));
            } else {
                Path p = Path.of(pathStr);
                if (!Files.exists(p)) {
                    sendJson(exchange, 400, "{\"error\":{\"code\":\"PATH_NOT_FOUND\","
                            + "\"message\":\"" + jsonEscape("Path does not exist: " + pathStr) + "\"}}");
                    return;
                }
                if (!Files.isDirectory(p)) {
                    dir = p.getParent() != null ? p.getParent() : Path.of(".");
                } else {
                    dir = p;
                }
            }
            if (!Files.isReadable(dir)) {
                sendJson(exchange, 400, "{\"error\":{\"code\":\"PATH_NOT_READABLE\","
                        + "\"message\":\"" + jsonEscape("No read permission for the directory: " + dir) + "\"}}");
                return;
            }

            sendJson(exchange, 200, buildBrowseJson(dir));
        } catch (Exception e) {
            System.err.println("[Browse failed] " + e);
            sendJson(exchange, 500, "{\"error\":{\"code\":\"INTERNAL_ERROR\","
                    + "\"message\":\"" + jsonEscape(String.valueOf(e.getMessage())) + "\"}}");
        }
    }

    /** Builds the directory browsing JSON: current path and subdirectories (with project markers). */
    private String buildBrowseJson(Path dir) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"current\":\"").append(jsonEscape(dir.toAbsolutePath().toString())).append("\",");
        sb.append("\"parent\":\"");
        Path parent = dir.getParent();
        sb.append(jsonEscape(parent == null ? "" : parent.toAbsolutePath().toString()));
        sb.append("\",");

        record Entry(String name, String path, boolean dir2, int javaCount, boolean hasPomOrGradle) {}
        List<Entry> entries = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) {
                String name = child.getFileName() == null ? String.valueOf(child) : child.getFileName().toString();
                if (name.startsWith(".")) {
                    continue; // hide dotfiles/dot-directories
                }
                if (Files.isDirectory(child)) {
                    int javaCount = countJavaFilesQuietly(child);
                    boolean projectMarker = Files.exists(child.resolve("pom.xml"))
                            || Files.exists(child.resolve("build.gradle"))
                            || Files.exists(child.resolve("settings.gradle"));
                    entries.add(new Entry(name, child.toAbsolutePath().toString(), true, javaCount, projectMarker));
                }
            }
        } catch (IOException e) {
            // skip unreadable subdirectories
        }
        entries.sort((a, b) -> {
            // project directories (pom/gradle) first, then by name
            if (a.hasPomOrGradle != b.hasPomOrGradle) return a.hasPomOrGradle ? -1 : 1;
            return a.name.compareToIgnoreCase(b.name);
        });

        sb.append("\"directories\":[");
        List<String> items = new ArrayList<>();
        for (Entry e : entries) {
            StringBuilder item = new StringBuilder();
            item.append("{\"name\":\"").append(jsonEscape(e.name)).append("\",");
            item.append("\"path\":\"").append(jsonEscape(e.path)).append("\",");
            item.append("\"javaCount\":").append(e.javaCount).append(",");
            item.append("\"project\":").append(e.hasPomOrGradle).append("}");
            items.add(item.toString());
        }
        sb.append(String.join(", ", items));
        sb.append("]}");
        return sb.toString();
    }

    private static int countJavaFilesQuietly(Path dir) {
        try {
            return countJavaFiles(dir);
        } catch (Exception e) {
            return -1; // unreadable
        }
    }

    private static Map<String, List<String>> parseQuery(String rawQuery) {
        Map<String, List<String>> result = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            result.computeIfAbsent(URLDecoder.decode(key, StandardCharsets.UTF_8),
                            k -> new ArrayList<>())
                    .add(URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return result;
    }

    /** Builds the structured error JSON: code / label / message / cause chain. */
    private static String buildErrorJson(ScanException e) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"error\":{");
        sb.append("\"code\":\"").append(e.getCode().name()).append("\", ");
        sb.append("\"label\":\"").append(jsonEscape(e.getCode().getLabel())).append("\", ");
        sb.append("\"message\":\"").append(jsonEscape(e.getMessage())).append("\"");
        Throwable cause = e.getCause();
        if (cause != null) {
            sb.append(", \"causeType\":\"").append(cause.getClass().getSimpleName()).append("\"");
            sb.append(", \"causeMessage\":\"")
                    .append(jsonEscape(String.valueOf(cause.getMessage()))).append("\"");
        }
        sb.append("}}");
        return sb.toString();
    }

    /** Builds the scan result JSON: overview, timings, warnings, rule issues, classification, types, deps. */
    private String buildScanResult(String path, List<CtType<?>> types, long sequentialMs,
                                   long concurrentMs, long totalMs, int threadsUsed, List<String> warnings,
                                   List<Issue> issues, long ruleMs) {
        StringBuilder sb = new StringBuilder();
        sb.append("{");
        sb.append("\"path\":\"").append(jsonEscape(path)).append("\", ");
        sb.append("\"typeCount\":").append(types.size()).append(", ");
        sb.append("\"sequentialMs\":").append(sequentialMs).append(", ");
        sb.append("\"concurrentMs\":").append(concurrentMs).append(", ");
        sb.append("\"totalMs\":").append(totalMs).append(", ");
        sb.append("\"threadsUsed\":").append(threadsUsed).append(", ");

        // Rule check results
        sb.append("\"ruleMs\":").append(ruleMs).append(", ");
        sb.append("\"issueCount\":").append(issues.size()).append(", ");

        // Per-rule summary (with rule metadata)
        Map<String, Integer> byRule = ruleEngine.countByRule(issues);
        sb.append("\"ruleSummary\":[");
        List<String> ruleSummaries = new ArrayList<>();
        for (RuleEngine.RuleMeta meta : ruleEngine.getRules()) {
            int count = byRule.getOrDefault(meta.getId(), 0);
            StringBuilder r = new StringBuilder();
            r.append("{\"id\":\"").append(meta.getId()).append("\",");
            r.append("\"sonarKey\":\"").append(jsonEscape(meta.getSonarKey())).append("\",");
            r.append("\"name\":\"").append(jsonEscape(meta.getName())).append("\",");
            r.append("\"severity\":\"").append(meta.getSeverity()).append("\",");
            r.append("\"risk\":\"").append(jsonEscape(meta.getRisk())).append("\",");
            r.append("\"count\":").append(count).append("}");
            ruleSummaries.add(r.toString());
        }
        sb.append(String.join(", ", ruleSummaries));
        sb.append("], ");

        // Issue details
        sb.append("\"issues\":[");
        List<String> issueJsons = new ArrayList<>();
        for (Issue issue : issues) {
            RuleEngine.RuleMeta meta = ruleEngine.getRule(issue.getRuleId());
            StringBuilder i = new StringBuilder();
            i.append("{\"ruleId\":\"").append(issue.getRuleId()).append("\",");
            i.append("\"ruleName\":\"").append(jsonEscape(meta == null ? "" : meta.getName())).append("\",");
            i.append("\"severity\":\"").append(meta == null ? "UNKNOWN" : meta.getSeverity()).append("\",");
            i.append("\"sonarKey\":\"").append(jsonEscape(meta == null ? "" : meta.getSonarKey())).append("\",");
            i.append("\"type\":\"").append(jsonEscape(issue.getTypeName())).append("\",");
            i.append("\"method\":\"").append(jsonEscape(issue.getMethodName() == null ? "" : issue.getMethodName())).append("\",");
            i.append("\"line\":").append(issue.getLine()).append(",");
            i.append("\"message\":\"").append(jsonEscape(issue.getMessage())).append("\"}");
            issueJsons.add(i.toString());
        }
        sb.append(String.join(", ", issueJsons));
        sb.append("], ");

        // Scan warnings (skipped files and reasons)
        sb.append("\"warnings\":[");
        sb.append(warnings.stream().map(w -> "\"" + jsonEscape(w) + "\"")
                .collect(java.util.stream.Collectors.joining(", ")));
        sb.append("], ");

        // Classification
        Map<FileClassifier.Layer, List<CtType<?>>> byLayer = classifier.classifyByLayer(types);
        sb.append("\"layers\": {");
        boolean firstLayer = true;
        for (Map.Entry<FileClassifier.Layer, List<CtType<?>>> entry : byLayer.entrySet()) {
            if (entry.getValue().isEmpty()) {
                continue;
            }
            if (!firstLayer) {
                sb.append(", ");
            }
            firstLayer = false;
            sb.append("\"").append(entry.getKey().getLabel()).append("\": [");
            List<String> names = entry.getValue().stream().map(t -> "\"" + jsonEscape(t.getQualifiedName()) + "\"").toList();
            sb.append(String.join(", ", names));
            sb.append("]");
        }
        sb.append("}, ");

        // Type summary (name + kind + method count + field count)
        sb.append("\"types\": [");
        List<String> typeJson = new ArrayList<>();
        for (CtType<?> type : types) {
            StringBuilder t = new StringBuilder();
            t.append("{\"name\": \"").append(jsonEscape(type.getQualifiedName())).append("\", ");
            t.append("\"kind\": \"").append(classifier.kindOf(type)).append("\", ");
            t.append("\"test\": ").append(classifier.isTestCode(type)).append(", ");
            t.append("\"methods\": ").append(type.getMethods().size()).append(", ");
            t.append("\"fields\": ").append(type.getFields().size()).append("}");
            typeJson.add(t.toString());
        }
        sb.append(String.join(", ", typeJson));
        sb.append("], ");

        // Internal dependency graph
        Map<String, List<String>> internalDeps = new LinkedHashMap<>();
        for (CtType<?> type : types) {
            Set<String> internal = new java.util.HashSet<>();
            for (spoon.reflect.reference.CtTypeReference<?> ref : type.getReferencedTypes()) {
                String n = ref.getQualifiedName();
                boolean internalRef = types.stream().anyMatch(t -> t.getQualifiedName().equals(n));
                if (internalRef && !n.equals(type.getQualifiedName())) {
                    internal.add(n);
                }
            }
            if (!internal.isEmpty()) {
                internalDeps.put(type.getQualifiedName(), new ArrayList<>(internal));
            }
        }
        sb.append("\"internalDeps\": {");
        List<String> depEntries = new ArrayList<>();
        internalDeps.forEach((k, v) -> depEntries.add(
                "\"" + jsonEscape(k) + "\": [" + v.stream().map(s -> "\"" + jsonEscape(s) + "\"").collect(java.util.stream.Collectors.joining(", ")) + "]"));
        sb.append(String.join(", ", depEntries));
        sb.append("}");

        sb.append("}");
        return sb.toString();
    }

    /** Builds the invoker JSON: index/query timings plus one detail object per matched type. */
    private static String buildInvokeResult(String path, String query, Invoker.Index index,
                                            List<Invoker.Details> details, boolean cacheHit, long queryMs) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"path\": \"").append(jsonEscape(path)).append("\", ");
        sb.append("\"query\": \"").append(jsonEscape(query)).append("\", ");
        sb.append("\"typeCount\": ").append(index.getTypes().size()).append(", ");
        sb.append("\"indexMs\": ").append(index.getBuildMs()).append(", ");
        sb.append("\"queryMs\": ").append(queryMs).append(", ");
        sb.append("\"cached\": ").append(cacheHit).append(", ");
        sb.append("\"matchCount\": ").append(details.size()).append(", ");
        sb.append("\"warnings\": ").append(jsonStringArray(index.getWarnings())).append(", ");
        sb.append("\"matches\": [");
        List<String> matchJsons = new ArrayList<>();
        for (Invoker.Details detail : details) {
            matchJsons.add(buildMatchedTypeJson(detail));
        }
        sb.append(String.join(", ", matchJsons));
        sb.append("]}");
        return sb.toString();
    }

    /** Builds one matched type: identity, structure, calls out, callers, references. */
    private static String buildMatchedTypeJson(Invoker.Details detail) {
        StringBuilder t = new StringBuilder();
        t.append("{\"name\": \"").append(jsonEscape(detail.name)).append("\", ");
        t.append("\"simpleName\": \"").append(jsonEscape(simpleNameOf(detail.name))).append("\", ");
        t.append("\"kind\": \"").append(jsonEscape(detail.kind)).append("\", ");
        t.append("\"layer\": \"").append(jsonEscape(detail.layer)).append("\", ");
        t.append("\"test\": ").append(detail.test).append(", ");
        t.append("\"file\": \"").append(jsonEscape(detail.file)).append("\", ");
        t.append("\"matchKind\": \"").append(jsonEscape(detail.matchKind)).append("\", ");
        t.append("\"annotations\": ").append(jsonStringArray(detail.annotations)).append(", ");
        t.append("\"extends\": \"").append(jsonEscape(detail.superClass)).append("\", ");
        t.append("\"implements\": ").append(jsonStringArray(detail.interfaces)).append(", ");

        List<String> fields = new ArrayList<>();
        for (Invoker.FieldInfo field : detail.fields) {
            fields.add("{\"name\": \"" + jsonEscape(field.name())
                    + "\", \"type\": \"" + jsonEscape(field.type())
                    + "\", \"line\": " + field.line()
                    + ", \"annotations\": " + jsonStringArray(field.annotations()) + "}");
        }
        t.append("\"fields\": [").append(String.join(", ", fields)).append("], ");

        List<String> methods = new ArrayList<>();
        for (Invoker.MethodInfo method : detail.methods) {
            methods.add("{\"signature\": \"" + jsonEscape(method.signature())
                    + "\", \"name\": \"" + jsonEscape(method.name())
                    + "\", \"returnType\": \"" + jsonEscape(method.returnType())
                    + "\", \"line\": " + method.line()
                    + ", \"declared\": " + method.declared()
                    + ", \"calls\": " + method.calls()
                    + ", \"annotations\": " + jsonStringArray(method.annotations()) + "}");
        }
        t.append("\"methods\": [").append(String.join(", ", methods)).append("], ");

        t.append("\"callsOut\": ").append(buildCallEdgesJson(detail.callsOut)).append(", ");
        t.append("\"calledBy\": ").append(buildCallEdgesJson(detail.calledBy)).append(", ");
        t.append("\"references\": ").append(jsonStringArray(detail.references));
        t.append("}");
        return t.toString();
    }

    /** Builds a call-edge array; both directions share the same shape (from/to). */
    private static String buildCallEdgesJson(List<Invoker.Edge> edges) {
        List<String> items = new ArrayList<>();
        for (Invoker.Edge edge : edges) {
            items.add("{\"from\": \"" + jsonEscape(edge.fromType())
                    + "\", \"fromMethod\": \"" + jsonEscape(edge.fromMethod())
                    + "\", \"to\": \"" + jsonEscape(edge.toType())
                    + "\", \"toMethod\": \"" + jsonEscape(edge.toMethod())
                    + "\", \"kind\": \"" + jsonEscape(edge.kind())
                    + "\", \"line\": " + edge.line() + "}");
        }
        return "[" + String.join(", ", items) + "]";
    }

    private static String simpleNameOf(String qualifiedName) {
        int idx = qualifiedName.lastIndexOf('.');
        return idx < 0 ? qualifiedName : qualifiedName.substring(idx + 1);
    }

    private static String jsonStringArray(List<String> values) {
        return "[" + values.stream().map(value -> "\"" + jsonEscape(value) + "\"")
                .collect(java.util.stream.Collectors.joining(", ")) + "]";
    }

    /** Resolves the concurrent-scan thread count (mirrors JavaFileReader logic). */
    private static int resolveThreads(int requested, int fileCount) {
        int threads = requested > 0 ? requested : Math.min(Runtime.getRuntime().availableProcessors(), 8);
        return Math.max(1, Math.min(threads, Math.max(1, fileCount)));
    }

    private static int countJavaFiles(Path directory) throws IOException {
        try (java.util.stream.Stream<Path> walk = Files.walk(directory)) {
            return (int) walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .count();
        }
    }

    private static byte[] readIndexHtml() throws IOException {
        try (var in = ScanServer.class.getResourceAsStream("/scan.html")) {
            if (in == null) {
                return "<h1>scan.html not found</h1>".getBytes(StandardCharsets.UTF_8);
            }
            return in.readAllBytes();
        }
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> result = new HashMap<>();
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            result.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return result;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String jsonEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static void sendText(HttpExchange exchange, int status, String text) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }
}
