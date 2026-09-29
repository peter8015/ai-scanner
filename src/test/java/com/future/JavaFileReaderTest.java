/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import spoon.reflect.declaration.CtClass;
import spoon.reflect.declaration.CtType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link JavaFileReader}: parsing, concurrency, deduplication and
 * classification on a real external project.
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
class JavaFileReaderTest {

    @TempDir
    Path tempDir;

    /** Extension that automatically times each test method. */
    @RegisterExtension
    static final TimingExtension TIMING = new TimingExtension();

    @Test
    void shouldParseSingleFileAndExtractClassAndMethods() throws IOException {
        Path file = tempDir.resolve("Sample.java");
        Files.writeString(file, """
                package com.example;

                public class Sample extends Base {
                    public void doSomething(int x) { }
                    private String greet() { return "hi"; }
                }
                """);

        List<CtType<?>> types = new JavaFileReader().parseFile(file);

        assertEquals(1, types.size());
        CtType<?> type = types.get(0);
        assertEquals("com.example.Sample", type.getQualifiedName());
        assertTrue(type.getMethods().size() >= 2);
    }

    @Test
    void shouldParseDirectoryRecursively() throws IOException {
        Path pkg = tempDir.resolve("com/example");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("A.java"), "package com.example;\nclass A { void a() {} }");
        Files.writeString(pkg.resolve("B.java"), "package com.example;\nclass B extends A { void b() {} }");

        List<CtType<?>> types = new JavaFileReader().parseDirectory(tempDir);

        assertEquals(2, types.size());
    }

    @Test
    void shouldExtractSuperclassReference() throws IOException {
        Path file = tempDir.resolve("Child.java");
        Files.writeString(file, "package p;\nclass Child extends Parent { }");

        CtClass<?> child = (CtClass<?>) new JavaFileReader().parseFile(file).get(0);

        assertEquals("p.Parent", child.getSuperclass() == null ? "" : child.getSuperclass().getQualifiedName());
    }

    @Test
    void shouldReturnEmptyListForDirectoryWithoutJavaFiles() throws IOException {
        List<CtType<?>> types = new JavaFileReader().parseDirectory(tempDir);

        assertTrue(types.isEmpty());
    }

    /**
     * Parses all Java files of the external Spring Boot RAG tutorial project.
     * Skips automatically when the directory does not exist (e.g. on other machines).
     */
    @Test
    void shouldParseAllJavaFilesOfSpringbootAiRagTutorial() throws IOException {
        Path externalProject = Path.of("/Users/haibingzhang/d/gitrepo/ai/springboot-ai-rag-tutorial");
        Assumptions.assumeTrue(Files.isDirectory(externalProject),
                "springboot-ai-rag-tutorial project not present; skipping");

        int expectedFileCount;
        try (Stream<Path> walk = Files.walk(externalProject)) {
            expectedFileCount = (int) walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .count();
        }

        List<CtType<?>> types;
        long parseStart = System.nanoTime();
        try {
            types = new JavaFileReader().parseDirectory(externalProject);
        } finally {
            long parseElapsedMs = (System.nanoTime() - parseStart) / 1_000_000;
            System.out.println("[timing] Spoon parsing springboot-ai-rag-tutorial (" + expectedFileCount
                    + " files) took " + parseElapsedMs + " ms");
        }

        System.out.println("---- springboot-ai-rag-tutorial dependencies ----");
        JavaFileReader.printDependencyReport(types);
        System.out.println("Parsed " + types.size() + " top-level types (" + expectedFileCount + " .java files)");

        assertEquals(expectedFileCount, types.size(),
                "Parsed top-level type count should match the .java file count");
    }

    /**
     * Verifies that concurrent and sequential parsing produce consistent results
     * (using the real external project).
     */
    @Test
    void concurrentParseShouldMatchSequentialParse() throws IOException {
        Path externalProject = Path.of("/Users/haibingzhang/d/gitrepo/ai/springboot-ai-rag-tutorial");
        Assumptions.assumeTrue(Files.isDirectory(externalProject), "springboot-ai-rag-tutorial not present; skipping");

        List<CtType<?>> sequential = new JavaFileReader().parseDirectory(externalProject);
        List<CtType<?>> concurrent = new JavaFileReader().parseDirectoryConcurrent(externalProject, 4, 0);

        assertEquals(sequential.size(), concurrent.size());
        Set<String> seqNames = sequential.stream().map(CtType::getQualifiedName).collect(Collectors.toSet());
        Set<String> conNames = concurrent.stream().map(CtType::getQualifiedName).collect(Collectors.toSet());
        assertEquals(seqNames, conNames);
    }

    /**
     * Concurrently parses many generated files, verifying the thread pool path
     * works and the results are complete.
     */
    @Test
    void shouldParseManyFilesConcurrently() throws IOException {
        int fileCount = 50;
        Path pkg = tempDir.resolve("gen");
        Files.createDirectories(pkg);
        for (int i = 0; i < fileCount; i++) {
            Files.writeString(pkg.resolve("Gen" + i + ".java"),
                    "package gen;\nclass Gen" + i + " { void m" + i + "() {} }");
        }

        List<CtType<?>> types = new JavaFileReader().parseDirectoryConcurrent(tempDir, 4, 0);

        assertEquals(fileCount, types.size());
    }

    /**
     * Classifier verification: layer, kind, and test-code detection.
     */
    @Test
    void shouldClassifyTypesByLayerAndKind() throws IOException {
        Path pkg = tempDir.resolve("app");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("UserController.java"),
                "package app;\nclass UserController { void get() {} }");
        Files.writeString(pkg.resolve("UserService.java"),
                "package app;\nclass UserService { void save() {} }");
        Files.writeString(pkg.resolve("UserDto.java"),
                "package app;\nrecord UserDto(String name) {}");
        Files.writeString(pkg.resolve("UserRepository.java"),
                "package app;\ninterface UserRepository {}");
        Files.writeString(pkg.resolve("AppConfig.java"),
                "package app;\nclass AppConfig {}");
        Files.writeString(pkg.resolve("UserServiceTest.java"),
                "package app;\nclass UserServiceTest { void t() {} }");

        List<CtType<?>> types = new JavaFileReader().parseDirectory(tempDir);
        FileClassifier classifier = new FileClassifier();

        Map<FileClassifier.Layer, List<CtType<?>>> byLayer = classifier.classifyByLayer(types);
        assertEquals("UserController", byLayer.get(FileClassifier.Layer.CONTROLLER).get(0).getSimpleName());
        assertEquals("UserService", byLayer.get(FileClassifier.Layer.SERVICE).get(0).getSimpleName());
        assertEquals("UserRepository", byLayer.get(FileClassifier.Layer.REPOSITORY).get(0).getSimpleName());
        assertEquals("AppConfig", byLayer.get(FileClassifier.Layer.CONFIG).get(0).getSimpleName());
        assertEquals(1, byLayer.get(FileClassifier.Layer.DTO).size());

        assertEquals("record", classifier.kindOf(byLayer.get(FileClassifier.Layer.DTO).get(0)));
        assertEquals("interface", classifier.kindOf(byLayer.get(FileClassifier.Layer.REPOSITORY).get(0)));

        List<String> testTypes = types.stream().filter(classifier::isTestCode)
                .map(CtType::getSimpleName).toList();
        assertEquals(List.of("UserServiceTest"), testTypes);

        classifier.printClassificationReport(types);
    }

    /**
     * Concurrent parsing of the external project plus classification report and
     * timing comparison (concurrent vs sequential).
     */
    @Test
    void concurrentParseWithClassificationAndTiming() throws IOException {
        Path externalProject = Path.of("/Users/haibingzhang/d/gitrepo/ai/springboot-ai-rag-tutorial");
        Assumptions.assumeTrue(Files.isDirectory(externalProject), "springboot-ai-rag-tutorial not present; skipping");

        long seqStart = System.nanoTime();
        List<CtType<?>> seqTypes = new JavaFileReader().parseDirectory(externalProject);
        long seqMs = (System.nanoTime() - seqStart) / 1_000_000;

        long conStart = System.nanoTime();
        List<CtType<?>> conTypes = new JavaFileReader().parseDirectoryConcurrent(externalProject, 0, 0);
        long conMs = (System.nanoTime() - conStart) / 1_000_000;

        System.out.println("[timing] sequential parse of " + seqTypes.size() + " files took " + seqMs + " ms");
        System.out.println("[timing] concurrent parse of " + conTypes.size() + " files took " + conMs + " ms (threads=auto)");

        new FileClassifier().printClassificationReport(conTypes);

        assertEquals(seqTypes.size(), conTypes.size());
    }
}
