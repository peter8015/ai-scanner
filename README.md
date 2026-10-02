# AIscanner (com.future)

A Spoon-based static analysis tool for Java source code: recursively scans any Java project, parses all types with their structure and dependencies, provides **multi-threaded concurrent scanning**, **architecture-layer classification**, and **rule-based issue detection** (10 rules aligned with SonarQube keys), all wrapped in an embedded **Web UI** that visualizes scan timings (sequential vs concurrent) and categorized issues.

- **Author:** Peter Zhang
- **Date:** April 25, 2026
- https://www.kaggle.com/competitions/gemma-4-developer-agent

## Problems Solved

When refactoring, reviewing, or onboarding to an unfamiliar project, you often need quick answers:

- What classes/interfaces/enums/records does the project contain? How many methods and fields each?
- **Who depends on whom** between classes? Which third-party libraries and JDK APIs are used?
- Is the code organized by the **controller / service / repository / config / dto** conventions? Which parts are test code?
- Does **concurrent parsing actually speed things up** for large projects?
- Does the code contain **security or quality issues** (resource leaks, SQL injection, hardcoded credentials, empty catch blocks, weak crypto, path traversal, thread-unsafe sharing, SSRF…)?

This tool parses source into an AST with Spoon (NoClasspath mode — **sources do not need to compile**), answering all of the above in one scan, visualized in the web UI.

> Note: NoClasspath mode performs syntax/structure-level parsing only; runtime semantics of annotations are not resolved.

## Features

| Feature | Description |
|---|---|
| Source parsing | Single file / recursive directory; extracts types, annotations, fields, method signatures, inheritance/implements relations |
| Dependency report | Internal dependency graph + third-party / JDK dependency aggregation by package (type counts, reference counts) |
| Concurrent scanning | Batched files → independent Launcher per batch → parallel parse in a thread pool → deterministic merge |
| File classification | By architecture layer (controller/service/repository/config/dto/model/exception/util/application/other), type kind (class/interface/enum/record/annotation), and test code |
| Rule checks | 10 rules from `rules.json` (Sonar-aligned keys): produces an issue list grouped by rule with severity badges |
| Web UI | Enter a path, click scan; shows type counts, sequential/concurrent timings, speedup, classification, dependency graph, and the issue list |
| Test timing | JUnit 5 extension automatically prints each test method's elapsed time |

## Architecture

```
┌──────────────────────────────────────────────────────┐
│                    scan.html (Web UI)                 │
│  path input / browse / issue list / timing / deps     │
└──────────────────────┬───────────────────────────────┘
                       │ POST /api/scan (form)
┌──────────────────────▼───────────────────────────────┐
│                ScanServer (embedded HTTP server)      │
│   JDK HttpServer, zero deps; JSON assembly; browse    │
└──────┬───────────────────────────┬───────────────────┘
       │                           │
┌──────▼──────────────┐   ┌────────▼─────────────┐
│   JavaFileReader    │   │    FileClassifier    │
│ parseFile           │   │ layer / kind / test   │
│ parseDirectory      │   └──────────────────────┘
│ parseDirectory-     │
│   Concurrent(batch) │
└──────┬──────────────┘   ┌──────────────────────┐
       │ NoClasspath      │  RuleEngine + rules  │
┌──────▼──────────────┐   │  .json (10 rules)    │
│   Spoon (JDT parse) │   └──────────┬───────────┘
│  source → AST       │              │ per-type detectors
└─────────────────────┘   ┌──────────▼───────────┐
                          │  Detectors (R1–R10)  │
                          └──────────────────────┘
```

**Key design points**

- **Concurrent scanning:** a single Spoon `Launcher` builds its model single-threaded (a JDT limitation), so the strategy is "split files into batches → independent Launcher per batch → fixed thread pool → merge sorted by qualified name". For small projects (<10 files) the per-batch JVM warm-up can outweigh the parallel gain; large projects benefit significantly. Threads `<= 0` means auto (`min(cores, 8)`).
- **Resilience:** build/target/.git directories are excluded; a failing batch degrades to per-file parsing and skips problematic files (with warnings); duplicate type definitions across files are deduplicated with a warning instead of failing the whole scan.
- **Dependency extraction:** based on `CtType.getReferencedTypes()`, output in two layers (internal dependency graph + external package aggregation); primitives and `<nulltype>` noise are filtered.
- **Rule checks:** the rule engine loads metadata from `rules.json` and runs one detector per rule (R1–R10). Editing the rule document changes the rules without touching code. A failing rule does not affect the others.
- **Classification rules:** package-name suffix first, class-name suffix fallback, `main` method → application entry.

## Tech Stack

| Technology | Purpose |
|---|---|
| Java 17 | Runtime / compile target |
| Maven 3.9 | Build & packaging (maven-shade-plugin builds an executable fat jar) |
| [Spoon 11.5.0](https://central.sonatype.com/artifact/fr.inria.gforge.spoon/spoon-core) | Source parsing AST (includes Eclipse JDT) |
| JDK HttpServer | Embedded HTTP server and static pages (zero extra deps) |
| JUnit 5 | Unit / integration tests (JUnit Platform + Surefire) |
| SLF4J + slf4j-simple | Logging for Spoon internals (level set to warn to remove noise) |

## Project Structure

```
src/main/java/com/future/
├── App.java               # Sample entry point (prints a greeting)
├── JavaFileReader.java    # Spoon parsing: sequential/concurrent, dependency report
├── FileClassifier.java    # Classification: layer / kind / test code
├── RuleEngine.java        # Loads rules.json, runs detectors, aggregates counts
├── Detectors.java         # 10 rule detectors (R1–R10) on the Spoon AST
├── Issue.java             # One finding: rule, location, description
├── ScanException.java     # Scan business exception with error codes
└── ScanServer.java        # Embedded web server + /api/scan + /api/browse
src/main/resources/
├── scan.html              # Scanner web UI
├── rules.json             # Rule document (10 rules, Sonar-aligned keys)
├── simplelogger.properties
└── application.properties
src/test/java/com/future/
├── AppTest.java
├── JavaFileReaderTest.java  # Parsing/concurrency/classification tests (real external project)
├── RuleEngineTest.java      # 13 tests covering all 10 rules
├── ScanResilienceTest.java  # Duplicate definitions, build-dir exclusion, warnings
├── ScanServerTest.java      # HTTP endpoint integration tests
└── TimingExtension.java     # JUnit 5 test timing extension
```

## How to Run

### Requirements

- JDK 17+
- Maven 3.9+ (or just use the packaged fat jar)

### Build & Test

```bash
mvn test          # run all 35 tests
mvn clean package # package (produces the executable fat jar with dependencies)
```

### Command-line Scan

```bash
# The fat jar's default entry point is App
java -jar target/aiscanner-1.0.0-SNAPSHOT.jar

# JavaFileReader entry: scan a directory/file, print structure + dependency report
java -cp target/aiscanner-1.0.0-SNAPSHOT.jar com.future.JavaFileReader <java file or directory>
```

### Web UI

```bash
# Start the embedded server (default port 8080, configurable via argument)
java -cp target/aiscanner-1.0.0-SNAPSHOT.jar com.future.ScanServer 8080
```

Open <http://localhost:8080/>, enter a project path (or click **Browse…** to pick one), and click **Start Scan** to see:

- Types parsed, **sequential scan time**, **concurrent scan time**, **speedup**, threads used, total time
- Code issues grouped by rule (severity badges, Sonar keys, risk descriptions) and the full issue detail list
- Architecture layer classification, type list (kind / test flag / method / field counts), internal dependency graph

You can also call the API directly:

```bash
curl -X POST http://localhost:8080/api/scan \
  -d "path=/path/to/project&threads=4"
```

The JSON response contains `typeCount`, `sequentialMs`, `concurrentMs`, `totalMs`, `threadsUsed`, `ruleMs`, `issueCount`, `ruleSummary`, `issues`, `layers`, `types`, `internalDeps`.

To browse directories from the page: `GET /api/browse?path=...` lists subdirectories (with Maven/Gradle project markers and .java counts).

### Running in an IDE

Open the project in IntelliJ IDEA and run `App` (entry demo), `JavaFileReader` (CLI scan), or `ScanServer` (web server), or run any test class. Tests referencing an external project path skip automatically when the directory is missing (`Assumptions.assumeTrue`), so they work in any environment.
