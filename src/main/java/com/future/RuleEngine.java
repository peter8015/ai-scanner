/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import spoon.reflect.declaration.CtType;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Rule engine: reads rule metadata from the rule document (rules.json),
 * runs the corresponding detectors over each parsed type during a scan,
 * and produces the issue list.
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
public class RuleEngine {

    /** Rule metadata (from the rule document). */
    public static class RuleMeta {
        private final String id;
        private final String sonarKey;
        private final String name;
        private final String severity;
        private final String description;
        private final String risk;

        public RuleMeta(String id, String sonarKey, String name, String severity,
                        String description, String risk) {
            this.id = id;
            this.sonarKey = sonarKey;
            this.name = name;
            this.severity = severity;
            this.description = description;
            this.risk = risk;
        }

        public String getId() { return id; }
        public String getSonarKey() { return sonarKey; }
        public String getName() { return name; }
        public String getSeverity() { return severity; }
        public String getDescription() { return description; }
        public String getRisk() { return risk; }
    }

    private final Map<String, RuleMeta> rules = new LinkedHashMap<>();
    private final Map<String, BiConsumer<CtType<?>, List<Issue>>> detectors = new LinkedHashMap<>();

    public RuleEngine() {
        loadRulesFromDoc();
        registerDetectors();
    }

    /** Loads the rule document from rules.json on the classpath (lightweight parsing, zero dependencies). */
    private void loadRulesFromDoc() {
        try (InputStream in = RuleEngine.class.getResourceAsStream("/rules.json")) {
            if (in == null) {
                throw new IllegalStateException("Rule document rules.json not found");
            }
            String json = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            parseRules(json);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load rule document: " + e.getMessage(), e);
        }
    }

    /** Lightweight parser for rule objects inside the rules array of rules.json (no JSON library). */
    private void parseRules(String json) {
        // Extract the objects inside the "rules": [ ... ] array
        int rulesIdx = json.indexOf("\"rules\"");
        if (rulesIdx < 0) {
            throw new IllegalStateException("Rule document is missing the rules field");
        }
        String body = json.substring(json.indexOf('[', rulesIdx) + 1, json.lastIndexOf(']'));
        int depth = 0;
        int start = -1;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '{') {
                if (depth == 0) {
                    start = i;
                }
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && start >= 0) {
                    String obj = body.substring(start, i + 1);
                    rules.put(field(obj, "id"), new RuleMeta(
                            field(obj, "id"),
                            field(obj, "sonarKey"),
                            field(obj, "name"),
                            field(obj, "severity"),
                            field(obj, "description"),
                            field(obj, "risk")));
                    start = -1;
                }
            }
        }
    }

    /** Extracts a string field value from a JSON object fragment. */
    private static String field(String obj, String key) {
        String needle = "\"" + key + "\"";
        int keyIdx = obj.indexOf(needle);
        if (keyIdx < 0) {
            return "";
        }
        int colon = obj.indexOf(':', keyIdx + needle.length());
        int open = obj.indexOf('"', colon);
        int close = open + 1;
        StringBuilder sb = new StringBuilder();
        while (close < obj.length()) {
            char c = obj.charAt(close);
            if (c == '\\' && close + 1 < obj.length()) {
                sb.append(obj.charAt(close + 1));
                close += 2;
                continue;
            }
            if (c == '"') {
                break;
            }
            sb.append(c);
            close++;
        }
        return sb.toString();
    }

    /** Registers the rule ID -> detector mapping. */
    private void registerDetectors() {
        detectors.put("R1", Detectors::detectResourceLeak);
        detectors.put("R2", Detectors::detectNullDereference);
        detectors.put("R3", Detectors::detectSqlInjection);
        detectors.put("R4", Detectors::detectHardcodedCredentials);
        detectors.put("R5", Detectors::detectEmptyCatch);
        detectors.put("R6", Detectors::detectUnsafeDeserialization);
        detectors.put("R7", Detectors::detectWeakCrypto);
        detectors.put("R8", Detectors::detectPathTraversal);
        detectors.put("R9", Detectors::detectThreadSafety);
        detectors.put("R10", Detectors::detectSsrf);
    }

    /** Returns all rule metadata from the rule document. */
    public List<RuleMeta> getRules() {
        return new ArrayList<>(rules.values());
    }

    public RuleMeta getRule(String id) {
        return rules.get(id);
    }

    /**
     * Runs all rules over the parsed types and returns the issue list
     * (sorted by type, then rule).
     */
    public List<Issue> check(List<CtType<?>> types) {
        List<Issue> issues = new ArrayList<>();
        for (CtType<?> type : types) {
            for (Map.Entry<String, BiConsumer<CtType<?>, List<Issue>>> entry : detectors.entrySet()) {
                List<Issue> found = new ArrayList<>();
                try {
                    entry.getValue().accept(type, found);
                } catch (Exception e) {
                    // A failing rule does not affect the other rules
                    found.add(new Issue(entry.getKey(), type, null,
                            "[Rule execution error] " + e.getMessage(), -1));
                }
                issues.addAll(found);
            }
        }
        issues.sort((a, b) -> {
            int byType = a.getTypeName().compareToIgnoreCase(b.getTypeName());
            if (byType != 0) {
                return byType;
            }
            return a.getRuleId().compareToIgnoreCase(b.getRuleId());
        });
        return issues;
    }

    /** Groups counts by rule ID. */
    public Map<String, Integer> countByRule(List<Issue> issues) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Issue issue : issues) {
            counts.merge(issue.getRuleId(), 1, Integer::sum);
        }
        return counts;
    }

    /** Groups counts by severity (BLOCKER/CRITICAL/...). */
    public Map<String, Integer> countBySeverity(List<Issue> issues) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Issue issue : issues) {
            RuleMeta meta = rules.get(issue.getRuleId());
            String severity = meta == null ? "UNKNOWN" : meta.getSeverity();
            counts.merge(severity, 1, Integer::sum);
        }
        return counts;
    }
}
