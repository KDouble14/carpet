# carpet 管理台（web/）

Vue 3 + Vite 写的管理台，**不依赖任何 UI 组件库**，样式自己写。构建产物直接落进 Spring Boot 的
静态资源目录，跟后端同源部署，不需要单独起服务。

## 环境要求

- Node.js 22.12+（或 20.19+）：Vite 7 的最低要求
- 后端 carpet 跑在 `127.0.0.1:8787`

## 构建

```bash
cd web
npm install
npm run build
```

产物在 **`../src/main/resources/static/admin/`**（每次 build 先清空该目录），打完包重启后端即可：

- 入口文件：`http://127.0.0.1:8787/admin/index.html`
- 资源路径：`/admin/assets/...`（`vite.config.js` 里 `base: '/admin/'`）

产物要不要提交由你决定：只在本机打包就不用提交；想让别人`mvn package`时直接带上管理台，
要么把它一起提交，要么在 CI 里先 `npm run build` 再打包。

> ⚠️ Spring Boot 的欢迎页只处理根路径 `/`，**不会**把 `/admin/` 自动映射到 `/admin/index.html`。
> 如果打开 `/admin/` 得到 404，用 `/admin/index.html`，或在 Java 侧加一条一行的转发（管理台用 hash 路由，
> 只需要这一个入口，刷新任何页面都不会 404）：
>
> ```java
> @Controller
> class AdminPageForward {
>   @GetMapping({"/admin", "/admin/"})
>   String index() {
>     return "forward:/admin/index.html";
>   }
> }
> ```

## 本地开发

```bash
cd web
npm run dev
```

打开 **`http://localhost:5173/admin/`**（注意带 `/admin/`，`base` 是 `/admin/`）。前提是后端已经在
`127.0.0.1:8787` 跑着，`vite.config.js` 里已经配好代理：

| 路径 | 转发到 | 说明 |
|---|---|---|
| `/api/**` | `http://127.0.0.1:8787` | 管理接口 |
| `/v1/**` | `http://127.0.0.1:8787` | 模型列表 / 流式对话 |
| `/__carpet/status` | `http://127.0.0.1:8787` 的 `/` | 仅开发模式用的别名，见下 |

两个容易踩的坑：

1. **`changeOrigin` 必须保持 `false`**。管理接口会校验 `Origin === scheme://Host`（防止别的网页跨站调
   管理接口），代理一旦把 Host 改写成 `127.0.0.1:8787`，浏览器带来的 `http://localhost:5173` 就对不上，
   所有写操作都会 403。
2. **概览页要读 `GET /`**，但开发服务器自己占着 `/`，所以开发模式下 `src/api.js` 改走
   `/__carpet/status` 这个代理别名（同样转发到后端根路径）；构建后直接请求 `/`，不经过别名。

想先看一眼构建产物：

```bash
npm run preview   # http://localhost:4173/admin/
```

预览只适合看样式和布局：产物里概览页请求的是 `GET /`，预览服务器不会把它转发到后端，
所以「服务」那张卡片读不到（其他数据仍走代理，正常）。

## 目录结构

```
web/
├── index.html
├── vite.config.js          # base / 产物目录 / dev 代理
├── package.json
└── src/
    ├── main.js
    ├── App.vue             # 布局 + 侧栏导航 + 手写 hash 路由
    ├── api.js              # 所有 HTTP 调用（fetch 封装、统一错误提取、SSE 解析）
    ├── styles/main.css     # 设计变量与公共样式（卡片、表格、按钮、弹窗……）
    ├── components/         # AppModal / Badge / ModelIcon / ToggleSwitch / ToastHost / ConfirmHost / MiniBarChart / BucketTable
    ├── composables/        # toast.js / confirm.js（模块级单例，ref 就够，不用 Pinia）
    ├── utils/              # format.js（金额/时间/状态文案）、clipboard.js
    └── pages/
        ├── Overview.vue    # 概览：实时流向、最近请求、服务状态、今日用量、Key 健康、接入方式
        ├── Providers.vue   # 上游 Provider 与它的 Key 池
        ├── Models.vue      # 模型、能力位、每百万 token 单价
        ├── Groups.vue      # 路由组与降级顺序（↑↓ 排序）
        ├── GatewayKeys.vue # 发给客户端的 cp_ 密钥（明文只显示一次）
        ├── Usage.vue       # 用量与成本：指标卡、三维度聚合、按日柱状图、最近请求
        └── Chat.vue        # 自测对话：真实流式逐块渲染、停止、降级提示
```

## 实时流向（概览页顶部）

「此刻网关里正在发生什么」：左列客户端、中间 carpet、右列每把上游 Key 一张卡片。有请求在途时，
对应那条连线会出现流动的虚线 + 沿线跑的发光点，方向跟着请求阶段翻转。

- 数据只有一个来源：`GET /api/admin/activity?limit=20`（`inFlight` 画动画、`recent` 填表格），
  **0.8 秒**轮询一次；Provider / Key / 模型节点各拉一次、60 秒刷一次。所有 `setInterval` 在组件卸载时清掉。
- 轮询失败不弹错误：保留上一帧数据，标题旁显示「连接中断，重试中」。
- 连线：一层绝对定位的 SVG 覆盖在三列之上，两端坐标由 `getBoundingClientRect` 量出真实像素，
  用三次贝塞尔连（`M … C …`）；窗口尺寸或卡片高度变了由 `ResizeObserver` 重算。
- 动画：`stroke-dasharray: 6 10` + `@keyframes` 推 `stroke-dashoffset`（0 → -32，两个整周期，循环无缝）；
  发光点是一小段 `stroke-width: 5.5` 的圆头虚线，靠 `pathLength="100"` 归一化后推 `stroke-dashoffset`，
  走完整条线正好一个周期。方向用 `animation-direction: reverse` 翻转，不重建 DOM、不重启动画。
  `SENDING` = 往外流（客户端 → Key），`RECEIVING` = 整条反向（Key → 客户端）。
- 模型图标：`components/ModelIcon.vue` 只画「品牌色圆角方块 + 字母」，不引第三方素材。
- 「允许的模型」在网关 Key 页是可点选的 chips（来自 `/api/admin/models`），提交时用英文逗号拼回
  `allowedModels`；一个都不选 = 空串 = 不限制。

## 约定

- 接口全部同源，**不设 baseURL**，路径一律写相对路径。
- 非 2xx 时后端返回 `{"error":{"message","type","code"}}`，由 `api.js` 统一抽成 `ApiError`，
  页面只负责把 message 显示出来。
- 路由用 hash（`#/providers`）：页面少，且有 hash 就不需要后端做 SPA fallback。
- 颜色、圆角、阴影全部走 `src/styles/main.css` 里的 CSS 变量；主色 `#2563eb`，卡片圆角 12px。
- 窄屏（≤860px）侧边栏自动收成顶部横向标签。
