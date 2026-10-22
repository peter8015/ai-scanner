# AIscanner (com.future)

[English](README.md) | 简体中文

基于 Spoon 的 Java 源码静态分析工具：可递归扫描任意 Java 项目，解析全部类型及其结构与依赖关系，提供**多线程并发扫描**、**架构分层归类**、**基于规则的缺陷检测**（10 条规则，key 与 SonarQube 对齐），并通过内嵌的 **Web UI** 可视化扫描耗时（串行 vs 并发）与分类后的缺陷。

- **作者：** Peter Zhang
- **日期：** 2026 年 4 月 25 日

## 项目背景

当前最强的编程智能体依赖联网模型，而联网模型又依赖昂贵的商用基础设施。这让先进的软件工程能力对许多开发者而言遥不可及。

小型本地模型进步很快，但在复杂的多轮软件工程任务上仍然吃力。大型代码库难以导航，因此对于只能跑在单块加速器上的模型来说，可靠地修 bug、加功能非常困难。

本项目的目标就是弥合其中一部分差距。一个要独立导航代码仓库、起草解决方案的智能体，其“代码库图景”的准确程度决定了它的上限；而这张图景必须足够廉价，才负担得起跑在单块加速器上的小模型。因此本项目专注于以低成本、可确定的方式产出它——只依赖源码文件，无需任何微调或强化学习流程即可从中获益。

AIscanner 正是这类智能体的**仓库理解层**。在一个小模型动手起草修复之前，必须先有东西以低成本、可确定的方式告诉它这个仓库由什么构成：有哪些类型、谁依赖谁、每个文件属于哪一层、风险代码位于何处。这正是本工具产出的机器可读观测结果——只依赖源码文件，离线、在笔记本上运行，无需 GPU，也不需要模型参与。

## 解决的主要问题

| 本地模型上的自主智能体面临的问题 | AIscanner 的应对方式 |
|---|---|
| **上下文饥饿**——整个仓库永远塞不进小模型的上下文，逐文件盲读会迅速耗尽预算 | 一次扫描即产出仓库的紧凑结构模型（类型、成员、注解、继承关系、分层），可按需检索并选择性注入上下文 |
| **无构建环境下的导航**——智能体通常无法解析项目依赖、也无法编译，但仍必须理解它 | Spoon 的 NoClasspath 解析：源码**无需可编译**，依赖也无需存在 |
| **“谁依赖谁”**——安全地修改一个类，前提是知道它的影响范围 | 内部依赖图，外加按包聚合的第三方 / JDK 使用情况 |
| **约定盲区**——controller / service / repository / dto 等约定对纯文本检索是不可见的 | `FileClassifier` 为每个文件标注架构分层、类型种类以及是否为测试代码 |
| **反馈不可靠且昂贵**——让模型评判自己的输出既慢、又贵、还无法复现 | 10 条确定性规则检查（安全与质量），key 与 SonarQube 对齐：可作为验证、奖励塑形或数据生成流程中稳定且可复现的信号 |
| **规模**——真实仓库很大，任何预处理步骤都必须快到能放进智能体循环中运行 | 分批多线程解析，并在每次扫描中分别给出串行与并发耗时，速度提升是被测量出来的，而不是被假定的 |

同样的特性也让它成为实用的 **RL / 智能体环境底座**：奖励信号与仓库观测完全离线、可确定，且不产生任何模型调用，因此实验可以被精确复现。

## 项目亮点

- **在笔记本上离线运行：** 仅需 Java 17——不依赖大模型、不依赖 GPU、不依赖网络、不依赖任何外部服务。在普通硬件上，任何人都能复现。
- **能解析无法编译的代码：** NoClasspath 模式无需可解析的 classpath，即可把一整个 `.java` 目录转成 AST。
- **一次扫描，两类消费方：** 扫描结果以 JSON 组装，因此同一份输出既驱动人类使用的 Web UI，也能被机器消费（智能体 / 流水线 / 测试夹具）。
- **是“被测量”的并发，而非“被宣称”的并发：** 每次扫描都会报告串行毫秒数、并发毫秒数、使用线程数与由此得到的速度提升；对小项目收益有限这一点也如实写明，未作夸大。
- **规则存在于数据中，而非代码中：** `rules.json` 承载规则元数据（含与 Sonar 对齐的 key），改规则集无需重新编译；并且单条规则失败不会影响其他规则。
- **零依赖交付：** 内嵌 JDK `HttpServer` 的 Web UI 加单个 shaded fat jar——不需要 Servlet 容器，也不需要 Node 构建步骤。
- **自带韧性设计：** 跳过 build/target/.git 目录；某一批次失败会降级为逐文件解析；跨文件的重复类型定义会被去重并给出告警，而不是让整次扫描失败。
- **经过验证：** 52 个 JUnit 5 测试覆盖解析、并发、分类、全部 10 条规则、韧性、Invoker 查询与调用关系以及 HTTP 接口，并附带一个报告每个测试耗时的扩展。

## 一次扫描能回答的问题

在重构、代码评审或接手陌生项目时，你往往需要快速得到答案：

- 项目里有哪些类 / 接口 / 枚举 / record？各自有多少方法与字段？
- 类与类之间**谁依赖谁**？用到了哪些第三方库和 JDK API？
- 代码是否按 **controller / service / repository / config / dto** 的约定组织？哪些部分是测试代码？
- 对大型项目来说，**并发解析到底有没有变快**？
- 代码里是否存在**安全或质量缺陷**（资源泄漏、SQL 注入、硬编码凭据、空 catch 块、弱加密、路径穿越、线程不安全的共享状态、SSRF……）？

本工具使用 Spoon 将源码解析为 AST（NoClasspath 模式——**源码无需可编译**），一次扫描即可回答上述全部问题，并在 Web UI 中可视化。

> 注意：NoClasspath 模式只做语法/结构层面的解析，不会解析注解的运行时语义。

## 功能特性

| 功能 | 说明 |
|---|---|
| 源码解析 | 支持单文件 / 递归目录；提取类型、注解、字段、方法签名、继承与实现关系 |
| 依赖报告 | 内部依赖图 + 按包聚合的第三方 / JDK 依赖（类型数、引用数） |
| 并发扫描 | 文件分批 → 每批独立 Launcher → 线程池并行解析 → 确定性合并 |
| 文件分类 | 按架构分层（controller/service/repository/config/dto/model/exception/util/application/other）、类型种类（class/interface/enum/record/annotation）以及是否为测试代码分类 |
| 规则检查 | 来自 `rules.json` 的 10 条规则（key 与 Sonar 对齐）：按规则分组输出问题列表，并带严重级别标识 |
| Web UI | 两个顶层标签：**AI Scanner**（路径输入与扫描结果）与 **Invoker**（按类名/文件名查询并展示调用关系） |
| Invoker 查询 | 支持按简单类名、全限定名或文件名（`OrderService.java`）查找类型；展示 Spoon 解析出的结构，以及双向调用关系——**调用谁（calls out）**与**被谁调用（called by）**——附方法签名、调用类型（`invoke` / `new`）与行号；解析索引按项目缓存 |
| 测试耗时 | JUnit 5 扩展自动打印每个测试方法的执行耗时 |

## 架构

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

**关键设计点**

- **并发扫描：** 单个 Spoon `Launcher` 构建模型是单线程的（受 JDT 限制），因此策略是“文件分批 → 每批一个独立 Launcher → 固定大小线程池 → 按全限定名排序合并”。对小项目（<10 个文件）而言，每批的 JVM 预热开销可能超过并行收益；大型项目收益明显。线程数 `<= 0` 表示自动（`min(核数, 8)`）。
- **韧性：** 排除 build/target/.git 目录；批次失败时降级为逐文件解析并跳过有问题的文件（给出告警）；跨文件重复的类型定义会被去重并告警，而不是让整次扫描失败。
- **依赖提取：** 基于 `CtType.getReferencedTypes()`，分两层输出（内部依赖图 + 外部包聚合）；过滤掉基本类型与 `<nulltype>` 之类的噪声。
- **规则检查：** 规则引擎从 `rules.json` 加载元数据，每条规则对应一个 detector（R1–R10）。编辑规则文档即可改规则，无需改动代码。某条规则失败不影响其他规则。
- **分类规则：** 优先匹配包名后缀，其次回退到类名后缀，含 `main` 方法则归类为应用入口。
- **调用关系（Invoker）：** 从 `CtInvocation` 与 `CtConstructorCall` 节点提取，按所属类型与方法归组，仅保留目标为项目内类型的边（过滤自递归）。两个方向都预先建索引，因此“调用谁”与“被谁调用”都是查表而非重新遍历。索引按项目路径缓存，并通过文件路径、大小、修改时间的指纹判断是否失效。

## 技术栈

| 技术 | 用途 |
|---|---|
| Java 17 | 运行时 / 编译目标 |
| Maven 3.9 | 构建与打包（maven-shade-plugin 生成可执行 fat jar） |
| [Spoon 11.5.0](https://central.sonatype.com/artifact/fr.inria.gforge.spoon/spoon-core) | 源码解析 AST（内含 Eclipse JDT） |
| JDK HttpServer | 内嵌 HTTP 服务与静态页面（零额外依赖） |
| JUnit 5 | 单元 / 集成测试（JUnit Platform + Surefire） |
| SLF4J + slf4j-simple | Spoon 内部日志（级别设为 warn 以去除噪声） |

## 项目结构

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

## 运行方式

### 环境要求

- JDK 17+
- Maven 3.9+（或直接使用打包好的 fat jar）

### 构建与测试

```bash
mvn test          # run all 52 tests
mvn clean package # package (produces the executable fat jar with dependencies)
```

### 命令行扫描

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

页面分为两个顶层标签。**AI Scanner** 保留原有扫描流程：

打开 <http://localhost:8080/>，输入项目路径（或点击 **Browse…** 选择），然后点击 **Start Scan**，即可看到：

- 解析的类型数量、**串行扫描耗时**、**并发扫描耗时**、**加速比**、使用线程数、总耗时
- 按规则分组的代码问题（严重级别标识、Sonar key、风险说明）以及完整的问题明细列表
- 架构分层归类、类型列表（种类 / 是否测试 / 方法数 / 字段数）、内部依赖图

也可以直接调用 API：

```bash
curl -X POST http://localhost:8080/api/scan \
  -d "path=/path/to/project&threads=4"
```

JSON 响应包含 `typeCount`、`sequentialMs`、`concurrentMs`、`totalMs`、`threadsUsed`、`ruleMs`、`issueCount`、`ruleSummary`、`issues`、`layers`、`types`、`internalDeps`。

若要在页面上浏览目录：`GET /api/browse?path=...` 会列出子目录（附带 Maven/Gradle 项目标识与 `.java` 文件数）。

**Invoker** 回答“这个类是什么、谁在调用它？”：输入项目路径，再输入类名（`OrderService`）、全限定名（`app.OrderService`）或文件名（`OrderService.java`）。页面会展示 Spoon 解析出的结构——注解、`extends`/`implements`、字段、方法——以及双向调用关系：**Calls Out**（本类 → 项目内的被调方）与 **Called By**（项目内的调用方 → 本类），每行附方法签名、调用类型（`invoke` / `new`）与行号。类型名可点击，便于沿调用图继续跳转；Spoon 索引按项目缓存，文件变化时自动重建。

```bash
curl -X POST http://localhost:8080/api/invoke \
  -d "path=/path/to/project&query=OrderService"
```

Invoker 的响应包含 `typeCount`、`indexMs`、`queryMs`、`cached`、`matchCount` 与 `matches`；每个 match 含 `name`、`kind`、`layer`、`file`、`annotations`、`extends`、`implements`、`fields`、`methods`、`callsOut`、`calledBy`、`references`。

### 在 IDE 中运行

用 IntelliJ IDEA 打开项目，运行 `App`（入口示例）、`JavaFileReader`（命令行扫描）或 `ScanServer`（Web 服务），也可以直接运行任意测试类。引用外部项目路径的测试在该目录不存在时会自动跳过（`Assumptions.assumeTrue`），因此在任何环境下都能正常工作。
