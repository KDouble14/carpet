# carpet

> 本地运行、可对局域网开放的 LLM 网关：把多个中转站 / 厂商的 Key 和模型池化成**一个 OpenAI 兼容端点**。
> Key 失效、被限流或模型下线时自动转移；每次调用都能看到真实模型与真实花费。

**状态**：P0（能转发的代理）开发中。完整路线图、技术决策与每期验收标准见 [docs/PLAN.md](docs/PLAN.md)。

## 为什么做它

- 手里有好几个中转站、每个站好几把 Key，客户端却只能填一个地址一把 Key
- Key 余额没了 / 被限流 / 模型下线，要挨个改各处配置
- 用了便宜的降级模型却不知道

carpet 把这些挪进一个本地服务：

```
Codex / DSH / curl ──► carpet (127.0.0.1:8787) ──► 中转站 A（Key × 3）
                          │  选路 · 故障转移 · 计量  ──► 中转站 B（Key × 2）
                          └─► 网页管理台 + 托盘        ──► 官方 API
```

## 环境要求

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 21 | 虚拟线程需要 21 |
| Maven | 3.9+ | 不需要改全局 `settings.xml` |
| Node.js | 22（可选） | 仅开发管理台前端时需要（P3 起） |

## 构建与启动

```bat
build.cmd package
start.cmd
```

`build.cmd` 只在**当前进程**里把 `JAVA_HOME` 指到 JDK 21，不改系统 PATH / JAVA_HOME；
首次运行会从 `.mvn\maven.config.example` 复制出 `.mvn\maven.config`，依赖放到项目私有的 Maven 仓库（默认 `E:/maven/carpet`，按需修改）。

`start.cmd` 干同一件事：用**显式指定的 JDK 21** 跑 jar。这台机器的全局 `JAVA_HOME` 还指着 JRE 8，
直接敲 `java -jar` 会报 `UnsupportedClassVersionError`，所以用它省事。想换 JDK 就设 `CARPET_JDK_HOME`。

非 Windows，或 JDK 21 已在 PATH 上：

```bash
mvn package
java -jar target/carpet-0.1.0-SNAPSHOT.jar
```

首次启动会自动：

- 创建 `data/carpet.db`（SQLite，WAL 模式）并执行建表迁移
- 生成 `data/master.key`（上游 Key 的 AES-GCM 主密钥；也可用环境变量 `CARPET_MASTER_KEY` 指定，Base64 的 32 字节）

## 自测（不需要真实中转站，也不花你的额度）

```powershell
# 起一个假的 OpenAI 上游 + 一个临时数据目录的 carpet，把验收项逐条跑一遍（先关掉正在运行的 carpet，它会占 8787）
powershell -ExecutionPolicy Bypass -File tools\smoke.ps1

# 多加 31 秒，验证「冷却到期 → HALF_OPEN 探活 → 回到 HEALTHY」
powershell -ExecutionPolicy Bypass -File tools\smoke.ps1 -Slow
```

74 项检查覆盖：非流式 / 流式透传、是否真的逐块到达、客户端中断、上游断流、错误原样透传、网关 Key、管理面隔离（Host / Origin / 局域网）、局域网三态、密钥加密入库、日志里的 `trace_id`，
以及 **Key 池故障转移**：坏 Key 自动换、坏请求不误伤（状态快照前后一致）、全灭 503 摘要、
429 冷却 30 秒、冷却到期半开探活恢复、重启后禁用状态保持、同会话粘在同一把 Key 上；
还有 **跨模型降级**：首选模型下线自动换下一个、`X-Fallback` 三件套、响应 `model` 改成实际模型、
能力闸门拦住不支持工具调用的模型、成员全不可用时 503 逐条说明；
最后是 **用量与成本**：精确 usage 记账、成本算到微美元、缓存命中不重复计费、
上游不给 usage 时估算并标 `estimated`、客户端中断也留账、30 并发一条不丢、管理台页面可取到、托盘有明确结论。

脚本用**临时数据目录**，跑完自动清理，不碰你的 `data/`；也不需要真 Key——假上游（`tools/mock-upstream.mjs`，零依赖）
认 `good-key`/`good-key-2`…，另备 `ratelimit-key` / `quota-key` / `server-key` / `quota-once-key` 四种故障 Key。

> `tools/smoke.ps1` 存成 UTF-8 **with BOM**：Windows PowerShell 5.1 读无 BOM 的脚本会按 GBK 解码，中文注释会把语法搞坏。

## 三分钟上手

管理台页面在 P3 提供，P0 先用接口（本机 `curl` 即可，管理接口只允许本机访问）：

```bash
# 1) 添加一个中转站（baseUrl 填到 /v1 为止）
curl -X POST http://127.0.0.1:8787/api/admin/providers \
  -H "Content-Type: application/json" \
  -d '{"id":"xf","name":"我的中转站","baseUrl":"https://your-relay.example.com/v1"}'

# 2) 录入一把上游 Key（明文只在这一次请求里出现，库里是 AES-GCM 密文）
curl -X POST http://127.0.0.1:8787/api/admin/provider-keys \
  -H "Content-Type: application/json" \
  -d '{"providerId":"xf","name":"主力","secret":"sk-..."}'

# 3) 登记模型
curl -X POST http://127.0.0.1:8787/api/admin/models \
  -H "Content-Type: application/json" \
  -d '{"providerId":"xf","modelId":"deepseek-v4-pro"}'

# 4) 像调用 OpenAI 一样调用 carpet（模型写成 provider/model）
curl http://127.0.0.1:8787/v1/models
curl -N http://127.0.0.1:8787/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model":"xf/deepseek-v4-pro","messages":[{"role":"user","content":"你好"}],"stream":true}'
```

### 管理台（浏览器）

打开 **http://127.0.0.1:8787/admin/**（本机才能访问）：

- **概览**：服务状态、今日用量、上游 Key 健康、接入方式一键复制
- **上游**：中转站增删改 + 每家的 Key 池（健康状态、失败次数、冷却到期时间、手动恢复）
- **模型**：上下文、能力位（工具 / 视觉 / 推理）、三档单价（美元 / 每百万 token）
- **路由组**：降级链顺序 + 三个闸门
- **网关 Key**：`cp_` 密钥，明文只在创建时显示一次
- **用量**：1 / 7 / 30 天，指标卡 + 按日柱状图（鼠标悬停看当天明细）+ 按模型 / Provider / Key 的聚合 + 最近 50 条请求（含降级原因、估算标记）
- **实时流向**（概览页顶部）：左边客户端、中间 carpet、右边每把上游 Key 的卡片（卡片里列出该
  Provider 的模型，带图标和名称）。在用的那条链路有水流动画——请求阶段往外流（客户端 → carpet →
  Key），上游回话后整条反向流（Key → carpet → 用户）。下面紧跟最近请求：Key 名、模型图标 + 名称、
  耗时、成功/失败、多久之前
- **对话**：自测用，流式逐字渲染、可停止、会提示本次是否降级

前端源码在 `web/`（Vue 3 + Vite，无 UI 组件库）。构建产物已提交进 `src/main/resources/static/admin/`，
所以 `build.cmd package` 出来的 jar 自带管理台。改了前端才需要重新构建：

```bash
cd web
npm install
npm run build      # 产物直接写进 ../src/main/resources/static/admin
```

开发模式（热更新）：后端先在 8787 跑着，然后 `npm run dev`，打开 http://localhost:5173/admin/。

### 托盘

启动后右下角会出现一个蓝色 carpet 图标：

- **悬停**：今日请求数 / tokens / 花费、可用 Key 数
- **左键**：状态面板（今日用量 + 每把上游 Key 的健康与冷却剩余）
- **右键**：打开管理台、复制接入地址、刷新、退出

没有桌面环境（服务器 / 无显示会话）时自动跳过并写日志，**不影响网关运行**；也可以用 `CARPET_TRAY=false` 关掉。

### 用量与成本

```bash
curl "http://127.0.0.1:8787/api/admin/usage/summary?days=7"   # 汇总 + 按模型/Provider/Key + 按日序列
curl "http://127.0.0.1:8787/api/admin/usage/recent?limit=20"  # 最近 N 条明细
```

token 优先用上游返回的精确 `usage`（流式靠 `stream_options.include_usage`，那一帧纯元数据会被网关截留不转发）；
上游不给时才估算，并在台账与页面里标 `estimated`——**「精确」和「猜的」永远分得开**。
单价按「每百万 token」填，成本在写入时算好并冻结，之后改价不追溯历史。

### 接到 DSH

在 DSH 的 provider 配置里新增一项，指向 carpet（片段由你手动粘贴——carpet 不会改任何 agent 的配置文件）：

```yaml
api: openai-completions
baseURL: http://127.0.0.1:8787/v1
apiKey: cp_xxxxxxxx        # 本机使用可不填；局域网使用必须填，见下一节
```

字段名以你 DSH 里现有 provider 的写法为准。Codex（Responses 协议）与 Claude Code（Anthropic Messages）的原生接入在 P4 提供，进度见 PLAN。

### 跨模型降级（一组候选，坏了自动换）

```bash
# 把两个模型编成一个组：首选 deepseek-v4-pro，它没了就换 glm-5.3
curl -X POST http://127.0.0.1:8787/api/admin/routing-groups \
  -H "Content-Type: application/json" \
  -d '{"id":"daily","description":"日常主力","requireTools":true,
       "members":["xf/deepseek-v4-pro","xf/glm-5.3"]}'

# 客户端只要写 group/daily
curl http://127.0.0.1:8787/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model":"group/daily","messages":[{"role":"user","content":"你好"}]}'
```

降级时响应头会带上 `X-Fallback: 1`、`X-Fallback-Reason: model_gone`、`X-Fallback-Chain: xf/a > xf/b`，
非流式响应体里的 `model` 也会改成**实际使用的模型**——绝不静默降级。`requireTools` / `minContext` /
`maxPriceRatio` 三个闸门保证「降级目标」在能力与价格上是可以接受的。

## 给局域网的人用

默认只监听 `127.0.0.1`。开放给局域网只需改一个环境变量：

```bat
set CARPET_LISTEN=0.0.0.0
start.cmd
```

- 远程请求**必须**带网关 Key：`Authorization: Bearer cp_xxx`。在本机的管理接口里生成（明文只显示一次）：

  ```bash
  curl -X POST http://127.0.0.1:8787/api/admin/gateway-keys \
    -H "Content-Type: application/json" -d "{\"name\":\"colleague-a\"}"
  ```
- **管理接口（`/api/admin/**`）永远只允许本机访问**：局域网里的人能调用模型，但看不到你的上游 Key，也改不了配置。

## 安全说明

| 内容 | 存法 |
|---|---|
| 上游 API Key | AES-256-GCM 加密入库；主密钥在 `data/master.key` 或环境变量 `CARPET_MASTER_KEY` |
| 网关 Key（`cp_xxx`） | 只存 SHA-256 哈希，明文只在创建时显示一次 |
| `data/` 目录 | 数据库 + 主密钥，**已 gitignore，绝不提交** |

## 技术栈

Java 21 · Spring Boot 4.2（Spring MVC + 虚拟线程）· JDK `HttpClient` · SQLite（WAL）+ `JdbcClient` · Jackson 3 ·
Vue 3 + Vite + TypeScript + Element Plus（管理台，P3）。

## License

[MIT](LICENSE)。设计上参考了 [magpie](https://github.com/yetone/magpie)（MIT）的命名空间、失败分类与降级可见性思路。
