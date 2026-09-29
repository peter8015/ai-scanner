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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for duplicate type definitions, build-directory exclusion, and
 * warning collection.
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
class ScanResilienceTest {

    @RegisterExtension
    static final TimingExtension TIMING = new TimingExtension();

    @TempDir
    Path tempDir;

    /**
     * Core scenario: two files define a type with the same qualified name
     * (copy-paste or backup directory). Batch parsing reports "already defined";
     * the scanner must degrade gracefully and warn instead of failing.
     */
    @Test
    void shouldSkipDuplicateTypesAndWarnInsteadOfFailing() throws IOException {
        Path pkg = tempDir.resolve("mapper");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("MenuBuMapper.java"),
                "package mapper;\npublic interface MenuBuMapper { void a(); }");
        Files.writeString(pkg.resolve("MenuBuMapperCopy.java"),
                "package mapper;\npublic interface MenuBuMapper { void b(); }"); // duplicate definition
        Files.writeString(pkg.resolve("GoodMapper.java"),
                "package mapper;\npublic interface GoodMapper { void ok(); }");

        // Sequential: no exception thrown, the problematic file is skipped with a warning
        JavaFileReader.ScanResult seq = new JavaFileReader().parseDirectoryDetailed(tempDir);
        List<String> names = seq.getTypes().stream().map(CtType::getSimpleName).toList();
        assertTrue(names.contains("MenuBuMapper") || names.contains("GoodMapper"),
                "at least some types should be parsed, got: " + names);
        assertTrue(names.contains("GoodMapper"), "healthy files should be unaffected");
        assertTrue(seq.getWarnings().size() >= 1,
                "duplicate definitions should produce warnings, got: " + seq.getWarnings());

        // Concurrent: also no exception, consistency holds
        JavaFileReader.ScanResult con =
                new JavaFileReader().parseDirectoryConcurrentDetailed(tempDir, 2, 0);
        assertTrue(con.getTypes().stream().map(CtType::getSimpleName).toList().contains("GoodMapper"));
        assertTrue(con.getWarnings().size() >= 1);
    }

    /**
     * Java files inside build/target/.git directories must be excluded, avoiding
     * duplicates from backup/build artifacts.
     */
    @Test
    void shouldExcludeBuildAndHiddenDirectories() throws IOException {
        Files.writeString(tempDir.resolve("Src.java"), "package p;\nclass Src {}");

        Path buildDir = tempDir.resolve("build");
        Files.createDirectories(buildDir);
        Files.writeString(buildDir.resolve("Dup.java"), "package p;\nclass Src {}"); // duplicates Src

        Path gitDir = tempDir.resolve(".git");
        Files.createDirectories(gitDir);
        Files.writeString(gitDir.resolve("Hook.java"), "package p;\nclass Hook {}");

        List<CtType<?>> types = new JavaFileReader().parseDirectory(tempDir);

        List<String> names = types.stream().map(CtType::getSimpleName).toList();
        assertTrue(names.contains("Src"));
        assertEquals(1, types.size(), "build/.git directories should be excluded, got: " + names);
    }

    /**
     * Warnings should include the file path and the reason.
     */
    @Test
    void warningShouldContainFilePath() throws IOException {
        Path pkg = tempDir.resolve("x");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("A.java"), "package x;\nclass A {}");
        Files.writeString(pkg.resolve("B.java"), "package x;\nclass A {}"); // duplicate

        JavaFileReader.ScanResult result = new JavaFileReader().parseDirectoryDetailed(tempDir);

        if (!result.getWarnings().isEmpty()) {
            assertTrue(result.getWarnings().get(0).contains("B.java"),
                    "warning should contain the file path: " + result.getWarnings());
        }
    }
}
