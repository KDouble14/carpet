# carpet · 实施计划

> **状态**：v3.1 · **最后更新**：2026-12-05
>
> 本文是这个项目的唯一事实来源（single source of truth）。
> 开始某一期之前读对应章节；做完了回来勾选复选框，并把**实际踩到的坑**补进该期小节。
> 这里只写「做什么 / 到什么程度算完 / 为什么这么定」，不写实现代码。
>
> **v2 相对 v1 的变化**
> 项目定名 `carpet`，代码库在 `F:\carpet`；技术栈按本机实际情况重定（便携 JDK 21，不碰任何全局配置）；
> 默认只给本机用、改一个配置即可开放局域网；P4 从「Claude Code 协议」改为「Codex 原生的 Responses 协议」；
> agent 接入改为「生成可复制片段」而不是「改写配置」；补充中转站场景要点、UI 规范和 GitHub 上线清单。
>
> **v3 相对 v2 的变化**
> 定下 GitHub 账号、MIT、暂不做 Docker；新增 **Java 原生托盘**（同一个 jar，不引入 Tauri / Electron）；
> 多协议翻译定为「统一内部模型 + 三个主流协议（Chat Completions / Responses / Anthropic Messages）」；
> D5 核对完成（Spring Boot 4.2.0、Jackson 3、Flyway 无 SQLite → 自写迁移器）；新增 §2.5「助手需要的写权限」与 §3.6「托盘设计」。
>
> **v3.1 相对 v3 的变化**
> 账号是 `KDouble14`（仓库 / pom `url` / LICENSE 都用它）；但 **Java 包名按规范全小写**，保持 `io.github.kdouble.carpet`
> ——包名不允许大写字母，和用户名大小写不一致是正常的，不是笔误；
> **P0 已完成并实测通过**（`build.cmd verify` 绿、31 项冒烟全过），代码已进 git（`github.com/KDouble14/carpet`）；
> 新增 `.gitattributes` 固定行尾（除 `.cmd` 一律 LF），保证迁移脚本的校验和跨机器一致；新增 `start.cmd` 锁 JDK 21。

---

## 0. 一页纸摘要

| 项 | 内容 |
|---|---|
| 项目名 | `carpet`，代码库 `F:\carpet`，仓库 `github.com/KDouble14/carpet`（MIT） |
| 一句话 | 一个本地运行、可对局域网开放的 LLM 网关：把多个中转站和厂商的 Key、模型池化成一个 OpenAI 兼容端点；Key 或模型失效时自动转移，每次调用都能看到真实模型与真实花费。 |
| 给谁用 | 先是自己（Codex、DSH），之后是局域网里的同事。默认只监听本机，改一个环境变量即开放 |
| 后端 | Java 21（Temurin，便携版）+ Spring Boot 4.2.0 + Spring MVC（虚拟线程）+ SQLite |
| 前端 | Vue 3 + Vite + TypeScript + Element Plus + ECharts；简洁、圆角、蓝白 |
| 形态 | 单体服务 + 同进程托管的网页管理台 + Java 原生托盘（**不做 Electron / Tauri 桌面壳**） |
| 协议 | 入口 / 出口：OpenAI Chat Completions、OpenAI Responses、Anthropic Messages（统一内部模型，见 D13） |
| 参考 | [magpie](https://github.com/yetone/magpie)（MIT，只读参考，该仓库不收 PR） |
| 期数 | P0–P5 共六期，每期有硬性验收标准 |
| 简历一句话 | 见 §8，每期做完回填 |

---

## 1. 定位与边界

### 1.1 一句话定位

> **把「换模型」和「换 Key」从业务代码里拿出来，做进一个自己能看懂的中间层。**

### 1.2 目标（Goals）

1. 客户端只认一个 OpenAI 兼容端点，换厂商、换中转站不改客户端代码。
2. 一把 Key 失效、余额没了、模型下线了，请求能自动转移，客户端尽量无感。
3. 跨模型转移必须**可见**：响应里能看出真实用了哪个模型、为什么换。
4. 每次调用都有 token 用量和成本记录，数据能对得上账。
5. 默认只给本机用；需要时改一个配置就能给局域网用，且不是事后补丁。
6. Codex（Responses）、Claude Code（Anthropic Messages）这类「说别的方言」的工具也能原生接入。
7. 托盘常驻：悬停看今日用量与 Key 状态摘要，点击弹出状态面板。
8. 全部代码自己写，每个技术决策都能讲清取舍。

### 1.3 非目标（Non-goals）—— 这一节比 Goals 更重要

明确**不做**，防止范围失控。每一条都是「看起来该做、实际会毁掉项目」的：

| 不做 | 理由 |
|---|---|
| 订阅账号池（读 Claude Code / Codex 登录态、翻系统 Keychain、桥接官方 CLI） | 这是平台对抗不是工程。有法律风险、随时会被封杀、面试也说不清 |
| 多租户 / 用户注册 / 充值 / 兑换码 | 商业逻辑，不是技术问题 |
| 桌面客户端壳（Electron / Tauri / Wails）、TUI | 壳是包装不是技术。托盘用 Java 原生实现（同一个 jar），见 D9 |
| 自动改写任何 agent 的配置文件 | 风险大收益小，见 D11 |
| 100+ 个 agent 的适配 | 纯体力活。只保证 Codex、DSH、Claude Code，以及任何说三种主流协议的工具 |
| Gemini 协议（可选，排在三主流协议之后）、Realtime / Audio / Video / Rerank / Embeddings | 范围失控的源头 |
| 隐私打码、WebDAV/S3 同步、远程 carpet、mTLS | 都是好功能，都不是这个项目的重点 |
| Docker | 本机没有 Docker，先用 jar 启动；以后装了 Docker Desktop 再补（P5 可选） |
| 训练或微调模型 | 完全无关 |

> 规则：任何新想法先写进 §9 开放问题，不要直接开工。项目死于「顺手加一个」。

### 1.4 参考 magpie：抄什么、不抄什么

**抄**（它文档里最值钱的四点）

1. **命名空间约定**：模型 ID 一律 `provider/model`，路由组一律 `group/name`。
2. **失败三分法**：区分「请求的问题 / 凭证的问题 / 上游的问题」，而不是简单的成功失败。
3. **降级可见性 + 粘性路由**：跨模型降级必须打标记；会话要粘在同一个 Key 上，否则会打碎厂商的 prompt cache，成本反而更高。
4. **访问边界的做法**：本机宽松、远程必须带 Key。

**不抄**

- 订阅池、插件系统、桌面壳、隐私打码、MCP hub、网关 Key 的复杂配额体系。
- 它的实现形态（Go 单二进制）。

---

## 2. 技术选型

### 2.1 总览

| 层 | 选型 | 备注 |
|---|---|---|
| 语言 / 运行时 | Java 21（LTS） | 虚拟线程需要 21 |
| 框架 | Spring Boot 4.2.0 | 已核对，见 D5 |
| Web 层 | Spring MVC + 虚拟线程 | 见 D1 |
| 上游 HTTP 客户端 | JDK 内置 `java.net.http.HttpClient` | 见 D2 |
| 持久化 | SQLite（WAL）+ Spring `JdbcClient` | 见 D3 |
| 迁移 | 自写迁移器（Flyway 没有 SQLite 模块） | 见 D4 |
| JSON | Jackson 3（Boot 4 默认，`tools.jackson`） | 唯一入口 `common/Json` |
| 日志 | SLF4J + Logback | 每个请求带 `trace_id` |
| 测试 | JUnit 6 + Mockito 5 + AssertJ（`spring-boot-starter-test`） | 路由与状态机必须有单测 |
| 托盘 | Java AWT `SystemTray` + Swing 弹窗 | 见 D9、§3.6 |
| 前端 | Vue 3 + Vite + TypeScript | |
| UI 库 | Element Plus（CSS 变量换肤） | 见 §3.5 |
| 图表 | ECharts | 用量与成本 |
| 状态管理 | Pinia | |
| 包管理 | npm（随 Node 自带） | 项目级 `.npmrc` 指向 npmmirror；缓存放项目内 |
| 构建 | Maven（单模块） | 见 D6、D12 |

### 2.2 关键决策与理由

每条都写成「选了什么 / 备选 / 为什么 / 以后想改怎么办」，因为**面试官问的就是这些**。

---

**D1 · Web 层：Spring MVC + 虚拟线程（不用 WebFlux）**

- **备选**：WebFlux + `WebClient` + `Flux<DataBuffer>`。
- **为什么**：
  1. 流式转发只需要「边读边写」，不需要真正的背压——HTTP/1.1 的 SSE 本身没有背压语义。
  2. 阻塞式代码心智负担低，堆栈清晰，调试成本远低于 Reactor。
  3. 虚拟线程（JDK 21 正式特性）已经解决「阻塞占线程」的问题，MVC 的主要劣势消失。
- **代价**：极端并发下不如 WebFlux。但本项目并发量级是「几十路」，完全够。
- **以后要改**：`ProviderClient` 是接口，换一个 WebFlux 实现即可，路由与状态机不动。
- **本机约束**：虚拟线程只有 JDK 21 才有（JDK 17 没有），所以装了便携版 JDK 21，见 §2.3。

---

**D2 · 上游 HTTP 客户端：JDK `HttpClient`**

- **备选**：OkHttp / `RestClient` / Apache HttpClient。
- **为什么**：零额外依赖；`BodyHandlers.ofInputStream()` 天然流式；配合虚拟线程时「阻塞读」是合理写法。
- **必须做**：设置连接超时和请求级超时，否则上游挂起会永久占住执行线程。
- **注意**：个别中转站在 HTTP/2 下 SSE 表现异常，所以实现里锁了 `HTTP_1_1`，并把每个 provider 的实际表现记进文档。

---

**D3 · 数据访问：SQLite（WAL）+ `JdbcClient`（不用 MyBatis / JPA）**

- **备选**：MyBatis（v1 的选择）/ Spring Data JPA / H2 / PostgreSQL。
- **为什么换掉 MyBatis**：表不到十张、SQL 都简单；`JdbcClient` 是 Spring 自带的，零额外依赖，少一层映射，也避开 MyBatis starter 在新版本 Spring Boot 上的兼容风险。需要时再换，成本很低。
- **为什么是 SQLite**：单机零外部依赖；数据就是一个文件，用户能直接看见；WAL 模式下读写可并发。
- **关键约束**：SQLite 的**写**是串行的，而请求日志是高频写，所以——
  - **日志必须异步批量写**：内存队列 → 定时（如 500ms）或满 N 条时批量 insert。
  - 查询与写路径不抢同一把锁。
- **实现细节**：连接池参数 `journal_mode=WAL`、`busy_timeout=5000`、`foreign_keys=ON`、`synchronous=NORMAL` 通过 Hikari 的 `data-source-properties` 下发；可空列用手动 `getLong/getInt + wasNull` 读取，避开驱动的 `getObject(Class)` 差异。
- **以后要改**：表结构保持朴素，换 PG 只需改连接与迁移脚本。

---

**D4 · 数据库迁移：自写迁移器（已定）**

- **已核对（2026-12-05）**：Maven Central 上没有 `flyway-database-sqlite`，Flyway 官方不支持 SQLite；Boot 4.2 的 `spring-boot-starter-flyway` 因此也用不上。
- **结论：自写迁移器**（已实现：`store/migration/SchemaMigrator`，约 60 行）——
  `schema_migrations(version, name, checksum, installed_at)` + 按版本顺序执行 `db/sqlite/V{n}__{name}.sql` + SHA-256 校验和。
- 规则：已执行过的脚本不改；要改表结构就追加新的 `V` 脚本。脚本内容变了只告警、不重跑。

---

**D5 · Spring Boot 版本：4.2.0（已核对）**

- **现状**（2026-12 查 Maven Central）：最新稳定版 4.2.0；3.5 线最后一个是 3.5.16。
- **为什么倾向 4.2.x**：3.5 的 OSS 维护期已结束；carpet 是一个对局域网开放的网络服务，需要持续的安全补丁；简历上也更贴近当前主流。
- **核对结果（2026-12-05）**：
  - [x] starter：`spring-boot-starter-webmvc`（Boot 4 的新名字，内部 = starter + jackson + tomcat + http-converter + webmvc）、`spring-boot-starter-jdbc`、`spring-boot-starter-validation`、`spring-boot-starter-test`（JUnit 6.1.3 / Mockito 5.24 / AssertJ 3.27）在 4.2.0 都存在
  - [x] JSON：Boot 4.2 默认 **Jackson 3**（`tools.jackson.core:jackson-databind:3.1.8`），`ObjectMapper` 的包名是 `tools.jackson.databind`，异常全是 unchecked；项目统一走 `common/Json` 一个入口
  - [x] Flyway：无 SQLite 模块 → 见 D4
  - [x] 虚拟线程：显式写 `spring.threads.virtual.enabled=true`，不依赖默认值
  - [ ] IDEA 2024.2.4 能正常导入并运行（等首次打开项目时验证；Maven 构建不依赖 IDEA）
- **结论：用 4.2.0。** sqlite-jdbc 用 3.54.1.0（Boot 的 BOM 不管理它，pom 里显式声明）。

---

**D6 · 模块划分：单 Maven 模块 + 严格包边界**

- **为什么**：多模块会在 P0 拖慢一切，而 P0 的目标是「尽快跑通一个请求」。
- **约束**（靠纪律替代物理边界）：
  - `router` 包不许 import `web` 包
  - `provider` 包不依赖 Spring Web
  - 跨层调用一律走接口
- **拆分条件**：适配器超过 3 个（预计 P4 之后）再拆成 Maven 多模块。

---

**D7 · 流式响应写法：直接写 `OutputStream`，不用 `SseEmitter`**

- **为什么**：`SseEmitter` 有自己的事件拼装模型，而转发的上游 payload 已经是 SSE，用它等于「解析再拼回去」，容易破坏格式。
- **P0–P3 原则**：网关**不解析响应体**，原样透传字节。P4 做协议翻译时才解析（见 D13 的「退回透传」约束）。

---

**D8 · 密钥存储**

| 密钥 | 存法 | 理由 |
|---|---|---|
| 上游 API Key（中转站/厂商） | AES-256-GCM 加密后入库（密文 = 12 字节随机 IV ‖ ciphertext），主密钥来自环境变量 `CARPET_MASTER_KEY` 或 `data/master.key`（仅本用户可读） | 还需要拿明文去调上游 |
| 网关 Key（发给客户端的 `cp_xxx`） | **只存 SHA-256 哈希** | 只需校验，不需要还原 |
| 展示 | 永不返回明文，只给 `sk-****1234` 形式的提示 | |

---

**D9 · 产品形态：网页管理台 + Java 原生托盘，不做桌面客户端壳**

- **为什么是网页管理台**：carpet 是常驻本地服务，管理台只是它的控制面板。
  1. 一个产物：`java -jar carpet.jar`，浏览器打开就能用。
  2. 局域网场景下，同事在任何设备打开 `http://<ip>:8787` 即可，**不用逐台装客户端**。
  3. 桌面壳是第二套技术栈（打包、签名、升级），对简历没有技术增量。
- **为什么托盘用 Java 原生（AWT `SystemTray` + Swing 弹窗）**：需求是「悬停 / 点击图标能看到当前 Key 与用量」。
  用 JDK 自带的 `SystemTray` 实现就在同一个 jar 里，零新依赖、跨平台，启动即出现；
  悬停 → 文字摘要（tooltip），点击 → Swing 状态面板（内容见 §3.6）。
- **不做**：Electron / Tauri 壳。若以后想要 HTML 样式的托盘面板或开机自启，再用 Tauri 包一层，前端代码一行不改。
- **约束**：无显示环境（headless / 容器）时自动跳过托盘；托盘线程不直接查库，读的是 `meter` 维护的内存聚合值。

---

**D10 · 访问边界：默认只给本机，局域网靠配置开放**

- 默认 `CARPET_LISTEN=127.0.0.1`。改成 `0.0.0.0` 就对局域网开放，**不改代码，P0 起就可用**。
- **为什么从第一天就按局域网设计**：事后补鉴权才是贵的；保持关闭只是改一行配置。
- 完整规则见 §4.9。一句话：**网关接口**本机宽松、远程必须带 Key；**管理接口**永远只在本机。

---

**D11 · agent 接入：生成可复制片段，不自动改写任何配置**

- **为什么**：自动改写别人的配置文件，风险（写坏、丢注释、原子性）远大于收益。
- **做法**：管理台提供「接入」页面，针对 Codex / DSH / Claude Code 生成可复制的配置片段，由用户自己粘贴。
- 因此「改写时如何保留注释」这个问题**在本项目里不存在**。

---

**D12 · 前后端打包：Vite 产物进 jar**

- 开发：Vite dev server，`/api` 与 `/v1` 代理到 `127.0.0.1:8787`。
- 发布：`npm run build` 的产物由 Maven 作为资源打进 jar，Spring Boot 直接托管。
- 不用 `frontend-maven-plugin`（它会自己再下一份 Node，且和 nvm 的环境重复）。
- npm 缓存放项目内 `.npm-cache/`（gitignore），这样构建只写 `F:\carpet` 一棵目录树。

---

**D13 · 多协议翻译：统一内部模型，入口 / 出口各做适配器**

- **范围**（已定）：三个主流协议——OpenAI Chat Completions、OpenAI Responses、Anthropic Messages。Gemini 先不做。
- **不做成两两翻译**：3 个协议两两互转要写 6 条路，加第 4 个就变 12 条。改成「协议 → 统一内部模型 → 协议」：
  每个协议只有**入口适配器**（它的请求 → 内部模型；内部事件流 → 它的流式事件）和**出口适配器**（内部模型 → 它的请求；它的响应 / 流 → 内部事件流）。
  3 个协议 = 6 个适配器，新增协议只加 2 个。
- **出口默认 Chat Completions**：绝大多数中转站只认它。provider 可配置自己原生支持的协议（如某些站的 Claude 只走 `/v1/messages`）。
- **硬约束**：所有入口走同一个 `RouterService`——选路、故障转移、粘性、健康状态与协议无关。

---

### 2.3 本机环境（事实记录）

> 原则：**只新增目录，不改任何已有全局配置**。本机的 Java 8 / 17 项目不受影响。

| 组件 | 位置 | 版本 | 来源 | 动没动系统 |
|---|---|---|---|---|
| JDK（carpet 用） | `E:\java\jdk-21` | Temurin 21.0.13.1+2 LTS | 2026-12-05 安装，便携 zip，SHA-256 已校验 | 否：不加 PATH、不改 JAVA_HOME |
| 既有 JDK / JRE | `E:\java\java17`、`E:\java\java8`、`E:\java\jre1.8` | 17.0.11 / 8u421 | 原有 | 不碰。全局 `JAVA_HOME` 仍指向 `jre1.8` |
| Maven | `E:\maven\apache-maven-3.9.5` | 3.9.5 | 原有 | `conf\settings.xml` **一个字不改**（镜像已是阿里云）。已验证可在 JDK 21 上运行 |
| Maven 本地仓库（carpet） | `E:\maven\carpet` | — | 已建好 | carpet 的依赖只下到这里 |
| Node / npm | `E:\nvm\node\nodejs`（nvm-windows） | 22.17.0 | 原有 | 不碰 |
| Git | `C:\Program Files\Git` | — | 原有 | 不碰 |
| IDE | `E:\idea\IntelliJ IDEA 2024.2.4` | 2024.2.4 | 原有 | 只在**项目级**设置里选 JDK 21 |
| SQLite | 内嵌在 jar 里（`sqlite-jdbc`） | 3.54.1.0 | **无需安装** | 否 |
| Docker | — | 无 | 本机未安装 | 暂不做，见 P5 |
| 端口 | carpet 网关 `127.0.0.1:8787` | — | — | 与现有本地 Codex++ 网关（57321）不冲突 |

### 2.4 构建与运行约定

**目录里有两个「只属于本机」的文件，不提交 git：**

```
F:\carpet\
├── build.cmd                      # 先把 JAVA_HOME 指到 E:\java\jdk-21（仅当前进程），再调用 mvn
├── .mvn\maven.config.example      # 模板，提交；内容是 -Dmaven.repo.local=E:/maven/carpet
└── .mvn\maven.config              # build.cmd 首次运行时从模板复制；可按需改路径
```

命令行一律用 `build.cmd` 代替直接敲 `mvn`：`build.cmd package` / `build.cmd test` / `build.cmd run`（= `spring-boot:run`）。

**IDEA（首次打开项目时设置一次，都是项目级）：**

1. Project SDK 选 `E:\java\jdk-21`。
2. Settings → Build Tools → Maven → Runner → JRE 选同一个 JDK。
3. 若 Local repository 没有自动识别成 `E:\maven\carpet`，手动填上。

**npm：** 项目根放 `.npmrc`，`registry=https://registry.npmmirror.com`；缓存放 `.npm-cache/`。

**联调工具（不依赖真实中转站、不碰真实 Key）：**

```
tools\
├── mock-upstream.mjs   # 假的 OpenAI 上游：JSON / SSE / 401 / 400 / 中途断流，零依赖，node 直接跑
└── smoke.ps1           # P0 冒烟测试：起假上游 + carpet，逐条跑 P0 验收；用临时数据目录，跑完自动清理
```

`powershell -ExecutionPolicy Bypass -File tools\smoke.ps1` 全绿 = 34 项检查通过（P0 验收 1–7、9；第 8 条 DSH 接入已实测完成）。
假上游的 Key 固定是 `good-key`，任何别的 Key 返回 401；它还会像真实中转站一样拒绝带 `/` 的模型名。

### 2.5 助手需要的写权限（给 DSH 授权用）

carpet 的全部开发只需要对**两个目录**有写权限，其余都只读 / 只执行：

| 目录 | 用途 | 写入者 |
|---|---|---|
| `F:\carpet` | 源码、`target/`、`data/`（SQLite、主密钥、日志）、`.git`、npm 缓存、`web/node_modules` | 助手 + 你 |
| `E:\maven\carpet` | Maven 本地仓库（依赖只下到这里） | Maven |

**只读 / 只执行、不会写**：`E:\java\jdk-21`、`E:\maven\apache-maven-3.9.5`（含 `conf\settings.xml`）、`E:\nvm`、`C:\Program Files\Git`、`E:\idea`、`~/.codex`、`~/.dsh`。
**不碰系统设置**：PATH、JAVA_HOME、注册表、计划任务一律不动。
**危险操作仍会先问**：删除 `F:\carpet` / `E:\maven\carpet` 之外的东西、改任何已有配置文件、`git push`——即使放开权限也照这个规则走。

> 若 DSH 的工作区只能指定一个目录：把工作区设为 `F:\carpet` 后只剩 Maven 仓库在范围外。
> 那种情况下可以改为 `.mvn/maven.config` 指向 `F:\carpet\.m2`（单目录闭环），代价是偏离你 `E:\maven\<项目>` 的习惯——见 §9 Q7，由你定。

---

## 3. 架构

### 3.1 分层与依赖方向

```
                    ┌──────────────────────────────┐
  浏览器 (Vue)  ───► │  admin   管理接口（仅本机）    │
                    └──────────────┬───────────────┘
                                   │
  OpenAI 兼容客户端 ───────────────►│
  (DSH / curl / 其他)              │
                    ┌──────────────▼───────────────┐
                    │  gateway  协议入口 + 流式搬运   │  ← P0: Chat Completions
  Codex ───────────►│                              │  ← P4: Responses / Anthropic Messages
  Claude Code ─────►│                              │
                    └──────────────┬───────────────┘
                                   │
                    ┌──────────────▼───────────────┐
                    │  router   选路 / 降级 / 健康    │  ← 所有判断都在这里，协议无关
                    └──────────────┬───────────────┘
                                   │
        ┌──────────────────────────┼──────────────────────────┐
        │                          │                          │
┌───────▼───────┐        ┌─────────▼─────────┐      ┌─────────▼─────────┐
│ provider      │        │ meter  计量 / 成本  │      │ store  持久化      │
│ 协议适配器      │        │  (P3) + 托盘数据源   │      └───────────────────┘
└───────┬───────┘        └───────────────────┘
        │ HTTP
        ▼
  中转站 / 厂商 API
```

**依赖方向单向向下**：`router` 不知道 HTTP 的存在，`provider` 不知道路由策略。

### 3.2 目录结构（后端）

包根：`io.github.kdouble.carpet`。

```
src/main/java/io/github/kdouble14/carpet/
├── CarpetApplication.java
├── common/            # ApiError（OpenAI 错误体）、ApiException、GlobalExceptionHandler、Json
├── config/            # CarpetSettings、CarpetConfig（建数据目录）
├── auth/              # AccessFilter（网关 Key 校验、本机/远程判定、Host/Origin 校验）、Loopback
├── tray/              # Java 原生托盘：图标、tooltip、状态面板        (P3)
├── admin/             # 管理接口（仅本机）
│   ├── ProviderController
│   ├── ProviderKeyController
│   ├── ModelController
│   ├── GatewayKeyController
│   ├── GroupController            (P2)
│   ├── UsageController            (P3)
│   └── AgentSnippetController     # 生成 Codex / DSH / Claude Code 接入片段 (P3/P5)
├── gateway/
│   ├── ChatCompletionsController  # POST /v1/chat/completions
│   ├── ResponsesController        # POST /v1/responses        (P4)
│   ├── AnthropicMessagesController# POST /v1/messages         (P4)
│   ├── ModelListController        # GET  /v1/models
│   └── stream/                    # SseForwarder：流式搬运
├── router/
│   ├── RouterService              # 选路主流程（协议无关）
│   ├── ModelResolver              # provider/model 与裸名解析
│   ├── KeySelector                # Key 池选择 + 粘性
│   ├── FailureClass               # 失败分类
│   ├── FailureClassifier          # 状态码 + 错误码 + 关键词 → 分类
│   ├── KeyHealth / HealthState    # 状态机
│   ├── GroupResolver              # 路由组与降级链
│   └── GuardEvaluator             # 兼容性闸门
├── provider/
│   ├── ProviderClient             # 接口：上游调用
│   ├── UpstreamResponse           # 原始响应（status / contentType / 字节流）
│   ├── openai/                    # 出口：OpenAI Chat Completions（覆盖绝大多数中转站）
│   ├── anthropic/                 # 出口：Anthropic Messages            (P4)
│   ├── canonical/                 # 统一内部模型：请求 / 响应 / 流事件   (P4)
│   └── translate/                 # 入口适配器：responses / anthropic → 统一模型 (P4)
├── meter/
│   ├── TokenMeter
│   ├── PriceBook
│   ├── CostCalculator
│   └── LogWriter                  # 异步批量落库
└── store/
    ├── entity/                    # Provider / ProviderKey / ModelRow / GatewayKey（record）
    ├── repository/                # JdbcClient 查询
    ├── migration/                 # SchemaMigrator + db/sqlite/V*.sql
    └── crypto/                    # MasterKeyProvider、CryptoService（AES-GCM）、TokenHash
```

### 3.3 一次请求的生命周期（P1 之后的完整链路）

```
1. 收到 POST /v1/chat/completions（或 /v1/responses、/v1/messages）
2. auth：判定本机/远程，校验网关 Key，发 traceId
3. 入口适配器：取出 model / stream 用于选路（P0 只 peek 两个字段；P4 翻译成内部模型）
4. 解析模型标识
     group/xxx      → 展开成候选链
     provider/model → 候选链只有它自己
5. 逐个候选尝试：
   a. 取该模型可用的 Key（优先级 → 权重 → 粘性，过滤掉不可用的）
   b. Guard 检查（上下文窗口 / tools / vision / 价格）
   c. 发上游请求
   d. 成功 → 记录实际模型与耗时，进入 7
      失败 → 分类（FailureClass）→ 更新健康状态 → 换 Key / 换模型 / 直接返回
6. 候选链耗尽 → 503，body 列出每个候选的失败原因
7. 流式：边读上游边写客户端；客户端断开则立刻关上游
8. 异步写请求日志（token、成本、降级原因）
9. 返回；发生过降级则带 X-Fallback-* 头
```

### 3.4 前端结构

```
web/
├── src/
│   ├── api/               # 后端接口封装（含流式）
│   ├── styles/tokens.css  # 设计变量，见 3.5
│   ├── views/
│   │   ├── Providers.vue      # 中转站/厂商与 Key
│   │   ├── Models.vue         # 模型与能力、单价
│   │   ├── Groups.vue         # 路由组与降级顺序
│   │   ├── GatewayKeys.vue    # 发给客户端的 Key
│   │   ├── Usage.vue          # 用量与成本
│   │   ├── Agents.vue         # 接入片段（Codex / DSH / Claude Code）
│   │   ├── Chat.vue           # 简易对话，自测与演示用
│   │   └── Settings.vue       # 监听地址、局域网模式、数据目录
│   ├── components/
│   └── stores/
├── .npmrc
└── vite.config.ts         # dev 代理到 127.0.0.1:8787
```

### 3.5 UI 规范

风格关键词：**简洁、圆角、蓝白、留足空白**。全部走 CSS 变量，方便以后加深色主题。

| 变量 | 值 | 用途 |
|---|---|---|
| `--cp-primary` | `#2F6FED` | 主色（按钮、链接、选中态） |
| `--cp-primary-soft` | `#EAF1FF` | 标签底色、选中行 |
| `--cp-bg` | `#F5F7FB` | 页面背景 |
| `--cp-surface` | `#FFFFFF` | 卡片、侧栏 |
| `--cp-border` | `#E3E8F0` | 分隔线、输入框 |
| `--cp-text` / `--cp-text-2` | `#1F2A44` / `#6B7A99` | 主文字 / 次要文字 |
| `--cp-radius-lg` / `md` / `sm` | `12px` / `8px` / `6px` | 卡片 / 按钮与输入框 / 标签 |
| 阴影 | 两层极浅阴影 | 卡片，不用重投影 |

布局：左侧白色侧栏（约 240px）+ 右侧内容区（24px 内边距），内容以卡片分组。
约束：不用渐变、不用大面积深色块；一个页面只突出一个主操作。

### 3.6 托盘设计（P3）

| 交互 | 内容 | 实现 |
|---|---|---|
| 悬停（tooltip） | 一行文字：`carpet · 今日 N 次 · ¥X.XX · Key 3/4 可用 · 127.0.0.1:8787` | `TrayIcon.setToolTip`，每 10 秒刷新 |
| 左键单击 | 弹出状态面板（见下） | `JWindow`（无边框 Swing 窗口），定位在鼠标位置旁，失焦自动收起 |
| 右键菜单 | 打开管理台 / 复制网关地址 / 暂停-恢复网关 / 退出 | `PopupMenu` |

**状态面板内容**（从上到下，卡片式，沿用 §3.5 的配色）：

1. 标题行：`carpet` + 运行状态点（绿 / 黄 / 红）+ 监听地址（局域网模式显示 `LAN` 标签）
2. 今日：请求数、输入 / 输出 token、花费
3. 每个 provider 一行：名称、可用 Key 数 / 总数、状态点（HEALTHY 绿 / DEGRADED 黄 / DISABLED 灰）
4. 最近 3 条请求：客户端 → 模型（实际）→ Key 提示（`sk-****1234`），有降级的加标记
5. 底部按钮：「打开管理台」「暂停 / 恢复」

> 说明：网关没有「全局当前 Key」的概念——Key 是每个请求按路由选出来的。所以面板展示的是**每把 Key 的状态**、**最近请求用了哪把**、以及**今日按 Key 的用量**，这三样合起来才是「当前在用什么」。
> 数据来源：`meter` 顺手维护的内存聚合，托盘线程不直接查库。

---

## 4. 核心概念（写代码前必须读完）

### 4.1 命名空间约定

| 形式 | 含义 | 示例 |
|---|---|---|
| `provider/model` | 某个中转站/厂商下的某个模型 | `xf/gpt-4o` |
| `group/name` | 一个路由组 | `group/daily` |
| 裸模型名 | 全局唯一时可用；多 provider 重名时拒绝 | `deepseek-v4-pro` |

**解析顺序**：先看 `group/` 前缀 → 再按 `/` 拆分 → 最后才试裸名。有歧义时**报错而不是猜**，并列出所有候选。

### 4.2 失败分类（`FailureClass`）

所有错误必须归到下面七类之一。**这是整个容错逻辑的地基。**

| FailureClass | 触发条件 | 归因 | 可重试 | 对 Key | 对模型 |
|---|---|---|---|---|---|
| `REQUEST` | 400 参数错、schema 不合法 | 请求 | **否** | 不动 | 不动 |
| `CREDENTIAL` | 401 / 403 / invalid_api_key | Key | 否 | 直接禁用 | 不动 |
| `QUOTA` | 402 / insufficient_quota / 余额不足 | Key | 否 | 禁用（长冷却） | 不动 |
| `RATE_LIMIT` | 429 | Key / 账号 | 是（退避） | 计数，短冷却 | 不动 |
| `MODEL_GONE` | 404 / model_not_found / model_not_supported | 模型 | 否 | 不动 | 标记该模型不可用 |
| `UPSTREAM` | 5xx / 连接超时 / 读超时 | 上游 | 是 | 计数 | 不动 |
| `CONTEXT_OVERFLOW` | context_length_exceeded | 请求 + 模型 | **否** | 不动 | 记「此模型装不下」 |

> **`REQUEST` 绝不能重试。** 一次坏请求如果被重试，会把池子里所有 Key 都打到失败并禁用，造成全站瘫痪。这是真实事故模式。

### 4.3 分流决策表（`router` 的核心算法）

```
for candidate in 候选链:
    for attempt in 0..maxKeyAttempts:
        key = pickKey(candidate)
        if key == null: break              # 这个模型没有可用 Key → 换下一个模型
        if !guards.pass(candidate): break  # 不满足能力要求   → 换下一个模型
        result = call(candidate, key)
        switch classify(result):
            SUCCESS          -> return
            REQUEST          -> return 400（不重试，不动状态）
            CREDENTIAL/QUOTA -> markKeyDisabled(key); continue   # 换 Key
            RATE_LIMIT       -> markKeyDegraded(key); sleep(backoff); continue
            MODEL_GONE       -> markModelUnavailable(); break    # 换模型
            UPSTREAM         -> markKeyDegraded(key); continue
            CONTEXT_OVERFLOW -> break                          # 换窗口更大的模型
return 503，带每个候选的失败摘要
```

**P4 的约束**：所有入口必须走**同一个** `RouterService`，只是入口和出口的适配器不同。不允许出现第二套路由逻辑。

### 4.4 健康状态机

```
                连续失败 >= failThreshold
   HEALTHY ────────────────────────────────► DEGRADED
      ▲                                          │
      │ 半开探活成功                               │ 连续失败 >= disableThreshold
      │                                          ▼
      │                                      DISABLED ──冷却到期──► HALF_OPEN
      └───────────────────────────────────────────────────────────┘
```

| 状态 | 可选 | 行为 |
|---|---|---|
| `HEALTHY` | 是 | 正常参与选择 |
| `DEGRADED` | 是（排最后） | 仍可用，降权 |
| `DISABLED` | 否 | 冷却期内不选 |
| `HALF_OPEN` | 是（只放一个请求） | 成功回到 HEALTHY，失败立刻回 DISABLED |

- 冷却时间指数退避：30s → 2min → 10min → 30min（上限）。
- `CREDENTIAL` / `QUOTA` 直接进 DISABLED，不经过 DEGRADED。
- 状态落库，重启后保持（否则重启即「全部复活」，掩盖问题）。
- 管理台可手动把 Key 置为 DISABLED / HEALTHY（P0 的管理接口已支持改 `health`）。

### 4.5 路由组与降级链

**不采用「给模型排一个全局顺序」**：上游 `/v1/models` 返回的顺序没有任何语义保证；全局顺序也表达不了「这个组要便宜、那个组要强」。

```yaml
groups:
  - name: daily
    mode: order              # P2 只做 order
    members:
      - xf/deepseek-v4-pro
      - xf2/deepseek-v4-pro     # 同一模型在另一个中转站 → 跨站冗余
      - openai/gpt-4o-mini
    guards:
      require: [tools]          # 必须支持工具调用才允许降到这里
      minContext: 64000
      maxPriceRatio: 1.5        # 降级目标不能比首选贵 1.5 倍以上
    sticky: true
```

| 模式 | 行为 | 期次 |
|---|---|---|
| `order` | 按顺序，前一个不行才用下一个 | P2 |
| `rotate` | 每轮换一个 | P5 可选 |
| `smart` | 按剩余额度选 | 不做（需要订阅额度信息） |

### 4.6 降级可见性（不可省略）

跨模型降级时必须：

1. 响应里的 `model` = **实际使用的模型**，不是请求的模型。
2. 响应头带 `X-Fallback: 1`、`X-Fallback-Reason: model_gone`、`X-Fallback-Chain: a > b`。
3. 日志同时记 `model_requested` 与 `model_actual`。

> 网关最危险的失败不是报错，是**静默降级**：用户以为在用强模型，其实在用便宜的，效果差了还查不出原因。
> P0–P3 的字节透传路径改不了响应里的 `model`，所以 P2 会引入「改写 `model` 字段」的最小解析——只动这一个字段。

### 4.7 粘性路由

同一会话尽量粘在同一个上游 Key 上。原因：厂商的 prompt cache 按「同一账号 + 相同前缀」命中；每轮换 Key 会让缓存全部失效，**成本可能翻几倍**。

- 粘性键：`hash(网关Key + 会话标识)`；会话标识优先取请求里的 `user` 字段，没有则取前几条消息的哈希。
- 存内存（Caffeine，TTL 30 分钟）；Key 进入 DISABLED 时失效。

### 4.8 token 计量与成本

- **来源优先级**：上游返回的 `usage` → 没有则用分词器估算并标 `estimated=1`。
- **流式拿不到 usage 是常态**：必须给上游加 `stream_options.include_usage=true` 才会在最后一个 chunk 里带 usage；个别中转站不支持，那就走估算。
- **必须记录**：`input_tokens`、`output_tokens`、`cache_read_tokens`、`cache_write_tokens`、`reasoning_tokens`。
- **成本**：`Σ(token × 单价) / 1e6`。单价挂在 `model` 行上（`model.id = provider/model`），所以同一模型在不同中转站可以有不同价格。
- **核账要求**：拿一个中转站的真实账单对一次，**误差 < 1%**。

### 4.9 网关 Key 与访问边界（P0 已实现）

| 接口 | 本机（loopback） | 局域网（非 loopback） |
|---|---|---|
| 网关接口 `/v1/**` | 不带 Key 也放行（记为 `local`）；带了则必须有效 | **必须**带有效且启用的网关 Key |
| 管理接口 `/api/admin/**` | 放行，但校验 `Host` 必须是本机地址，且 `Origin` 存在时必须等于自身 | **一律拒绝** |

- 管理接口的两条校验分别防：浏览器里的恶意网页跨站调用（`Origin`），以及 DNS rebinding（`Host`）。
- 网关 Key 形如 `cp_` + 32 个 URL 安全字符，只存哈希，明文只在创建时显示一次；可限定可用模型（`allowed_models`，P5 启用）。
- 局域网开关 **P0 起就可用**：环境变量 `CARPET_LISTEN=0.0.0.0`（或 `--server.address=0.0.0.0`）。P5 再补管理台里的开关界面和每个 Key 的日限额。

### 4.10 中转站场景要点

1. **中转站在 carpet 眼里就是一个 provider**：一个 `base_url` + 一种协议 + 一组 Key，不管它背后转了多少家。
2. **同一模型名会出现在多个 provider**：建一个路由组把它们列进去，就得到跨站冗余，同时避免裸模型名的歧义。
3. **中转站的 `/v1/models` 通常只有 ID，没有能力和价格**：能力字段按模型名规则给默认值，管理台可改；models.dev 只作参考。
4. **错误码不标准**：有的中转站对「模型不存在 / 无权限」返回 400 或 503 而不是 404。分类器要支持**按 provider 配置错误码重映射**（例如把某站的 400 + `model not found` 文本归为 `MODEL_GONE`）。
5. **单价与官方不同**：所以单价必须可手填，且按 provider 区分（见 4.8）。
6. **部分中转站只开放某一种协议**：例如 Claude 模型只有 `/v1/messages`。这是 P4 要做 Anthropic **出口**适配器的原因（见 D13）。

---

## 5. 数据模型

> 表名全小写下划线；所有表带 `created_at` / `updated_at`（epoch ms）。V1 建表脚本：`src/main/resources/db/sqlite/V1__init.sql`。

### 5.1 `provider` 中转站 / 厂商

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | TEXT PK | 如 `xf`；小写字母 / 数字 / `- _ . :`，最长 64 |
| `name` | TEXT | 显示名 |
| `preset` | TEXT | 预设标识，决定默认 `base_url` 与协议（P0 可空） |
| `base_url` | TEXT | 填到 `/v1` 为止，可覆盖 |
| `protocol` | TEXT | `openai-chat`（默认）；P4 起支持 `anthropic-messages` |
| `extra_headers` | TEXT | JSON 对象，个别站需要的头 |
| `error_remap` | TEXT | JSON，错误码重映射，见 4.10 |
| `enabled` | INTEGER | 0/1 |

### 5.2 `provider_key` 上游密钥

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | TEXT PK | `pk_` + 10 位十六进制 |
| `provider_id` | TEXT FK | `ON DELETE CASCADE` |
| `name` | TEXT | |
| `secret_cipher` | BLOB | AES-GCM 密文（IV ‖ ciphertext），永不存明文 |
| `hint` | TEXT | `sk-****1234`，仅展示 |
| `fingerprint` | TEXT UNIQUE | 明文的 SHA-256，去重用 |
| `weight` / `priority` | INTEGER | 默认 1 / 0；priority 数值小的先用 |
| `health` | TEXT | `HEALTHY` / `DEGRADED` / `DISABLED` / `HALF_OPEN` |
| `fail_streak` | INTEGER | 连续失败次数 |
| `disabled_until` | INTEGER | epoch ms |
| `disabled_reason` | TEXT | `credential` / `quota` / `rate_limit` |
| `last_used_at` | INTEGER | |

### 5.3 `model` 模型（含能力与单价）

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | TEXT PK | `provider_id/model_id` |
| `provider_id` | TEXT FK | |
| `model_id` | TEXT | 上游原名，不能含 `/` |
| `display_name` | TEXT | |
| `context_window` / `max_output` | INTEGER | |
| `supports_tools` / `supports_vision` / `supports_reasoning` | INTEGER | 0/1 |
| `input_price` / `output_price` / `cache_read_price` | REAL | 每百万 token |
| `available` | INTEGER | 被 `MODEL_GONE` 置 0 |
| `source` | TEXT | `vendor` / `models.dev` / `manual` |

### 5.4 `gateway_key` 发给客户端的 Key

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | TEXT PK | `gk_` + 10 位十六进制 |
| `name` | TEXT | 如 `codex`、`dsh`、`colleague-a` |
| `token_hash` | TEXT UNIQUE | SHA-256 |
| `token_hint` | TEXT | `cp_****abcd` |
| `enabled` | INTEGER | |
| `allowed_models` | TEXT | JSON 数组，空 = 全部（P5 启用） |
| `daily_token_limit` / `daily_cost_limit` | INTEGER / REAL | P5 |
| `last_used_at` | INTEGER | |

### 5.5 `routing_group` / `routing_group_member`（P2）

| 表 | 字段 |
|---|---|
| `routing_group` | `id`, `name`, `mode`, `guards_json`, `sticky`, `enabled` |
| `routing_group_member` | `id`, `group_id`, `model_id`, `position` |

### 5.6 `request_log` 请求日志（P3，异步批量写）

| 字段 | 说明 |
|---|---|
| `id`, `ts`, `trace_id` | |
| `gateway_key_id` | 哪把网关 Key 发起的（本机为空） |
| `endpoint` | `chat` / `responses` / `messages` |
| `group_id` | 若走了组 |
| `model_requested` / `model_actual` | |
| `provider_id` / `key_id` | |
| `fallback_reason` | null 表示没降级 |
| `status` | `ok` / `error` / `client_aborted` |
| `failure_class` | 见 4.2 |
| `input_tokens` / `output_tokens` / `cache_read_tokens` / `reasoning_tokens` | |
| `estimated` | 1 表示估算 |
| `first_token_ms` / `total_ms` | |
| `cost` | REAL |

索引：`(ts)`、`(model_actual, ts)`、`(gateway_key_id, ts)`。

### 5.7 `schema_migrations`

`version` INTEGER PK、`name`、`checksum`、`installed_at`。由 `SchemaMigrator` 维护，见 D4。

---

## 6. 路线图

> 每期规则：**验收标准全部通过才能进下一期。** 不通过就继续做，不要「先放着」。

---

### P0 · 能转发的代理

**目标**：证明「我能把字节原样搬过去」。一行业务逻辑都不要有。

**进度（2026-12-05）**：**P0 完成**。`build.cmd verify` 绿（18 个单测），`tools\smoke.ps1` **31 项全通过**，已推送 `github.com/KDouble14/carpet`。
两条线都验过：
① **假上游线**（`tools\mock-upstream.mjs`，不碰真 Key）：流式首尾间隔 1201ms 证明逐块、客户端 RST 后 **0.7 秒**记到 `client_disconnected`、
上游断流回 `event: error`、错误体原样透传（400 / 401）、密钥库里查不到明文、局域网三态（无 Key 401 / 有 Key 200 / 管理面 403）。
② **真实中转站线**（`https://llmapi.xfcxb.com/v1`）：非流式 **799ms** 返回 `carpet ok`；流式 **79 个 data 块**、首块 330ms / 末块 532ms、`[DONE]` 齐全。
**P0 全部 10 条验收通过**（第 8 条 DSH 接入已实测对话成功）。

**功能清单**

- [x] Maven 工程 + Spring Boot 4.2.0 骨架；`.mvn/maven.config.example` 与 `build.cmd`；虚拟线程开启
- [x] D5 核对（starter / Jackson 3 / Flyway / 虚拟线程），版本定为 4.2.0
- [x] 自写迁移器落地，建 `provider` / `provider_key` / `model` / `gateway_key` 四张表
- [x] `OpenAiChatClient`：JDK `HttpClient`，HTTP/1.1，连接 / 请求超时
- [x] `POST /v1/chat/completions`：非流式 + 流式（原样透传，不解析响应体）
- [x] `GET /v1/models`
- [x] `auth`：网关 Key 校验、本机/远程判定、管理接口 Host/Origin 校验（§4.9）
- [x] 管理接口最小集：provider / provider-key / model / gateway-key 的增删改查（先不做页面）
- [x] 上游 Key 加密存储（AES-256-GCM）
- [x] 结构化日志：`trace_id`、上游耗时、状态
- [x] README、LICENSE（MIT）、`.gitignore`（不含任何密钥 / 数据库 / 本机配置）
- [x] 模型名改写：对外的 `provider/modelId` 转发前换成上游的 `modelId`（只改这一个字段，其余字节不动）
- [x] 联调工具：`tools/mock-upstream.mjs`（假上游，**会像真上游一样拒绝带 `/` 的模型名**）+ `tools/smoke.ps1`（31 项自动验收）

**验收标准（逐条实测）**

1. [x] `GET /v1/models` 返回 OpenAI 格式的模型列表。
2. [x] 非流式：**经真实中转站**（`llmapi.xfcxb.com`）成功返回，结构符合 OpenAI schema（799ms / `carpet ok`）。
3. [x] 流式：能**逐块**看到输出，最后有 `data: [DONE]`。（假上游 7 块、首尾间隔 1201ms；真实中转站 79 块、首尾 330→532ms）
4. [x] 中断：流式跑到一半断开，**0.7 秒**内日志出现 `client_disconnected`，上游连接同时关闭。
5. [x] 错误模型名 → 404，错误体符合 OpenAI 的 `{"error":{...}}`；裸名歧义 → 400 并列出候选。
6. [x] 带一个伪造的 `cp_xxx` → 401；本机不带 Key → 通过。
7. [x] 打开数据库文件确认 `provider_key.secret_cipher` **不是明文**（连 WAL 一起搜，也没有网关 Key 明文）。
8. [x] **DSH 接入**：provider 名 `local`（`api: openai-completions`、`baseURL: http://127.0.0.1:8787/v1`、
   `apiKey: cp_…`），模型 `xf/deepseek-v4-pro`，**已实测对话正常**。
   注意：DSH 的 provider 若 `apiKey` 为空会直接拒绝发请求，所以本机也得给它一把 `cp_` 网关 Key（P0 的「本机免 Key」只对裸客户端成立）。
9. [x] **局域网模式**：`CARPET_LISTEN=0.0.0.0` 后，非回环地址不带 Key → 401；带有效网关 Key → 200；`/api/admin/**` → 403。（本机用局域网 IP 访问，与远端设备同一条代码路径）
10. [x] `build.cmd verify` 全绿（15 个单测）。

**本期不做**：Key 池、重试、降级、token 统计、前端页面、托盘。

**已知坑**（都是实际踩到 / 实测确认的）

- 忘记 flush → 客户端等到超时。缺 `Content-Type: text/event-stream` / `Cache-Control: no-cache` → 部分客户端不识别。
- 用 `readLine()` 读上游会丢换行、破坏 SSE 帧。按字节读。
- 经代理（Vite / Nginx）时需要 `X-Accel-Buffering: no`。
- SQLite 打开文件前目录必须存在。**别靠 bean 创建顺序来保证**：Hikari 一启动就打开文件，而 Spring 是按构造参数的声明顺序解析依赖的——把 `CarpetSettings` 放在构造参数末尾并不管用。正确做法是在 `SpringApplication` 的 initializer 里建目录：此时环境变量 / 命令行 / yml 都已解析完，但还没有任何 bean 被创建。（首版就踩了这个坑，编译前自查发现）
- `JdbcClient` 显式声明成 bean（`JdbcClient.create(jdbcOperations)`），不赌 Boot 4 的自动配置还在不在；Boot 自己的那个带 `@ConditionalOnMissingBean`，不会重复。
- **`.cmd` / `.ps1` 在中文 Windows 上的编码坑**：cmd.exe 按 OEM 代码页（GBK）读批处理文件，UTF-8 中文注释会把语句拆坏（`'系统' 不是内部命令`）；Windows PowerShell 5.1 读无 BOM 的 `.ps1` 也按 GBK 解码，实测同一个脚本因此产生 **14 个语法错误**。
  → 结论：`build.cmd` 全 ASCII；`smoke.ps1` 存成 **UTF-8 with BOM**，且注意本仓库的编辑流程会去掉 BOM，改完要补。
- **上游「干净地断开」和「正常结束」在纯字节透传下无法区分**：TCP 正常关闭（FIN，没发 `[DONE]`）在客户端看来就是 EOF，网关只能当正常结束；只有连接被复位（RST）才会抛 I/O 异常、才能回 `event: error`。
  → 所以假上游用 `resetAndDestroy()` 造 RST；真实的「缺 `[DONE]` 截断」要等 P2 引入解析后再按「有没有 `[DONE]`」判定。面试可讲。
- **模型名必须改写**（接真实中转站才暴露的 bug）：carpet 对外是 `provider/modelId`（如 `xf/deepseek-v4-pro`），
  上游只认 `modelId`（`deepseek-v4-pro`）。原样转发会被中转站判成未知模型——真机上是
  `503 No available channel for model xf/deepseek-v4-pro`。修法是转发前只改 `model` 这一个字段，其余字节不动。
  ⚠️ 这个 bug 一开始被自己的冒烟测试掩盖了：假上游对模型名不挑，`mock/m1` 和 `m1` 都能过。
  现在假上游会像真实中转站一样拒绝带 `/` 的名字，所以这类回归跑一遍就能发现。
  **教训：假上游要「刻薄」，越像真实上游越好；否则测试只是安慰剂。**
- **测试「客户端中断」必须用 RST**：.NET 的 `HttpResponseMessage.Dispose()` 是优雅关闭，网关侧仍写得进去，测不出来；要 `SO_LINGER=0` 让内核直接发 RST，才等于「客户端进程被杀」（实测 0.7s 生效）。
- Windows PowerShell 5.1 上跑测试脚本还有一个坑：`[string]` 形参收到 `$null` 会变空串，用 `$null -ne $s` 判断会给 GET 请求挂上空 body，.NET 直接拒绝（"无法发送具有此谓词类型的内容正文"）。用 `[string]::IsNullOrEmpty`。

---

### P1 · 多 Key + 故障转移（项目的核心价值）—— ✅ 完成（47 项冒烟全绿）

**目标**：Key 挂了自动换，客户端无感，且**绝不因为一个坏请求把池子打空**。

**功能清单**

- [x] `FailureClass` + 分类器（状态码 → 错误码 → 关键词），支持按 provider 的错误码重映射（`provider.error_remap`）
- [x] 健康状态机（§4.4），状态落库
- [x] Key 选择器：`priority` → 健康档 → `weight` 轮询（替换 P0 的「第一把可用 Key」）
- [x] 分流决策表（§4.3）
- [x] 指数退避冷却（30s → 2min → 10min → 30min 封顶；位阶复用 `fail_streak`，成功清零）
- [x] 粘性路由（§4.7，内存 TTL 30 分钟，Key 进 DISABLED 立即解绑）
- [x] 候选链耗尽时 503 + 失败摘要（`all_keys_failed` 带 `details[]`，逐条 `class/status/reason`）
- [x] Key 管理走 HTTP（`/api/admin/provider-keys`；页面在 P3）

**验收标准（全部实测）**

1. **换 Key** ✅ 两把 Key、第一把无效 → 客户端仍拿到 200。日志原文：`key#1 CREDENTIAL -> disabled (sk-****0001), trying next` → `key#2 ok (sk-****zP0Z)`。
   - 假上游线：`B1/B1b/B1c/B1d`；**真实中转站线**（临时插一把 `sk-bogus-…`，priority -1，测完即删）：同样 200 + 两行日志。
2. **不误伤** ✅ `messages` 为空 → 400 `empty_array` 原样透传，前后快照 `k1-bad=DISABLED/1 k2-good=HEALTHY/0` 一字未变（`B2`）。
3. **全灭** ✅ 一把 401 + 一把 402 → 503 `all_keys_failed`，`details` 两条分别标 `CREDENTIAL` / `QUOTA`（`B3`）。
4. **冷却** ✅ 429 → `DEGRADED` + 30s 冷却（实测 `cooldown=30s`），冷却期内 `fail_streak` 不再增长（`B4`/`B4b`）；
   到期后换一个会话触发 → 日志 `cooldown expired -> HALF_OPEN probe`，探活成功回到 `HEALTHY` 且 `fail_streak=0`（`B8`，`-Slow`）。
5. **重启保持** ✅ 重启后禁用 Key 仍是 `DISABLED`（`B7`）。
6. **粘性** ✅ 同一会话连发 12 次只用了 `key#1` 一把（`B6`）。
7. **真实上游** ✅ 第 1 条与第 3 条的机制都在你的中转站上跑过（真实 401 分类 → 换 Key → 200）。

**已知坑（其中两条是自测抓出来的）**

- 分类器别过度依赖错误文本，优先状态码；分不清的一律归 `UPSTREAM`（可重试但计数）。
- 并发下的状态更新要用数据库原子更新：`fail_streak` 用 `fail_streak + 1` 在 SQL 里自增，避免「读-加-写」丢计数。
- 流式已经开始后才失败（5xx 断流）：不能重试，只能给客户端发 `error` 事件（P0 已实现）。
- 🐞 **冷却到期的 Key 必须排回第一档**：最初把它排在最后，结果池里只要还有一把健康 Key，禁用的那把永远轮不到探活，
  等于永久废掉（`B8` 第一次就是 FAIL）。现在 `cooldownExpired` 的 Key 与 HEALTHY 同档，但用内存名额限制「只放一个请求进去试」。
- 🐞 **粘性优先于探活**：同一会话会一直粘在健康的那把 Key 上，不会回头看刚冷却到期的 Key。这是刻意的（保 prompt cache），
  所以探活要靠**新会话**触发；当粘住的那把 Key 也挂了，自然就回落到排序路径去探活。
- ⚠️ 冒烟默认占 8787：跑之前必须先关掉正在用的 carpet。**这条是用真实事故换来的**：有一次 8787 被我自己的实例占着，
  冒烟连到了那个实例上、把 mock/pool/dead 等 8 个测试 provider 写进了真实库（事后用 `DELETE /api/admin/providers/{id}` 清掉）。
  脚本现在启动前先探端口，占用就直接报错退出，不会发出任何写请求。
- `MODEL_GONE` 在 P1 **只记日志不标记模型不可用**：单候选时把模型永久下线，会把中转站的一次抖动变成「模型不存在」；
  等 P2 有了降级链再一起做（那时「换下一个候选」才是正确动作）。

---

### P2 · 跨模型降级 —— ✅ 完成（58 项冒烟全绿）

**目标**：首选模型本身没了，能退到下一个，而且**说得出为什么**。

**功能清单**

- [x] `routing_group` / `routing_group_member` 表与增删改查（`/api/admin/routing-groups`），`mode=order`
- [x] `group/name` → 候选链展开（`CandidatePlanner`，替换 P0 里「group/ 暂不支持」的占位）
- [x] `GuardEvaluator`：`requireTools`、`minContext`、`maxPriceRatio`（被拦的成员会留下原因）
- [x] `MODEL_GONE` 处理：标记不可用，跳过该候选（**只有 404 / `model_not_found` 才算永久**，见坑 1）
- [x] 降级标记：`X-Fallback` / `X-Fallback-Reason` / `X-Fallback-Chain` + 响应 `model` 用实际模型（最小解析：只改这一个字段）
- [x] 日志记请求模型与实际模型（`fallback A -> B reason=...`）
- [x] 流式已开始后上游中断：发 SSE `error` 事件后结束，**不假装重试**（P0 已实现，本轮回归仍通过）

**验收标准（全部实测）**

1. **正常请求不误报** ✅ 组 `ok = [mock/m1, mock/gone-model]` → 200 且**没有** `X-Fallback` 头（`C1b`）。
2. **首选没了就降级** ✅ 组 `fb = [mock/gone-model, mock/m1]` → 200；`X-Fallback: 1`、`Reason: model_gone`、
   `Chain: mock/gone-model > mock/m1`；响应 `model` = `mock/m1`；日志有 `mock/gone-model marked unavailable` 与
   `fallback mock/gone-model -> mock/m1`；该模型 `available` 落库为 false（`C2a–C2f`）。
3. **Guard 拦截** ✅ 组 `tguard = [mock/m1, mock/no-tools]`（`requireTools`）→ 候选链只有 `[mock/m1]`，
   日志 `group tguard -> [mock/m1] (skipped: 1)`；唯一成员不支持工具时 → 503 `no_usable_candidate`
   且原因是 `guard: model does not support tool calling`（`C4a/C4b`）。
4. **流式中断** ✅ 上游吐 3 块后 RST 断开 → 客户端收到 `event: error` + `upstream_interrupted`，进程不 hang（P0 的 A4 检查，本轮仍绿）。
5. **全灭** ✅ 成员全不可用 → 503 `no_usable_candidate` + `details[]` 逐个说明（`C3`）；组名写错 → 404 `group_not_found`（`C5`）。

**已知坑**

- **静默降级**：忘了改响应里的 `model`，最常见也最致命。本项目把三件事绑在一起：响应头、响应体 `model`、日志。
- 🐞 **`MODEL_GONE` 要区分「永久」与「临时」**：404 / `model_not_found` 是硬证据，可以标记不可用；
  而中转站的 `503 No available channel for model X` 往往只是通道临时抽风——把它当永久的，
  一次抖动就把模型永久下线了。现在用 `FailureClassifier.modelGonePermanently()` 分开处理（临时的那种只换候选、不标记）。
- **流式响应体里的 `model` 不改写**：SSE 每个 chunk 都改需要逐块解析，风险大于收益。降级的真实性靠响应头
  （`X-Fallback*`）与日志表达；非流式响应体里的 `model` 会改成实际模型。JSON 里的 `model` 与上游原始值不一致时以头为准。
- 组嵌套组要防环：P2 的成员只允许已注册的**模型**（`POST` 时校验），不支持嵌套组，所以暂时没有环。

---

### P3 · 用量与成本 + 管理台 + 托盘 —— ✅ 完成（74 项冒烟全绿）

**目标**：每次调用都能回答「用了多少 token、花了多少钱、走的哪个模型」，并且不用敲命令行就能管。

**功能清单**

- [x] `request_log` 表（V3 迁移）+ 异步批量写入（内存队列 + 每秒 flush + `@PreDestroy` drain）
- [x] 上游加 `stream_options.include_usage`；缺失时按「CJK 1 字≈1 token / 英文 4 字符≈1 token」估算并标 `estimated`
- [x] `PriceBook` + 成本计算（普通输入 / 缓存读 / 输出分开，缓存命中不重复计费）
- [x] 查询接口 `/api/admin/usage/{summary,recent}`：今日 / N 天，按 provider / model / key 分组 + 按日序列
- [x] Vue 管理台：概览、Providers、Models、Groups、GatewayKeys、Usage、Chat 七个页面（`web/` 源码，构建产物进 jar）
- [x] 简易对话页（流式逐块渲染 + 停止生成 + 降级提示）
- [x] Java 原生托盘：图标、悬停摘要、点击状态面板、右键菜单（打开管理台 / 复制地址 / 退出）

**验收标准（实测）**

1. **核账** ✅ 数学层面精确到微美元：非流式 `7×1 + 9×2 = 25 µ$`（`D2`）、流式 `8×1 + 3×0.5 + 7×2 = 23.5 µ$`（缓存命中不重复计费，`D5`）。
   与**真实账单**的对账还需要你拿一个账单周期比一下——这一步我替不了。
2. **页面看得到降级** ✅ Usage 页最近请求表带 `fallbackReason` 徽章；`modelActual ≠ route` 时标注「请求 group/x」（`D8/D9` + 管理台渲染验证）。
3. **客户端中断也有记录** ✅ 客户端 RST 之后仍记一笔 `client_aborted=true` 且 token 非空（`E4`）。
4. **并发不丢** ✅ 30 个并发请求全部 200，台账条数一条不差（`E5`）。
   （没上 200 并发：冒烟与网关跑在同一台机器同一套 IO 上，那时测的是压测脚本自己。）
5. **优雅停机 drain** ⚠️ 代码路径与日志已实现（`UsageRecorder.drain`），但冒烟里是 `Stop-Process -Force`（相当于 kill -9），
   **没覆盖** Ctrl-C 路径——这是本轮唯一没测到的验收项，记在这里而不是假装做过。
6. **管理台只能本机访问** ✅ 沿用 P0 的局域网检查（远端访问 `/api/admin/**` → 403）。
7. **托盘** ✅ 「有桌面就出图标，没桌面安静跳过」两种结论都会写日志，冒烟断言这一点（`E6`）；真机上实测日志为 `tray icon ready`。

**已知坑**

- **托盘为什么不用「原生」菜单**：AWT 的 `PopupMenu` 由 Windows 自己渲染，中文要经过一次平台编码转换，
  很容易变成乱码，而且字体、圆角、悬停效果一律管不到。现在整个托盘界面是 Swing 自绘
  （`JWindow` + 圆角 `Card` + 自绘菜单项），文字由 Java 直接画 Unicode。
  字体用 `Font.canDisplayUpTo("打开管理台退出复制地址")` 挑一个**真能显示中文**的（启动日志会写用了哪个），
  一个都挑不到时告警而不是画方块。
- **圆角要靠窗口透明**：卡片圆角是在透明窗口上画出来的。`PERPIXEL_TRANSLUCENT` 不支持时自动退回白底方角
  （难看但能用，不崩）。投影也必须跟着圆角走、且最外 2px 不画，否则外面一圈是方角暗块——
  看起来就像「根本没做圆角」。这条有像素级回归测试（`TrayCardTest`：四角 alpha=0、中心纯白、边框略暗）。
- **`stream_options.include_usage` 是我们替上游加的参数**：极个别中转站会因未知参数报 400。真实中转站已实测接受，
  流式能拿到精确 usage（`p=35 c=18 est=False`）。若哪个上游不认，代价是那一轮退化成估算，请求不会失败。
- **纯元数据的最后一帧要吞掉**：`choices: []` 只带 usage 的那一帧若转发给客户端，部分严格实现会犯迷糊。
  现在它被网关截留，客户端看到的流与「没加 include_usage」时完全一致（`D3`）。
- **金额币种随单价**：`inputPrice` 等字段没有币种概念，按中转站账单的计价单位填即可；不填就是 0，
  页面上显示 $0 是「没配价」而不是「免费」。
- **台账异步落库**：进程被强杀会丢最后 ≤1 秒的账；优雅停机不会。统计是副产品，不值得为它牺牲请求延迟。
- 流式响应现在**按行**转发（为了识别 usage 帧），字节内容与顺序不变，flush 粒度从「缓冲区满」变成「行到」——
  对 SSE 反而更合适，但严格来说不再是「字节级完全无解析」，README 里也这么写了。

---

### P4 · 多协议翻译（让 Codex、Claude Code 等原生接入）

**这是什么**：不同 agent 说不同的「方言」，中转站也只认某几种。

| 方言 | 端点 | 谁在用 |
|---|---|---|
| OpenAI Chat Completions | `POST /v1/chat/completions` | 绝大多数中转站；**DSH**（`api: openai-completions`） |
| OpenAI Responses | `POST /v1/responses` | **Codex**（当前 `wire_api = "responses"`） |
| Anthropic Messages | `POST /v1/messages` | Claude Code；很多工具的「Anthropic 兼容」选项；部分中转站的 Claude 模型**只有**这个入口 |

P0–P3 之后 DSH 已经能直接用 carpet。但 Codex 说的是 Responses，而中转站多数只认 Chat Completions，所以 carpet 要做**翻译**。
做法见 D13：三种协议都先变成**统一内部模型**，再从内部模型变回目标协议——3 个协议 6 个适配器，而不是 6 条两两翻译。

**目标**：Codex 把 provider 指向 carpet，跑在中转站的模型上，工具调用闭环可用；只开放 `/v1/messages` 的中转站也能被 carpet 调用。**这是整个项目技术含量最高的一期。**

**功能清单**

- [ ] **统一内部模型** `provider/canonical`：`ChatRequest`（system、messages、tools、tool_choice、max_tokens、temperature、reasoning effort……）、内容块（text / tool_call / tool_result / image）、流事件（sealed interface：`MessageStart` / `TextDelta` / `ReasoningDelta` / `ToolCallStart` / `ToolCallDelta` / `ToolCallEnd` / `Usage` / `Finish` / `Error`）
- [ ] 出口适配器 **Chat Completions**：把 P0 的字节透传重构成「内部模型 → 请求」+「响应 / 流 → 内部事件」，**行为不变**（P0–P3 的验收全部重跑）
- [ ] 入口适配器 **Responses**（`POST /v1/responses`，流式 + 非流式）：`instructions` / `input` 条目 / 扁平 `tools` / `max_output_tokens` / `reasoning.effort`
- [ ] 入口适配器 **Anthropic Messages**（`POST /v1/messages`）：顶层 `system`、`messages`、`tools`、`tool_use` / `tool_result` 块、`stop_reason`、流式 `message_start` / `content_block_*` / `message_delta`
- [ ] 出口适配器 **Anthropic Messages**：provider 的 `protocol` 可配成 `anthropic-messages`，用于只开放 `/v1/messages` 的中转站
- [ ] 开工前抓一份官方 OpenAPI 规范（OpenAI、Anthropic），固化成测试夹具
- [ ] 所有入口共用 `RouterService`：选路、故障转移、粘性、健康状态与协议无关
- [ ] 管理台「接入」页生成 Codex 片段（`[model_providers.carpet]` + `[profiles.carpet]`）与 Claude Code 片段（`ANTHROPIC_BASE_URL`）

**Responses 流式事件映射（核心）**

```
内部事件                                Responses 事件
请求已发出去                          →   response.created / response.in_progress
MessageStart(实际模型)                →   response.output_item.added / content_part.added
TextDelta                             →   response.output_text.delta
ReasoningDelta                        →   response.reasoning_summary_text.delta
ToolCallStart / ToolCallDelta / End   →   response.function_call_arguments.delta / .done / output_item.done
Usage + Finish                        →   response.completed（带 usage）
Error                                 →   response.failed / error
```

**验收标准**

1. **回归**：P0–P3 的全部验收在重构后重跑通过（透传路径变成「内部模型 → Chat Completions」后行为不变）。
2. **Responses**：官方 OpenAI SDK 把 `base_url` 指向 carpet，以 Responses 模式调用成功（流式与非流式）。
3. **Codex 闭环**：Codex 指向 carpet，模型选中转站上的 `deepseek-v4-pro`，完成一次真实的「读文件 → 改文件 → 跑命令」任务；界面逐字输出。
4. **Anthropic 入口**：Claude Code（或任何 Anthropic 兼容客户端）把 `ANTHROPIC_BASE_URL` 指向 carpet，完成一次对话 + 一次工具调用。
5. **Anthropic 出口**：一个只开放 `/v1/messages` 的中转站，经 carpet 用 `/v1/chat/completions` 调通。
6. **一致性**：同一请求走三个入口，`request_log` 里的 token 数一致。
7. **同一套路由**：同一组故障注入下，三个入口的降级决策相同（单测覆盖）。

**可选（P4b）**：Gemini `generateContent` 入口 / 出口；`openai-responses` 出口（provider 原生支持 Responses 时保留 reasoning 特性）。

**已知坑**

- Responses 的 `tools` 条目是扁平的（`type` / `name` / `parameters` 同级），Chat 的是嵌在 `function` 下。
- 工具调用参数在流式里是**增量拼接的 JSON 字符串**，不是合法 JSON，原样透传。
- Codex 会发一些第三方模型不认的字段（如加密的 reasoning 内容），该丢的丢，并记录。
- Anthropic 的 `system` 是顶层字段而不是 messages 里的一条；`max_tokens` 是必填。
- 透传改翻译后，「不解析响应体」的保护没了——内部事件必须能无损表达三种协议的全部块类型，否则宁可对该 provider 退回透传。

---

### P5 · 局域网完善 + 收尾

**目标**：让它像个产品，而不是一个 demo。

**功能清单**

- [ ] 局域网模式完善：管理台里的开关界面（Settings 页）；每个 Key 的日 token / 日成本限额与限模型（强制 Key 自 P0 起已有）
- [ ] 接入片段页：Codex、DSH、Claude Code
- [ ] 请求日志导出 CSV
- [ ] README：架构图、GIF 演示、从零启动说明、已知限制
- [ ] Docker：**暂不做**（本机没有 Docker）。README 写明 jar 启动方式；以后装了 Docker Desktop 再补 Dockerfile + 镜像构建
- [ ] CI：编译 + 单测 + 前端 build
- [ ] 单测：分流表 8 种场景、状态机 4 个迁移、降级链、成本计算、三种协议的适配器往返（protocol → canonical → protocol 等价）

**验收标准**

1. 全新机器：`git clone` → 构建 → 启动 → 浏览器打开 → **三分钟内**配好一把 Key 并发出第一个请求。
2. 管理台里打开局域网模式后，另一台设备用网关 Key 能调用；不带 Key 被拒；管理台从另一台设备打不开；达到日限额的 Key 返回 429。
3. `router` 与 `meter` 包单测覆盖率 ≥ 70%。
4. CI 全绿；README 里任何一条命令都能直接复制执行成功。

---

## 7. 全局 Definition of Done

任何一期结束时：

- [ ] 构建通过（`build.cmd verify`）
- [ ] 新增的对外接口有 curl 示例
- [ ] 新增的错误路径有日志，日志里有 `trace_id`
- [ ] 本文该期的复选框已勾选，**坑已回填**
- [ ] `git diff` 里没有任何密钥、数据库文件、`.mvn/maven.config`

---

## 8. 简历素材台账

> 每完成一期，把这里的一句话和数字填实。**面试时只讲这些，不要讲功能清单。**

| 期次 | 可写进简历的一句话 | 可量化指标 | 状态 |
|---|---|---|---|
| P0 | 实现 OpenAI 兼容的流式转发网关，字节级透传，客户端中断时及时释放上游连接；本机 / 局域网双访问边界（网关 Key 只存哈希、管理面仅本机） | 转发额外延迟 | 待填 |
| P1 | 设计 Key 池与健康状态机，按失败类型（请求 / 凭证 / 配额 / 限流 / 上游 / 模型）分流，实现自动故障转移 | 单 Key 故障对客户端 0 感知；坏请求不污染池子 | ✅ 假上游 47 项全绿；真实中转站实测「坏 Key 401 → 自动换真 Key → 200」，坏请求前后状态快照一字未变 |
| P2 | 实现基于路由组的跨模型降级，带能力闸门与降级可观测响应头 | 降级可追溯率 100% | ✅ `group/` 展开 + 三种闸门 + `X-Fallback*` 三件套；MODEL_GONE 永久的才标记（临时抽风不误杀）；冒烟 58 项 |
| P3 | 建立请求级 token 与成本归因，SQLite 下异步批量落库；同 jar 内实现 Java 原生托盘 | 成本与中转站账单误差 < 1% | ✅ 精确 usage 优先、缺了才估算并标 `estimated`；缓存命中不重复计费；Vue 七页管理台 + 原生托盘。冒烟 58 → **74 项**，单测 → **64**。唯一没测到：Ctrl-C 触发 drain（冒烟用 kill -9） |
| P4 | 设计统一内部模型，实现 OpenAI Chat Completions / Responses / Anthropic Messages 三协议的入口与出口适配器（含流式事件、工具调用、reasoning），使 Codex、Claude Code 可运行在任意中转站模型上 | 适配器 6 个而非 6 条两两翻译；工具调用闭环 | 待填 |
| P5 | 局域网访问控制（网关 Key、限额、管理面隔离）与工程化（CI、单测 70%+） | 三分钟从零到第一个请求 | 待填 |

**最终一句话（整份简历用这句）**

> 独立设计并实现本地多模型 LLM 网关 carpet：统一多个中转站为单一 OpenAI 兼容端点，实现 Key 池健康状态机与跨模型降级、请求级 token 与成本归因（误差 <1%）、以及基于统一内部模型的三协议翻译层（OpenAI Chat Completions / Responses、Anthropic Messages，含流式与工具调用），使 Codex、Claude Code、DSH 可直接运行在任意中转站模型上，并支持带限额的局域网共享。

---

## 9. 开放问题

| # | 问题 | 现状 / 默认 | 需要谁定 |
|---|---|---|---|
| Q1 | GitHub 账号 | 已定：账号 `KDouble14`、仓库 `github.com/KDouble14/carpet`；Java 包名全小写 `io.github.kdouble.carpet`（规范要求，包名不能含大写） | 已定 |
| Q2 | 开源协议 | 已定：MIT | 已定 |
| Q3 | Spring Boot 4.2.x 还是 3.5.16 | 已定：4.2.0（D5 核对通过） | 已定 |
| Q4 | Anthropic Messages 兼容 | 已定：做（三个主流协议之一） | 已定 |
| Q5 | Docker | 已定：暂不做，jar 启动；装了 Docker Desktop 再补 | 已定 |
| Q6 | Gemini 协议 | 默认不做，P4b 可选 | 你 |
| Q7 | Maven 仓库位置（若 DSH 工作区只能设一个目录） | 默认 `E:\maven\carpet`；必要时改 `F:\carpet\.m2` | 你 |
| Q8 | 托盘面板还想看什么 | 默认按 §3.6；可在 P3 开工前补充 | 你 |

---

## 10. GitHub 上线清单

> **P0 骨架能跑通时提醒上传。** 仓库首个提交 = 计划文档 + P0 骨架。

- [ ] 仓库 `KDouble14/carpet`，先建私有或公开由你定
- [x] `LICENSE`（MIT，已写入骨架）
- [x] `.gitignore`（已写入骨架），至少包含：
  ```
  target/
  node_modules/
  web/dist/
  .npm-cache/
  data/                 # SQLite 数据库与主密钥
  *.db  *.db-wal  *.db-shm
  .env
  .mvn/maven.config     # 本机路径
  .idea/  *.iml
  logs/
  ```
- [ ] `git init` + 首次提交前确认：没有任何真实 Key、`.env`、数据库文件、`.mvn/maven.config`
- [ ] README 至少有：一句话介绍、架构图、三步启动、截图或 GIF、已知限制（骨架版已写，P5 补图）
- [ ] 参考致谢里写明 inspired by magpie（已有）
- [ ] 可选：GitHub Actions CI（P5）

---

## 11. 变更记录

| 日期 | 版本 | 变更 |
|---|---|---|
| 2026-12-05 | v1 | 初稿：P0–P5 路线、技术选型、核心概念与数据模型 |
| 2026-12-05 | v2 | 定名 `carpet`、落位 `F:\carpet`；按本机实际重定环境（便携 JDK 21、不动全局配置、依赖进 `E:\maven\carpet`）；数据访问由 MyBatis 改为 `JdbcClient`；新增 D9–D12（网页形态、访问边界、接入方式、打包）；P0 加入网关 Key 与 DSH 接入验收；P4 改为 Responses 协议入口；新增 §3.5 UI 规范、§4.9–4.10、§5.4、§10 |
| 2026-12-05 | v3 | 定下 GitHub 账号 / MIT / 暂不做 Docker；D9 改为「网页管理台 + Java 原生托盘」并新增 §3.6 托盘设计；D13 多协议翻译架构（统一内部模型，三协议六适配器），P4 重写；D4 定为自写迁移器，D5 核对完成（Boot 4.2.0 / Jackson 3）；新增 §2.5 助手写权限清单；局域网开关提前到 P0 可用并加入验收；P3 加入托盘；P5 去掉 Docker；P0 标注「骨架已写、尚未编译」进度 |
| 2026-12-13 | v3.9 | **P4 第一阶段：统一内部模型 + 两个新入口**。`protocol` 包：`Canonical`（sealed 块/事件：text/image/tool_call/tool_result/reasoning + Start/TextDelta/ReasoningDelta/ToolStart/ToolArgsDelta/ToolEnd/Done/Failed）、`ChatCodec`（规范 ↔ chat 的编解码，流式是带状态机的事件解码器）、`ChatSsePump`（上游 SSE → 规范事件）、`ProtocolGateway`（三个入口共用同一个 `RouterService`：选路/故障转移/粘性/降级与协议无关）、`GatewayRecorder`（统一台账）。新入口：**`/v1/responses`**（Codex 的方言，`instructions`/条目式 `input`/扁平 `tools`/`max_output_tokens`/`reasoning.effort`→丢弃）与 **`/v1/messages`**（Claude Code 的方言：顶层 `system`/`tool_use`/`tool_result`/`stop_reason`/`content_block_*` 流事件）。鉴权补 `x-api-key`（Anthropic 客户端不用 Bearer）。**设计取舍**：chat→chat 仍走字节透传（P0–P3 行为零回归风险），翻译层只在跨协议时启用。真实中转站实测三个场景全通（Responses 非流式/流式 + Anthropic 非流式），冒烟 76 项全绿，单测 70 → **87** |
| 2026-12-12 | v3.8 | **流向图并入概览并重做视觉**：独立的 `#/magpie` 撤掉（`normalizeHash` 会把旧书签兜回概览），改成概览页顶部「实时流向」+「最近请求」两块。方向按实际语义重排：**左客户端 / 中 carpet / 右上游 Key 卡**，Key 卡里列该 Provider 的模型（新组件 `ModelIcon.vue`：按家族给品牌色圆角块 + 字母，`deepseek/glm/grok/mimo/qwen/claude/gpt/gemini` 各有色，其余中性灰取首字母；3 字母自动缩字号防溢出）。连线改为量 `getBoundingClientRect` 后连三次贝塞尔（`ResizeObserver` + rAF 合帧，几何不变不写 DOM），动画只推 `stroke-dashoffset`：虚线 `-32`（两整周期）+ 用圆头短虚线冒充的发光点走 `pathLength=100` 推 `-100`；方向靠 `animation-direction: reverse` 翻转，元素不重建所以不跳帧。`≤860px` 纵向堆叠 + `↓` 分隔符、连线层停画。活动接口补 `keyName`（最近请求要显示 Key 名而不是只有 hint），冒烟 E7 同步收紧、仍 76 项全绿，单测 70 |
| 2026-12-12 | v3.7 | **实时流向（Magpie）+ Key 模型点选**：新增内存态 `ActivityTracker`（`begin/attempt/respond/finish`，5 分钟过期兜底、最近 50 条环形缓冲）与 `GET /api/admin/activity`，在 `RouterService`/`ChatCompletionsController` 的四个位置打点；管理台新增 `#/magpie` 页（三列流向图，`stroke-dashoffset` 水流动画，`SENDING` 往外 / `RECEIVING` 反向，下方最近请求带 Key/模型/耗时/成败/相对时间，800ms 轮询）。网关 Key 的「允许模型」改为可点选 chips（容错解析全角逗号、分号、未知 id 保留并标灰），并修掉「编辑时清空允许模型无效」——后端现在把 `null` 当不改、空串当清空。冒烟 74 → **76 项**（E7/E8 活动接口），单测 70。真实中转站实测：`phase` 在 290ms 由 SENDING 翻为 RECEIVING |
| 2026-12-12 | v3.6 | **托盘重做**：AWT 原生 `PopupMenu`（右键菜单中文乱码、字体圆角不可控）换成 Swing 自绘菜单；状态面板改成圆角卡片 + 投影 + **可拖动** + 失焦收起 + Esc 关闭 + 点托盘不再「关掉又立刻打开」；字体改用 `canDisplayUpTo` 挑真能显示中文的那个（日志 `font=Microsoft YaHei UI, rounded=true`）。新增 `TrayCardTest` 用像素断言圆角（四角 alpha=0 / 中心纯白 / 边框略暗），它也抓出了旧投影「外圈是方角暗块」的 bug。顺带修掉 3 天前就存在的隐性浪费：`@SpringBootTest` 加 `carpet.tray.enabled=false`、`TrayService.stop()` 未启动时直接返回（原来一句 `SwingUtilities.invokeLater` 就把 AWT 拉起来、在关机钩子里拖住 JVM），**构建 35.4s → 7.4s**。测试 64 → **66** |
| 2026-12-07 | v3.5 | **P3 完成**：`request_log`（V3）+ 异步批量落库、`stream_options.include_usage`（纯 usage 帧截留不转发）、`PriceBook` 成本（缓存不重复计费）、`/api/admin/usage/{summary,recent}`、Vue 3 管理台七页（`web/`，Vite 构建进 jar，`/admin/`）、Java 原生托盘（悬停摘要 / 点击面板 / 右键菜单）、`start.cmd` 改为从运行副本启动避免锁 jar。冒烟 58 → **74 项**（D1–D9 计量、E1–E6 管理台/中断记账/并发/托盘）；单测 54 → **64**。管理台用 headless Edge 逐页 dump DOM 验证过真实数据渲染 |
| 2026-12-06 | v3.4 | **P2 完成**：`routing_group`/`routing_group_member`（V2 迁移）、`group/名字` 展开候选链、`GuardEvaluator`（requireTools / minContext / maxPriceRatio）、`MODEL_GONE` 区分永久与临时、`X-Fallback` 三件套 + 响应 `model` 改写、`no_usable_candidate` 503 明细。冒烟 47 → **58 项**（C1–C5）；单测 47 → **54**。另修：`start.cmd` 改为先把 jar 复制到 `data\run\carpet.jar` 再启动，否则运行中的 JVM 锁住 jar 会让 `build.cmd package` 失败 |
| 2026-12-06 | v3.3 | **P1 完成**：`FailureClass`/分类器（状态码→错误码→关键词 + provider 重映射）、健康状态机与指数退避（30s→30min，位阶复用 `fail_streak`）、`priority`→健康档→`weight` 轮询、粘性路由（内存 TTL 30min）、`all_keys_failed` 503 摘要。冒烟 34 → **47 项**（B1–B8，`-Slow` 验 HALF_OPEN）。自测抓出两个设计错：① 冷却到期的 Key 排在最后 → 永远探不到活，等于永久废掉；② 粘性优先于探活（在测试里踩到，属刻意行为但要靠新会话触发）。另：冒烟现在会先探端口，避免连到正在用的实例 |
| 2026-12-06 | v3.2 | **P0 收工**：10 条验收全过（含 DSH 接入实测）。新增 `GET /` 存活摘要与静态资源 404 收敛（`/favicon.ico` 回 204，不再打堆栈）；新增「模型名改写」修复（`provider/modelId` → 上游 `modelId`，否则中转站回 503）；冒烟涨到 34 项；记下 DSH 的 provider 必须有非空 `apiKey` 才会发请求 |
