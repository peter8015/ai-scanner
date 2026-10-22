/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import spoon.Launcher;
import spoon.SpoonAPI;
import spoon.reflect.declaration.CtAnnotation;
import spoon.reflect.declaration.CtField;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtType;
import spoon.reflect.reference.CtTypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Spoon-based Java source file reader and analysis tool.
 *
 * <p>Usage example:
 * <pre>
 *   JavaFileReader reader = new JavaFileReader();
 *   List&lt;CtType&lt;?&gt;&gt; types = reader.parseFile(Path.of("src/main/java/com/future/App.java"));
 * </pre>
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
public class JavaFileReader {

    /** Directory names excluded from scanning (build output, VCS, IDE metadata, etc.). */
    private static final Set<String> EXCLUDED_DIRS = Set.of(
            "build", "target", "out", "bin", "dist",
            ".git", ".svn", ".hg", ".idea", ".gradle", ".settings", ".classpath", "node_modules");

    /**
     * Scan result: type list plus scan warnings (skipped files and reasons).
     */
    public static class ScanResult {
        private final List<CtType<?>> types;
        private final List<String> warnings;

        public ScanResult(List<CtType<?>> types, List<String> warnings) {
            this.types = types;
            this.warnings = warnings;
        }

        public List<CtType<?>> getTypes() {
            return types;
        }

        public List<String> getWarnings() {
            return warnings;
        }
    }

    /**
     * Parses a single Java file and returns all top-level types declared in it.
     */
    public List<CtType<?>> parseFile(Path javaFile) {
        SpoonAPI launcher = new Launcher();
        launcher.getEnvironment().setNoClasspath(true);
        launcher.getEnvironment().setCommentEnabled(true);
        launcher.addInputResource(javaFile.toString());
        launcher.buildModel();
        return launcher.getModel().getAllTypes().stream().collect(Collectors.toList());
    }

    /**
     * Recursively parses all .java files under a directory (excluding build/target dirs)
     * and returns all top-level types.
     */
    public List<CtType<?>> parseDirectory(Path directory) throws IOException {
        return parseDirectoryDetailed(directory).getTypes();
    }

    /**
     * Same as {@link #parseDirectory(Path)} but additionally returns warnings
     * (skipped files and reasons).
     */
    public ScanResult parseDirectoryDetailed(Path directory) throws IOException {
        List<Path> javaFiles = listJavaFiles(directory);
        if (javaFiles.isEmpty()) {
            return new ScanResult(List.of(), List.of());
        }

        List<String> warnings = new ArrayList<>();
        List<CtType<?>> types = new ArrayList<>();
        // Per-file parsing: a duplicate definition or corrupted file does not affect others
        JavaFileReader reader = new JavaFileReader();
        for (Path file : javaFiles) {
            try {
                types.addAll(reader.parseFile(file));
            } catch (Exception e) {
                warnings.add("Skipped " + file + ": " + rootMessage(e));
            }
        }
        dedupeTypes(types, warnings);
        types.sort((a, b) -> String.CASE_INSENSITIVE_ORDER.compare(a.getQualifiedName(), b.getQualifiedName()));
        return new ScanResult(types, warnings);
    }

    /**
     * Multi-threaded concurrent parsing: splits files into batches, parses each batch
     * with an independent Launcher, and executes batches in a thread pool.
     *
     * <p>When a batch fails (e.g. duplicate type definitions), it automatically falls back
     * to per-file parsing and skips the problematic files; other batches are unaffected.
     * Merged results are sorted by qualified name for determinism.
     *
     * @param directory      directory to scan
     * @param batchThreads   thread pool size; when 0 or negative, automatically min(cores, 8)
     * @param batchFilesHint hint for files per batch (actually evenly split by total file count);
     *                       when 0 or negative, splits automatically
     */
    public ScanResult parseDirectoryConcurrentDetailed(Path directory, int batchThreads, int batchFilesHint)
            throws IOException {
        List<Path> javaFiles = listJavaFiles(directory);
        if (javaFiles.isEmpty()) {
            return new ScanResult(List.of(), List.of());
        }

        int threads = batchThreads > 0
                ? Math.min(batchThreads, javaFiles.size())
                : Math.min(Runtime.getRuntime().availableProcessors(), 8);
        threads = Math.max(1, threads);

        // Evenly split files into `threads` batches
        List<List<Path>> batches = new ArrayList<>();
        int perBatch = (javaFiles.size() + threads - 1) / threads;
        for (int i = 0; i < javaFiles.size(); i += perBatch) {
            batches.add(javaFiles.subList(i, Math.min(i + perBatch, javaFiles.size())));
        }

        ConcurrentLinkedQueue<String> warnings = new ConcurrentLinkedQueue<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<List<CtType<?>>>> futures = new ArrayList<>();
            for (List<Path> batch : batches) {
                futures.add(pool.submit((Callable<List<CtType<?>>>) () -> parseBatchLenient(batch, warnings)));
            }
            List<CtType<?>> merged = new ArrayList<>();
            for (Future<List<CtType<?>>> future : futures) {
                merged.addAll(future.get());
            }
            List<String> warningList = new ArrayList<>(warnings);
            dedupeTypes(merged, warningList);
            merged.sort((a, b) -> String.CASE_INSENSITIVE_ORDER.compare(a.getQualifiedName(), b.getQualifiedName()));
            return new ScanResult(merged, warningList);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("Concurrent parsing failed: " + e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Concurrent parsing interrupted", e);
        } finally {
            pool.shutdown();
        }
    }

    /** Backward-compatible signature: returns only the type list. */
    public List<CtType<?>> parseDirectoryConcurrent(Path directory, int batchThreads, int batchFilesHint)
            throws IOException {
        return parseDirectoryConcurrentDetailed(directory, batchThreads, batchFilesHint).getTypes();
    }

    /**
     * Lists the .java files a scan would parse under a directory: recursive walk
     * excluding build/target/.git and other excluded directories.
     */
    public static List<Path> listJavaFiles(Path directory) throws IOException {
        try (Stream<Path> walk = Files.walk(directory)) {
            return walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(JavaFileReader::isNotExcluded)
                    .sorted()
                    .collect(Collectors.toList());
        }
    }

    private static boolean isNotExcluded(Path file) {
        for (Path part : file) {
            if (EXCLUDED_DIRS.contains(part.toString())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses a batch of files: when the whole batch fails (e.g. duplicate type definitions),
     * falls back to per-file parsing and skips the problematic files.
     */
    private static List<CtType<?>> parseBatchLenient(List<Path> batch, ConcurrentLinkedQueue<String> warnings) {
        try {
            return parseBatch(batch);
        } catch (Exception batchError) {
            // Fallback: per-file parsing to isolate problematic files
            JavaFileReader reader = new JavaFileReader();
            List<CtType<?>> types = new ArrayList<>();
            for (Path file : batch) {
                try {
                    types.addAll(reader.parseFile(file));
                } catch (Exception e) {
                    warnings.add("Skipped " + file + ": " + rootMessage(e));
                }
            }
            return types;
        }
    }

    /**
     * Cross-file deduplication: when different files define types with the same qualified
     * name (backup dirs, copy-paste), keeps the first definition and warns about the rest.
     * The file list is sorted, so the lexicographically-first path wins.
     */
    private static void dedupeTypes(List<CtType<?>> types, List<String> warnings) {
        Map<String, String> seen = new java.util.LinkedHashMap<>(); // qname -> source file
        List<CtType<?>> result = new ArrayList<>(types.size());
        for (CtType<?> type : types) {
            String qname = type.getQualifiedName();
            String source = type.getPosition() != null && type.getPosition().getFile() != null
                    ? String.valueOf(type.getPosition().getFile()) : "(unknown file)";
            String firstSource = seen.putIfAbsent(qname, source);
            if (firstSource != null) {
                warnings.add("Type " + qname + " is defined more than once: keeping " + firstSource
                        + ", skipping " + source);
            } else {
                result.add(type);
            }
        }
        types.clear();
        types.addAll(result);
    }

    /** Returns the deepest meaningful message on the exception chain. */
    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String msg = t.getMessage();
        return msg == null || msg.isBlank() ? t.getClass().getSimpleName() : msg;
    }

    /**
     * Parses a batch of files (single Launcher).
     */
    private static List<CtType<?>> parseBatch(List<Path> batch) {
        SpoonAPI launcher = new Launcher();
        launcher.getEnvironment().setNoClasspath(true);
        launcher.getEnvironment().setCommentEnabled(true);
        for (Path file : batch) {
            launcher.addInputResource(file.toString());
        }
        launcher.buildModel();
        return launcher.getModel().getAllTypes().stream().collect(Collectors.toList());
    }

    /**
     * Prints a summary of a single type: name, superclass, and all method signatures.
     */
    public static void printTypeSummary(CtType<?> type) {
        System.out.println("== " + type.getQualifiedName() + " ==");
        CtTypeReference<?> superClass = type.getSuperclass();
        if (superClass != null) {
            System.out.println("extends " + superClass.getQualifiedName());
        }
        for (CtMethod<?> method : type.getMethods()) {
            System.out.println("  " + method.getSignature());
        }
    }

    /**
     * Prints the full dependency report for all types:
     * inheritance/implementation, annotations, fields, methods, plus the internal
     * dependency graph and aggregated external dependencies.
     */
    public static void printDependencyReport(List<CtType<?>> types) {
        Set<String> internalNames = new HashSet<>();
        for (CtType<?> type : types) {
            internalNames.add(type.getQualifiedName());
        }

        System.out.println("==== Dependency Report ====");

        // 1) Type details: annotations, inheritance/implementation, fields, methods
        System.out.println("-- Type Details --");
        for (CtType<?> type : types) {
            System.out.println("== " + type.getQualifiedName() + " ==");
            for (CtAnnotation<?> annotation : type.getAnnotations()) {
                System.out.println("  annotation " + annotation.getAnnotationType().getQualifiedName());
            }
            CtTypeReference<?> superClass = type.getSuperclass();
            if (superClass != null && !"java.lang.Object".equals(superClass.getQualifiedName())) {
                System.out.println("  extends " + superClass.getQualifiedName());
            }
            for (CtTypeReference<?> iface : type.getSuperInterfaces()) {
                System.out.println("  implements " + iface.getQualifiedName());
            }
            for (CtField<?> field : type.getFields()) {
                String annotations = field.getAnnotations().stream()
                        .map(a -> "@" + a.getAnnotationType().getSimpleName())
                        .collect(Collectors.joining(" "));
                String prefix = annotations.isEmpty() ? "" : annotations + " ";
                System.out.println("  field " + prefix + field.getType().getQualifiedName() + " " + field.getSimpleName());
            }
            for (CtMethod<?> method : type.getMethods()) {
                String annotations = method.getAnnotations().stream()
                        .map(a -> "@" + a.getAnnotationType().getSimpleName())
                        .collect(Collectors.joining(" "));
                String prefix = annotations.isEmpty() ? "" : annotations + " ";
                System.out.println("  method " + prefix + method.getSignature());
            }
        }

        // 2) Internal project dependencies (reference edges between types)
        System.out.println("-- Internal Dependencies --");
        for (CtType<?> type : types) {
            List<String> internalDeps = type.getReferencedTypes().stream()
                    .map(CtTypeReference::getQualifiedName)
                    .filter(n -> internalNames.contains(n) && !n.equals(type.getQualifiedName()))
                    .distinct()
                    .sorted()
                    .collect(Collectors.toList());
            System.out.println(type.getSimpleName() + " -> "
                    + (internalDeps.isEmpty() ? "(none)" : internalDeps));
        }

        // 3) External dependency aggregation (third-party and JDK, grouped by package)
        Map<String, Set<String>> pkgToTypes = new TreeMap<>();
        Map<String, Integer> pkgToRefCount = new TreeMap<>();
        for (CtType<?> type : types) {
            for (CtTypeReference<?> ref : type.getReferencedTypes()) {
                String name = ref.getQualifiedName();
                if (internalNames.contains(name) || ref.isPrimitive() || "<nulltype>".equals(name)) {
                    continue;
                }
                String pkg = packageKey(ref);
                pkgToTypes.computeIfAbsent(pkg, k -> new TreeSet<>()).add(name);
                pkgToRefCount.merge(pkg, 1, Integer::sum);
            }
        }
        System.out.println("-- Third-party Dependencies --");
        printPkgSection(pkgToTypes, pkgToRefCount, false);
        System.out.println("-- JDK Dependencies --");
        printPkgSection(pkgToTypes, pkgToRefCount, true);
    }

    private static void printPkgSection(Map<String, Set<String>> pkgToTypes,
                                        Map<String, Integer> pkgToRefCount, boolean jdk) {
        for (Map.Entry<String, Set<String>> entry : pkgToTypes.entrySet()) {
            String pkg = entry.getKey();
            boolean isJdk = pkg.startsWith("java.");
            if (isJdk != jdk) {
                continue;
            }
            System.out.println(pkg + " — " + entry.getValue().size() + " types, "
                    + pkgToRefCount.get(pkg) + " references: " + entry.getValue());
        }
    }

    /**
     * Package grouping key: first 2 segments for JDK, first 3 segments for third-party
     * libraries, keeping output compact.
     */
    private static String packageKey(CtTypeReference<?> ref) {
        String name = ref.getQualifiedName();
        int idx = name.lastIndexOf('.');
        String pkg = idx > 0 ? name.substring(0, idx) : "(default package)";
        if (pkg.equals("(default package)")) {
            return pkg;
        }
        String[] parts = pkg.split("\\.");
        int n = pkg.startsWith("java.") ? Math.min(2, parts.length) : Math.min(3, parts.length);
        return String.join(".", Arrays.copyOf(parts, n));
    }

    /**
     * Command-line entry: pass a .java file or directory to print the analysis
     * result and dependency report.
     */
    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("Usage: java -cp aiscanner.jar com.future.JavaFileReader <java file or directory>");
            System.exit(1);
        }
        Path path = Path.of(args[0]);
        try {
            List<CtType<?>> types = Files.isDirectory(path)
                    ? new JavaFileReader().parseDirectory(path)
                    : new JavaFileReader().parseFile(path);
            for (CtType<?> type : types) {
                printTypeSummary(type);
            }
            System.out.println("Parsed " + types.size() + " top-level types\n");
            printDependencyReport(types);
        } catch (IOException e) {
            System.err.println("Failed to read: " + e.getMessage());
            System.exit(2);
        }
    }
}
