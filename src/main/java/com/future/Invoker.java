/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import spoon.reflect.code.CtConstructorCall;
import spoon.reflect.code.CtExpression;
import spoon.reflect.code.CtInvocation;
import spoon.reflect.declaration.CtAnnotation;
import spoon.reflect.declaration.CtElement;
import spoon.reflect.declaration.CtExecutable;
import spoon.reflect.declaration.CtField;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtType;
import spoon.reflect.reference.CtExecutableReference;
import spoon.reflect.reference.CtTypeReference;
import spoon.reflect.visitor.filter.TypeFilter;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Invoker: looks up Spoon-parsed types by class name or file name and reports
 * their call relations.
 *
 * <p>Two halves:
 * <ol>
 *   <li><b>Index</b> — parses a project once, then keeps every type plus the
 *       call edges between project types in both directions (calls / callers).</li>
 *   <li><b>Lookup</b> — resolves a query (fully-qualified name, simple class name,
 *       {@code X.java}, or a path fragment) to the matching types and renders a
 *       read-only {@link Details} view for the JSON API.</li>
 * </ol>
 *
 * <p>Edges are collected from method invocations and constructor calls, so they
 * describe who calls whom inside the project; {@code extends}/{@code implements}
 * and referenced types are reported with the type details. Parsing runs with
 * {@code NoClasspath}, which still resolves the declaring type of a call from
 * imports and declared variable types.
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
public class Invoker {

    /** Maximum number of matched types returned for one query. */
    private static final int MAX_MATCHES = 40;

    private static final Comparator<Edge> EDGE_ORDER =
            Comparator.comparing(Edge::toType, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Edge::toMethod, Comparator.nullsLast(String::compareTo))
                    .thenComparingInt(Edge::line);

    private final FileClassifier classifier = new FileClassifier();

    /** A directed call edge between two project types. */
    public record Edge(String fromType, String fromMethod, String toType, String toMethod, String kind, int line) {
    }

    /** A query hit: the matched type, why it matched, and how strong the match is (lower is better). */
    public record Match(CtType<?> type, String matchKind, int rank) {
    }

    /** A field of the matched type. */
    public record FieldInfo(String name, String type, int line, List<String> annotations) {
    }

    /** A method of the matched type. */
    public record MethodInfo(String signature, String name, String returnType, int line,
                             boolean declared, int calls, List<String> annotations) {
    }

    /** Read-only view of one matched type, ready for JSON serialization. */
    public static final class Details {
        public String name;
        public String kind;
        public String layer;
        public boolean test;
        public String file;
        public String matchKind;
        public List<String> annotations = List.of();
        public String superClass = "";
        public List<String> interfaces = List.of();
        public List<FieldInfo> fields = List.of();
        public List<MethodInfo> methods = List.of();
        public List<Edge> callsOut = List.of();
        public List<Edge> calledBy = List.of();
        public List<String> references = List.of();
    }

    /**
     * Project index: all parsed types plus internal call edges in both directions.
     */
    public static final class Index {

        private final List<CtType<?>> types;
        private final Map<String, CtType<?>> byQualifiedName;
        private final Map<String, List<Edge>> outgoing;
        private final Map<String, List<Edge>> incoming;
        private final long buildMs;
        private final List<String> warnings;

        private Index(List<CtType<?>> types, Map<String, CtType<?>> byQualifiedName,
                      Map<String, List<Edge>> outgoing, Map<String, List<Edge>> incoming,
                      long buildMs, List<String> warnings) {
            this.types = types;
            this.byQualifiedName = byQualifiedName;
            this.outgoing = outgoing;
            this.incoming = incoming;
            this.buildMs = buildMs;
            this.warnings = warnings;
        }

        public List<CtType<?>> getTypes() {
            return types;
        }

        public Map<String, CtType<?>> getByQualifiedName() {
            return byQualifiedName;
        }

        /** Outgoing edges of a type (what it calls). */
        public List<Edge> callsOf(String qualifiedName) {
            return outgoing.getOrDefault(qualifiedName, List.of());
        }

        /** Incoming edges of a type (who calls it). */
        public List<Edge> callersOf(String qualifiedName) {
            return incoming.getOrDefault(qualifiedName, List.of());
        }

        /** Time spent parsing and indexing, in milliseconds. */
        public long getBuildMs() {
            return buildMs;
        }

        public List<String> getWarnings() {
            return warnings;
        }
    }

    /**
     * A cheap change signature for a project directory (paths, sizes and mtimes),
     * used to decide whether a cached index is still valid without re-parsing.
     */
    public static long fingerprint(Path directory) throws IOException {
        long hash = 17L;
        for (Path file : JavaFileReader.listJavaFiles(directory)) {
            hash = hash * 31L + file.toString().hashCode();
            hash = hash * 31L + Files.getLastModifiedTime(file).toMillis();
            hash = hash * 31L + Files.size(file);
        }
        return hash;
    }

    /**
     * Parses the project and builds the call index.
     */
    public Index build(Path directory) throws IOException {
        long start = System.nanoTime();
        JavaFileReader.ScanResult result = new JavaFileReader().parseDirectoryConcurrentDetailed(directory, 0, 0);

        List<CtType<?>> types = result.getTypes();
        Map<String, CtType<?>> byName = new LinkedHashMap<>();
        for (CtType<?> type : types) {
            byName.putIfAbsent(type.getQualifiedName(), type);
        }

        List<Edge> edges = new ArrayList<>();
        for (CtType<?> type : types) {
            if (type.getDeclaringType() != null) {
                continue; // nested types are visited together with their outer type
            }
            collectEdges(type, byName.keySet(), edges);
        }

        Map<String, List<Edge>> outgoing = new LinkedHashMap<>();
        Map<String, List<Edge>> incoming = new LinkedHashMap<>();
        for (String name : byName.keySet()) {
            outgoing.put(name, new ArrayList<>());
            incoming.put(name, new ArrayList<>());
        }
        Set<String> seen = new HashSet<>();
        for (Edge edge : edges) {
            String key = edge.fromType() + '|' + edge.fromMethod() + '|' + edge.toType()
                    + '|' + edge.toMethod() + '|' + edge.line();
            if (!seen.add(key)) {
                continue;
            }
            outgoing.get(edge.fromType()).add(edge);
            incoming.get(edge.toType()).add(edge);
        }
        outgoing.values().forEach(list -> list.sort(EDGE_ORDER));
        incoming.values().forEach(list -> list.sort(EDGE_ORDER));

        long buildMs = (System.nanoTime() - start) / 1_000_000;
        return new Index(types, byName, outgoing, incoming, buildMs, result.getWarnings());
    }

    /** Collects invocation and constructor-call edges declared inside a top-level type. */
    private void collectEdges(CtType<?> root, Set<String> internalNames, List<Edge> edges) {
        List<CtElement> calls = new ArrayList<>();
        calls.addAll(root.getElements(new TypeFilter<>(CtInvocation.class)));
        calls.addAll(root.getElements(new TypeFilter<>(CtConstructorCall.class)));

        for (CtElement element : calls) {
            String toType;
            String toMethod;
            String kind;
            if (element instanceof CtInvocation<?> invocation) {
                CtExecutableReference<?> reference = invocation.getExecutable();
                toType = declaringTypeName(reference, invocation.getTarget());
                toMethod = reference == null ? "?" : reference.getSignature();
                kind = "invoke";
            } else if (element instanceof CtConstructorCall<?> constructorCall) {
                toType = constructorCall.getType() == null ? null : constructorCall.getType().getQualifiedName();
                if (toType == null || toType.isEmpty()) {
                    toType = declaringTypeName(constructorCall.getExecutable(), null);
                }
                toMethod = "<init>";
                kind = "new";
            } else {
                continue;
            }

            if (toType == null || toType.isEmpty() || "<nulltype>".equals(toType)
                    || !internalNames.contains(toType)) {
                continue; // external (JDK / third-party) call: not part of the project graph
            }
            String fromType = ownerOf(element, root);
            if (!internalNames.contains(fromType)) {
                fromType = root.getQualifiedName(); // local/anonymous class: attribute to its outer type
            }
            if (toType.equals(fromType)) {
                continue; // self-recursion is not a class-to-class relation
            }
            String fromMethod = enclosingExecutable(element);
            edges.add(new Edge(fromType, fromMethod, toType, toMethod, kind, lineOf(element)));
        }
    }

    /** Resolves the declaring type of a call, falling back to the target expression's type. */
    private static String declaringTypeName(CtExecutableReference<?> reference, CtExpression<?> target) {
        if (reference != null) {
            CtTypeReference<?> declaring = reference.getDeclaringType();
            if (declaring != null) {
                String name = declaring.getQualifiedName();
                if (name != null && !name.isEmpty()) {
                    return name;
                }
                CtType<?> declaration = declaring.getTypeDeclaration();
                if (declaration != null) {
                    String declaredName = declaration.getQualifiedName();
                    if (declaredName != null && !declaredName.isEmpty()) {
                        return declaredName;
                    }
                }
            }
        }
        if (target != null && target.getType() != null) {
            String name = target.getType().getQualifiedName();
            if (name != null && !name.isEmpty()) {
                return name;
            }
        }
        return null;
    }

    /** Nearest named enclosing type (anonymous classes fall back to their outer type). */
    private static String ownerOf(CtElement element, CtType<?> root) {
        CtType<?> owner = element.getParent(CtType.class);
        while (owner != null && (owner.getQualifiedName() == null || owner.getQualifiedName().isEmpty())) {
            owner = owner.getDeclaringType();
        }
        return owner == null ? root.getQualifiedName() : owner.getQualifiedName();
    }

    /** Signature of the method or constructor containing the call. */
    private static String enclosingExecutable(CtElement element) {
        CtExecutable<?> executable = element.getParent(CtExecutable.class);
        return executable == null ? "(initializer)" : executable.getSignature();
    }

    private static int lineOf(CtElement element) {
        return element.getPosition() != null && element.getPosition().isValidPosition()
                ? element.getPosition().getLine() : -1;
    }

    /**
     * Resolves a query to project types. Matches, best first: exact qualified name,
     * simple class name, package suffix, file name ({@code X.java}) or path fragment,
     * then a substring match on the simple name.
     */
    public List<Match> find(Index index, String query) {
        String text = query == null ? "" : query.trim();
        if (text.isEmpty()) {
            return List.of();
        }
        boolean fileQuery = text.toLowerCase(Locale.ROOT).endsWith(".java");
        String base = fileQuery ? text.substring(0, text.length() - 5) : text;
        String baseLower = base.toLowerCase(Locale.ROOT);
        String fileProbe = (baseLower.endsWith(".java") ? baseLower : baseLower + ".java");

        List<Match> matches = new ArrayList<>();
        for (CtType<?> type : index.getTypes()) {
            String qualifiedName = type.getQualifiedName();
            String simpleName = type.getSimpleName();
            String file = fileOf(type);
            String fileName = file.isEmpty() ? "" : file.substring(file.lastIndexOf('/') + 1);
            String qualifiedLower = qualifiedName.toLowerCase(Locale.ROOT);
            boolean fileNameMatch = fileName.equalsIgnoreCase(fileProbe);

            int rank;
            String matchKind;
            if (qualifiedName.equals(base)) {
                rank = 0;
                matchKind = "qualified name";
            } else if (fileNameMatch && fileQuery) {
                rank = 0;
                matchKind = "file name";
            } else if (simpleName.equalsIgnoreCase(base)) {
                rank = 1;
                matchKind = "class name";
            } else if (qualifiedLower.endsWith("." + baseLower)) {
                rank = 2;
                matchKind = "name suffix";
            } else if (fileNameMatch) {
                rank = 3;
                matchKind = "file name";
            } else if (file.toLowerCase(Locale.ROOT).endsWith("/" + baseLower + ".java")) {
                rank = 4;
                matchKind = "file path";
            } else if (simpleName.toLowerCase(Locale.ROOT).contains(baseLower)) {
                rank = 5;
                matchKind = "partial name";
            } else {
                continue;
            }
            matches.add(new Match(type, matchKind, rank));
        }

        // A substring hit is only a fallback: drop partial matches when a precise one exists
        if (matches.stream().anyMatch(match -> match.rank() <= 4)) {
            matches.removeIf(match -> match.rank() == 5);
        }

        matches.sort(Comparator.comparingInt(Match::rank)
                .thenComparing(m -> m.type().getQualifiedName(), String.CASE_INSENSITIVE_ORDER));
        return matches.size() > MAX_MATCHES ? new ArrayList<>(matches.subList(0, MAX_MATCHES)) : matches;
    }

    /**
     * Builds the detail view for one query hit: structure, annotations, fields,
     * methods, calls out, callers, and referenced project types.
     */
    public Details describe(Index index, Match match) {
        CtType<?> type = match.type();
        String qualifiedName = type.getQualifiedName();

        Details details = new Details();
        details.name = qualifiedName;
        details.matchKind = match.matchKind();
        details.kind = classifier.kindOf(type);
        details.layer = classifier.layerOf(type).getLabel();
        details.test = classifier.isTestCode(type);
        details.file = fileOf(type);
        details.annotations = annotationNames(type.getAnnotations());

        CtTypeReference<?> superClass = type.getSuperclass();
        String superName = superClass == null ? "" : superClass.getQualifiedName();
        details.superClass = "java.lang.Object".equals(superName) || "java.lang.Enum".equals(superName)
                || "java.lang.Record".equals(superName) ? "" : superName;
        details.interfaces = type.getSuperInterfaces().stream()
                .map(CtTypeReference::getQualifiedName).distinct().sorted().toList();

        List<Edge> outgoing = index.callsOf(qualifiedName);

        List<FieldInfo> fields = new ArrayList<>();
        for (CtField<?> field : type.getFields()) {
            if (!isDeclaredIn(field, qualifiedName)) {
                continue;
            }
            fields.add(new FieldInfo(field.getSimpleName(),
                    field.getType() == null ? "" : field.getType().getQualifiedName(),
                    lineOf(field), annotationNames(field.getAnnotations())));
        }
        details.fields = fields;

        List<MethodInfo> methods = new ArrayList<>();
        for (CtMethod<?> method : type.getMethods()) {
            int calls = (int) outgoing.stream()
                    .filter(edge -> edge.fromMethod().equals(method.getSignature())).count();
            methods.add(new MethodInfo(method.getSignature(), method.getSimpleName(),
                    method.getType() == null ? "" : method.getType().getQualifiedName(),
                    lineOf(method), isDeclaredIn(method, qualifiedName), calls,
                    annotationNames(method.getAnnotations())));
        }
        methods.sort(Comparator.comparing((MethodInfo method) -> !method.declared())
                .thenComparingInt(MethodInfo::line)
                .thenComparing(MethodInfo::signature));
        details.methods = methods;

        details.callsOut = outgoing;
        details.calledBy = index.callersOf(qualifiedName);

        Set<String> references = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (CtTypeReference<?> reference : type.getReferencedTypes()) {
            String name = reference.getQualifiedName();
            if (name != null && index.getByQualifiedName().containsKey(name) && !name.equals(qualifiedName)) {
                references.add(name);
            }
        }
        details.references = new ArrayList<>(references);
        return details;
    }

    private static boolean isDeclaredIn(CtElement element, String qualifiedName) {
        CtType<?> declaring = element.getParent(CtType.class);
        return declaring != null && qualifiedName.equals(declaring.getQualifiedName());
    }

    private static List<String> annotationNames(Collection<CtAnnotation<? extends Annotation>> annotations) {
        return annotations.stream()
                .map(annotation -> annotation.getAnnotationType().getQualifiedName())
                .distinct().toList();
    }

    /** Absolute source file of a type, or an empty string when Spoon has no source position. */
    private static String fileOf(CtType<?> type) {
        if (type.getPosition() != null && type.getPosition().getFile() != null) {
            return type.getPosition().getFile().getAbsolutePath();
        }
        return "";
    }
}
