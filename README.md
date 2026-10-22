# AIscanner (com.future)

[English](README.md) | [简体中文](README.zh-CN.md)

A Spoon-based static analysis tool for Java source code: recursively scans any Java project, parses all types with their structure and dependencies, provides **multi-threaded concurrent scanning**, **architecture-layer classification**, and **rule-based issue detection** (10 rules aligned with SonarQube keys), all wrapped in an embedded **Web UI** that visualizes scan timings (sequential vs concurrent) and categorized issues.

- **Author:** Peter Zhang
- **Date:** April 25, 2026
- https://www.kaggle.com/competitions/gemma-4-developer-agent

## Project Background

Today's most capable coding agents rely on internet-connected models that require powerful commercial infrastructure. That puts advanced software engineering out of reach for many developers.

Small local models have made rapid progress, but they still struggle with complex, multi-turn software engineering. Large codebases are hard to navigate, so fixing bugs and adding features reliably is tough for models that fit on a single accelerator.

The aim of this project is to close part of that gap. An agent that must navigate a repository and draft a solution is only as good as its picture of the codebase, and that picture has to be affordable for a model small enough to run on one accelerator. So the focus here is producing it cheaply and exactly — from source files alone, with no fine-tuning or reinforcement-learning run needed to benefit from it.

AIscanner is the **repository-understanding layer** for such an agent. Before a small model can draft a fix, something has to tell it, cheaply and deterministically, what the repository is made of: which types exist, who depends on whom, which layer a file belongs to, and where the risky code sits. That is exactly the machine-readable observation this tool produces — from source files alone, offline, on a laptop, with no GPU and no model in the loop.

## Problems We Solve

| Problem for an autonomous agent on a local model | How AIscanner addresses it |
|---|---|
| **Context starvation** — a whole repository never fits in a small model's context, and blind file-by-file reading burns the entire budget | One scan yields a compact structural model of the repo (types, members, annotations, inheritance, layers) that can be retrieved and injected selectively |
| **Navigation without a build** — an agent usually cannot resolve a project's dependencies or compile it, yet still has to understand it | Spoon NoClasspath parsing: sources **do not need to compile**, dependencies do not need to be present |
| **"Who depends on whom"** — changing a class safely requires knowing its blast radius | Internal dependency graph plus third-party/JDK usage aggregated by package |
| **Convention blindness** — conventions such as controller/service/repository/dto are invisible to a flat text search | `FileClassifier` labels every file by architecture layer, type kind, and test-code status |
| **Unreliable, expensive feedback** — asking a model to judge its own output is slow, costly, and non-reproducible | 10 deterministic rule checks (security and quality) with SonarQube-aligned keys: a stable, reproducible signal for verification, reward shaping, or a data-generation pipeline |
| **Scale** — real repositories are large, so any pre-processing step must be fast enough to run inside an agent loop | Batched multi-threaded parsing with per-scan sequential vs concurrent timings, so the speedup is measured rather than assumed |

The same properties make the tool a practical **RL/agent environment substrate**: reward signals and repository observations are offline, deterministic, and free of model calls, so an experiment can be repeated exactly.

## Highlights

- **Runs offline on a laptop:** Java 17 only — no LLM, no GPU, no network, no external service. Reproducible by anyone, on ordinary hardware.
- **Parses code that does not compile:** NoClasspath mode turns a directory of `.java` files into an AST without a resolvable classpath.
- **One scan, two consumers:** the scan result is assembled as JSON, so the identical output powers the human Web UI and a machine consumer (agent / pipeline / test fixture).
- **Measured concurrency, not claimed concurrency:** each scan reports sequential ms, concurrent ms, threads used, and the resulting speedup; small projects are honestly documented as benefiting less than large ones.
- **Rules live in data, not code:** `rules.json` holds rule metadata (including Sonar-aligned keys), so the rule set can change without a rebuild, and one failing rule never affects the others.
- **Zero-dependency delivery:** embedded JDK `HttpServer` Web UI and a single shaded fat jar — no servlet container, no Node build step.
- **Resilient by design:** build/target/.git are skipped, a failing batch degrades to per-file parsing, and duplicate definitions are deduplicated with a warning instead of aborting the scan.
- **Verified:** 52 JUnit 5 tests cover parsing, concurrency, classification, all 10 rules, resilience, invoker lookups and call relations, and the HTTP endpoints, with a timing extension reporting per-test elapsed time.

## Questions Answered in One Scan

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
| Web UI | Two top-level tabs: **AI Scanner** (path input, scan results) and **Invoker** (class/file lookup with call relations) |
| Invoker lookup | Find a type by simple class name, fully-qualified name, or file name (`OrderService.java`); shows its Spoon structure plus both call directions — **calls out** and **called by** — with signatures, call kind (`invoke` / `new`) and line numbers; the parsed index is cached per project |
| Test timing | JUnit 5 extension automatically prints each test method's elapsed time |

## Architecture

```
┌──────────────────────────────────────────────────────┐
│                    scan.html (Web UI)                 │
│  tabs: AI Scanner (scan) / Invoker (call relations)   │
└──────────────────────┬───────────────────────────────┘
                       │ POST /api/scan · POST /api/invoke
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
- **Call relations (Invoker):** built from `CtInvocation` and `CtConstructorCall` nodes grouped by their enclosing type and method, keeping only edges whose target is a project type (self-recursion filtered). Both directions are pre-indexed, so "calls out" and "called by" are lookups rather than re-walks. The index is cached per project path and invalidated by a fingerprint of file paths, sizes and mtimes.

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
├── Invoker.java           # Type lookup by name/file + call-relation index (calls out / called by)
└── ScanServer.java        # Embedded web server + /api/scan + /api/invoke + /api/browse
src/main/resources/
├── scan.html              # Web UI: AI Scanner and Invoker tabs
├── rules.json             # Rule document (10 rules, Sonar-aligned keys)
├── simplelogger.properties
└── application.properties
src/test/java/com/future/
├── AppTest.java
├── JavaFileReaderTest.java  # Parsing/concurrency/classification tests (real external project)
├── RuleEngineTest.java      # 13 tests covering all 10 rules
├── ScanResilienceTest.java  # Duplicate definitions, build-dir exclusion, warnings
├── InvokerTest.java         # Lookup by class/file name + call-relation extraction
├── ScanServerTest.java      # HTTP endpoint integration tests
├── InvokeServerTest.java    # /api/invoke integration tests (lookup, caching, errors, tabs)
└── TimingExtension.java     # JUnit 5 test timing extension
```

## How to Run

### Requirements

- JDK 17+
- Maven 3.9+ (or just use the packaged fat jar)

### Build & Test

```bash
mvn test          # run all 52 tests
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

The page has two top-level tabs. **AI Scanner** keeps the scan workflow:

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

**Invoker** answers "what is this class, and who calls it?": enter a project path and a class name (`OrderService`), fully-qualified name (`app.OrderService`), or file name (`OrderService.java`). The tab shows the type as Spoon parsed it — annotations, `extends`/`implements`, fields, methods — plus both call directions: **Calls Out** (this class → project callees) and **Called By** (project callers → this class), each with method signatures, call kind (`invoke` / `new`) and line numbers. Type names are clickable, so you can walk the graph; the Spoon index is cached per project and rebuilt when files change.

```bash
curl -X POST http://localhost:8080/api/invoke \
  -d "path=/path/to/project&query=OrderService"
```

The invoker response contains `typeCount`, `indexMs`, `queryMs`, `cached`, `matchCount`, and `matches` — each with `name`, `kind`, `layer`, `file`, `annotations`, `extends`, `implements`, `fields`, `methods`, `callsOut`, `calledBy`, `references`.

### Running in an IDE

Open the project in IntelliJ IDEA and run `App` (entry demo), `JavaFileReader` (CLI scan), or `ScanServer` (web server), or run any test class. Tests referencing an external project path skip automatically when the directory is missing (`Assumptions.assumeTrue`), so they work in any environment.
