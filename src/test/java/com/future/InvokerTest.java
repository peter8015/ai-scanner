/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link Invoker}: lookup by class name and file name, and the
 * call relations derived from Spoon invocations.
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
class InvokerTest {

    @RegisterExtension
    static final TimingExtension TIMING = new TimingExtension();

    @TempDir
    Path tempDir;

    private final Invoker invoker = new Invoker();
    private Invoker.Index index;

    @BeforeEach
    void buildIndex() throws IOException {
        Path pkg = tempDir.resolve("app");
        Files.createDirectories(pkg);

        Files.writeString(pkg.resolve("OrderRepository.java"), """
                package app;

                public class OrderRepository {
                    public String load(String id) { return id; }
                    public void store(String id) { helper(); }
                    private void helper() { }
                }
                """);

        Files.writeString(pkg.resolve("OrderService.java"), """
                package app;

                public class OrderService {
                    private final OrderRepository repository = new OrderRepository();

                    public String find(String id) {
                        return repository.load(id);
                    }

                    public void save(String id) {
                        repository.store(id);
                    }
                }
                """);

        Files.writeString(pkg.resolve("OrderController.java"), """
                package app;

                public class OrderController {
                    private final OrderService service = new OrderService();

                    public String get(String id) {
                        return service.find(id);
                    }
                }
                """);

        index = invoker.build(tempDir);
    }

    @Test
    void shouldIndexAllTypesAndCalls() {
        assertEquals(3, index.getTypes().size());
        assertTrue(index.getBuildMs() >= 0);
    }

    @Test
    void shouldFindTypeBySimpleClassName() {
        List<Invoker.Match> matches = invoker.find(index, "OrderService");

        assertEquals(1, matches.size());
        assertEquals("app.OrderService", matches.get(0).type().getQualifiedName());
        assertEquals("class name", matches.get(0).matchKind());
    }

    @Test
    void shouldFindTypeByQualifiedName() {
        List<Invoker.Match> matches = invoker.find(index, "app.OrderController");

        assertEquals(1, matches.size());
        assertEquals("app.OrderController", matches.get(0).type().getQualifiedName());
        assertEquals("qualified name", matches.get(0).matchKind());
    }

    @Test
    void shouldFindTypeByFileName() {
        List<Invoker.Match> matches = invoker.find(index, "OrderRepository.java");

        assertEquals(1, matches.size());
        assertEquals("app.OrderRepository", matches.get(0).type().getQualifiedName());
        assertEquals("file name", matches.get(0).matchKind());
        assertTrue(matches.get(0).type().getPosition() != null);
    }

    @Test
    void shouldReturnEmptyListForUnknownName() {
        assertTrue(invoker.find(index, "DoesNotExistAnywhere").isEmpty());
        assertTrue(invoker.find(index, "   ").isEmpty());
    }

    @Test
    void shouldReportOutgoingCalls() {
        Invoker.Details details = describe("OrderService");

        assertEquals("service", details.layer);
        assertEquals(1, details.fields.size());
        assertFalse(details.callsOut.isEmpty(), "OrderService calls OrderRepository");

        List<Invoker.Edge> loads = details.callsOut.stream()
                .filter(edge -> edge.toType().equals("app.OrderRepository")
                        && edge.toMethod().startsWith("load"))
                .toList();
        assertEquals(1, loads.size(), "one call to repository.load(String): " + details.callsOut);
        assertEquals("invoke", loads.get(0).kind());
        assertTrue(loads.get(0).fromMethod().startsWith("find"));
        assertTrue(loads.get(0).line() > 0);
    }

    @Test
    void shouldReportIncomingCallers() {
        Invoker.Details repository = describe("OrderRepository");

        List<Invoker.Edge> storeCalls = repository.calledBy.stream()
                .filter(edge -> edge.fromType().equals("app.OrderService")
                        && edge.toMethod().startsWith("store"))
                .toList();
        assertEquals(1, storeCalls.size(), "OrderService calls store: " + repository.calledBy);
        assertTrue(storeCalls.get(0).fromMethod().startsWith("save"));

        Invoker.Details service = describe("OrderService");
        assertTrue(service.calledBy.stream()
                        .anyMatch(edge -> edge.fromType().equals("app.OrderController")),
                "OrderController calls OrderService: " + service.calledBy);
        assertTrue(service.references.contains("app.OrderRepository"),
                "field/parameter references include OrderRepository: " + service.references);
    }

    @Test
    void shouldReportStructuresAndConstructors() {
        Invoker.Details controller = describe("OrderController");

        assertEquals("app.OrderController", controller.name);
        assertEquals("class", controller.kind);
        assertEquals("controller", controller.layer);
        assertTrue(controller.file.endsWith("OrderController.java"), controller.file);
        assertTrue(controller.methods.stream().anyMatch(m -> m.signature().startsWith("get(") && m.declared()));
        // `new OrderService()` is a constructor call to another project type
        assertTrue(controller.callsOut.stream()
                        .anyMatch(edge -> edge.kind().equals("new")
                                && edge.toType().equals("app.OrderService")),
                "constructor edge missing: " + controller.callsOut);
    }

    @Test
    void shouldAttributeCallsFromLocalAnonymousAndLambdaBodies() throws IOException {
        Path dir = tempDir.resolve("nested");
        Path pkg = dir.resolve("app");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Target.java"),
                "package app;\npublic class Target { public void ping() { } }");
        Files.writeString(pkg.resolve("Outer.java"), """
                package app;

                public class Outer {
                    private final Target target = new Target();

                    public void withLocal() {
                        class Local {
                            void go() { target.ping(); }
                        }
                        new Local().go();
                    }

                    public Runnable withAnonymous() {
                        return new Runnable() {
                            @Override public void run() { target.ping(); }
                        };
                    }

                    public Runnable withLambda() {
                        return () -> target.ping();
                    }
                }
                """);

        Invoker.Index nestedIndex = invoker.build(dir);
        List<Invoker.Match> matches = invoker.find(nestedIndex, "Target.java");
        assertEquals(1, matches.size());
        Invoker.Details target = invoker.describe(nestedIndex, matches.get(0));

        List<Invoker.Edge> pings = target.calledBy.stream()
                .filter(edge -> edge.toMethod().startsWith("ping")).toList();
        assertEquals(3, pings.size(), "local, anonymous and lambda bodies all call ping: " + target.calledBy);
        assertTrue(pings.stream().allMatch(edge -> edge.fromType().equals("app.Outer")),
                "calls are attributed to the enclosing named type: " + pings);
    }

    @Test
    void shouldDetectChangedFilesViaFingerprint() throws IOException {
        long before = Invoker.fingerprint(tempDir);

        Files.writeString(tempDir.resolve("app/Extra.java"), "package app;\\nclass Extra { }");

        assertFalse(before == Invoker.fingerprint(tempDir), "fingerprint should change after edits");
    }

    private Invoker.Details describe(String query) {
        List<Invoker.Match> matches = invoker.find(index, query);
        assertEquals(1, matches.size(), "expected exactly one match for " + query);
        return invoker.describe(index, matches.get(0));
    }
}
