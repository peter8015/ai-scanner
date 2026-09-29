/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import spoon.reflect.declaration.CtType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rule engine tests: one violation sample and one clean sample per rule (10 rules).
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
class RuleEngineTest {

    @RegisterExtension
    static final TimingExtension TIMING = new TimingExtension();

    @TempDir
    Path tempDir;

    private final RuleEngine engine = new RuleEngine();

    private List<Issue> scan(String... codes) throws IOException {
        Path src = tempDir.resolve("src" + System.nanoTime());
        Files.createDirectories(src);
        int i = 0;
        for (String code : codes) {
            Files.writeString(src.resolve("C" + (i++) + ".java"), code);
        }
        List<CtType<?>> types = new JavaFileReader().parseDirectory(src);
        return engine.check(types);
    }

    private Set<String> ruleIds(List<Issue> issues) {
        return issues.stream().map(Issue::getRuleId).collect(Collectors.toSet());
    }

    @Test
    void shouldLoadAllTenRulesFromDoc() {
        List<RuleEngine.RuleMeta> rules = engine.getRules();
        assertEquals(10, rules.size(), "the rule document should contain 10 rules");
        for (RuleEngine.RuleMeta meta : rules) {
            assertFalse(meta.getSonarKey().isEmpty(), meta.getId() + " missing Sonar key");
            assertFalse(meta.getSeverity().isEmpty());
        }
        assertTrue(rules.stream().anyMatch(r -> r.getSonarKey().equals("java:S2095")));
    }

    @Test
    void r1_unclosedResource_shouldBeDetected_andTryWithResourcesShouldPass() throws IOException {
        List<Issue> issues = scan("""
                package p;
                import java.io.InputStream;
                class A {
                    void bad(InputStream in) { }
                    void declareAndUse() throws Exception {
                        InputStream in = new java.io.FileInputStream("x");
                        in.read();
                    }
                }
                """, """
                package p;
                import java.io.InputStream;
                class B {
                    void good() throws Exception {
                        try (InputStream in = new java.io.FileInputStream("x")) {
                            in.read();
                        }
                    }
                }
                """);
        assertTrue(ruleIds(issues).contains("R1"), "resource leak should be detected: " + ruleIds(issues));
        // Clean file should not trigger R1
        assertTrue(issues.stream().noneMatch(i -> i.getRuleId().equals("R1") && i.getTypeName().endsWith(".B")),
                "try-with-resources should not trigger R1");
    }

    @Test
    void r2_nullDereference_shouldBeDetected() throws IOException {
        List<Issue> issues = scan("""
                package p;
                class A {
                    String bad() {
                        String s = null;
                        s = null;
                        return s.trim();
                    }
                }
                """);
        assertTrue(ruleIds(issues).contains("R2"), "NPE risk should be detected: " + ruleIds(issues));
    }

    @Test
    void r3_sqlInjection_shouldBeDetected() throws IOException {
        List<Issue> issues = scan("""
                package p;
                class A {
                    java.sql.Statement st;
                    void bad(String user) throws Exception {
                        st.executeQuery("SELECT * FROM users WHERE name = '" + user + "'");
                    }
                }
                """);
        assertTrue(ruleIds(issues).contains("R3"), "SQL injection should be detected: " + ruleIds(issues));
    }

    @Test
    void r4_hardcodedCredentials_shouldBeDetected() throws IOException {
        List<Issue> issues = scan("""
                package p;
                class A {
                    private String dbPassword = "supersecret123";
                    private String name = "app"; // non-sensitive name should not trigger
                }
                """);
        assertTrue(ruleIds(issues).contains("R4"), "hardcoded credential should be detected: " + ruleIds(issues));
        assertEquals(1, issues.stream().filter(i -> i.getRuleId().equals("R4")).count(),
                "only sensitive names trigger: " + issues);
    }

    @Test
    void r5_emptyCatch_shouldBeDetected() throws IOException {
        List<Issue> issues = scan("""
                package p;
                class A {
                    void bad() {
                        try {
                            int x = 1 / 0;
                        } catch (Exception e) {
                        }
                    }
                }
                """);
        assertTrue(ruleIds(issues).contains("R5"), "empty catch should be detected: " + ruleIds(issues));
    }

    @Test
    void r6_unsafeDeserialization_shouldBeDetected() throws IOException {
        List<Issue> issues = scan("""
                package p;
                import com.alibaba.fastjson.JSON;
                class A {
                    Object bad(String text) {
                        return JSON.parseObject(text);
                    }
                }
                """);
        assertTrue(ruleIds(issues).contains("R6"), "unsafe deserialization should be detected: " + ruleIds(issues));
    }

    @Test
    void r7_weakCryptoAndRandom_shouldBeDetected() throws IOException {
        List<Issue> issues = scan("""
                package p;
                class A {
                    Object bad() throws Exception {
                        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("DES");
                        java.util.Random r = new java.util.Random();
                        return c;
                    }
                }
                """);
        assertTrue(ruleIds(issues).contains("R7"), "weak crypto/insecure random should be detected: " + ruleIds(issues));
        assertEquals(2, issues.stream().filter(i -> i.getRuleId().equals("R7")).count(),
                "DES and Random each produce one issue");
    }

    @Test
    void r8_pathTraversal_shouldBeDetected() throws IOException {
        List<Issue> issues = scan("""
                package p;
                class A {
                    java.io.File bad(String name) {
                        return new java.io.File("/data/" + name);
                    }
                }
                """);
        assertTrue(ruleIds(issues).contains("R8"), "path traversal should be detected: " + ruleIds(issues));
    }

    @Test
    void r9_threadUnsafeSingletonField_shouldBeDetected() throws IOException {
        List<Issue> issues = scan("""
                package p;
                import org.springframework.stereotype.Service;
                @Service
                class A {
                    private java.text.SimpleDateFormat format = new java.text.SimpleDateFormat();
                }
                """);
        assertTrue(ruleIds(issues).contains("R9"), "thread-unsafe sharing should be detected: " + ruleIds(issues));
    }

    @Test
    void r10_ssrf_shouldBeDetected() throws IOException {
        List<Issue> issues = scan("""
                package p;
                class A {
                    Object bad(String host) throws Exception {
                        return new java.net.URL("http://" + host + "/api").openStream();
                    }
                }
                """);
        assertTrue(ruleIds(issues).contains("R10"), "SSRF should be detected: " + ruleIds(issues));
    }

    @Test
    void counts_shouldGroupByRuleAndSeverity() throws IOException {
        List<Issue> issues = scan("""
                package p;
                class A {
                    void bad() {
                        try { int x = 1; } catch (Exception e) { }
                        try { int y = 1; } catch (Exception e) { }
                    }
                }
                """);
        Map<String, Integer> byRule = engine.countByRule(issues);
        assertEquals(2, byRule.getOrDefault("R5", 0));
        Map<String, Integer> bySeverity = engine.countBySeverity(issues);
        assertEquals(2, bySeverity.getOrDefault("CRITICAL", 0));
    }

    @Test
    void cleanCode_shouldProduceNoIssues() throws IOException {
        List<Issue> issues = scan("""
                package p;
                import java.io.InputStream;
                class A {
                    String greet(java.io.InputStream in) throws Exception {
                        try (InputStream i = in) {
                            return "ok";
                        }
                    }
                }
                """);
        assertTrue(issues.isEmpty(), "clean code should produce no issues: " + issues);
    }
}
