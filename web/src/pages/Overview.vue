<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import Badge from '../components/Badge.vue';
import ModelIcon from '../components/ModelIcon.vue';
import { getActivity, getStatus, getUsageSummary, listModels, listProviderKeys, listProviders } from '../api.js';
import { toast } from '../composables/toast.js';
import { copyText } from '../utils/clipboard.js';
import { formatDateTime, formatInt, formatUsd } from '../utils/format.js';

/**
 * 概览页：实时流向（客户端 → carpet → 上游 Key）+ 最近请求 + 服务 / 用量 / Key 健康。
 *
 * 流向图的三列用 CSS Grid 摆，连线用一层绝对定位的 SVG 覆盖在上面：
 * 卡片位置一律以 getBoundingClientRect 量出来的真实像素为准，再用三次贝塞尔连，
 * 所以窗口怎么变、Key 卡片有几张、卡片多高，曲线都正好从卡片边缘进出，不靠百分比估算。
 */

// 后端 / 返回的 endpoints 用短名字，这里翻成中文
const ENDPOINT_LABELS = { models: '模型列表', chat: '对话补全', admin: '管理接口' };

// 轮询节奏：流向往 0.8 秒一帧；Key / 模型这些节点变得慢，60 秒一次足够
const POLL_MS = 800;
const NODES_MS = 60000;
const RECENT_LIMIT = 20;
// 新到的行高亮多久（毫秒）
const FLASH_MS = 1200;
// 和 main.css 的窄屏断点一致：纵向堆叠时没有连线可画
const STACK_QUERY = '(max-width: 860px)';

const HEALTH_LABELS = { HEALTHY: '健康', DEGRADED: '降级', HALF_OPEN: '半开', DISABLED: '禁用' };
// HALF_OPEN 也是橙：它还能用，但处在探活状态
const HEALTH_TONES = { HEALTHY: 'ok', DEGRADED: 'warn', HALF_OPEN: 'warn', DISABLED: 'danger' };

/* ---------- 状态 ---------- */

const status = ref(null);
const summary = ref(null);
const loading = ref(false);
const error = ref('');

const activity = ref(null); // 上一帧快照：轮询失败时保留，不清空
const providerKeys = ref([]);
const models = ref([]);
const providers = ref([]);
const disconnected = ref(false);
const flowLoading = ref(true);
// Key / 模型这几个节点接口挂了：提示「读不到」，别让人误以为没配过 Key
const nodesFailed = ref(false);
const tickNow = ref(Date.now());
const flash = reactive({}); // traceId -> 高亮到期时刻

let pollTimer = null;
let nodesTimer = null;
let clockTimer = null;
let polling = false; // 上一轮还没回来就跳过，避免慢接口把请求堆起来
let seenIds = new Set();
let firstPoll = true;

const origin = window.location.origin;
const baseUrl = computed(() => `${origin}/v1`);
const totals = computed(() => summary.value?.totals || null);

const endpoints = computed(() => {
  const raw = status.value?.endpoints;
  if (!raw) return [];
  return Object.entries(raw).map(([key, value]) => ({
    key,
    label: ENDPOINT_LABELS[key] || key,
    value,
  }));
});

// HALF_OPEN 也算「降级」：它还能用，但处在探活状态
const keyHealth = computed(() => {
  const counts = { healthy: 0, degraded: 0, halfOpen: 0, disabled: 0 };
  for (const key of providerKeys.value) {
    if (key.health === 'HEALTHY') counts.healthy += 1;
    else if (key.health === 'DISABLED') counts.disabled += 1;
    else if (key.health === 'HALF_OPEN') {
      counts.halfOpen += 1;
      counts.degraded += 1;
    } else counts.degraded += 1;
  }
  return counts;
});

/* ---------- 在途 / 最近 ---------- */

const inFlight = computed(() => activity.value?.inFlight || []);
const recent = computed(() => activity.value?.recent || []);
const liveCount = computed(() => inFlight.value.length);
// 还没选到 Key 的请求：数字还不动，但接不上任何卡片
const pendingAssign = computed(() => inFlight.value.filter((item) => !item.providerId).length);
// 只要有一条上游已回话，客户端那一段就按「响应回客户端」画（信息量比请求外发大）
const clientReverse = computed(() => inFlight.value.some((item) => item.phase === 'RECEIVING'));

/* ---------- 数据归堆 ---------- */

function groupBy(rows, field) {
  const map = new Map();
  for (const row of rows) {
    const key = row?.[field];
    if (!key) continue;
    if (!map.has(key)) map.set(key, []);
    map.get(key).push(row);
  }
  return map;
}

// modelId / provider/model 两种写法都出现过，统一取末段比
function lastSegment(raw) {
  const text = String(raw ?? '').trim();
  if (!text) return '';
  return text.split('/').filter(Boolean).pop() || text;
}

const modelsByProvider = computed(() => groupBy(models.value, 'providerId'));

const providerNames = computed(() => {
  const map = new Map();
  for (const provider of providers.value) map.set(provider.id, provider.name || provider.id);
  return map;
});

// 只按末段建表：同一个模型名挂在多个 Provider 下时，后写的赢，展示够用
const modelIndex = computed(() => {
  const map = new Map();
  for (const model of models.value) {
    if (model.modelId) map.set(model.modelId, model);
    if (model.id) map.set(model.id, model);
  }
  return map;
});

function findModel(raw) {
  const text = String(raw ?? '').trim();
  if (!text) return null;
  return modelIndex.value.get(text) || modelIndex.value.get(lastSegment(text)) || null;
}

// 有登记过就显示 displayName，没登记过就退回末段（别把 provider/ 前缀塞进卡片）
function displayNameOf(raw) {
  const model = findModel(raw);
  return model ? model.displayName || model.modelId : lastSegment(raw) || '—';
}

function iconIdOf(raw) {
  const model = findModel(raw);
  return model ? model.modelId : lastSegment(raw);
}

/* ---------- 每把 Key 的在途状态 ---------- */

const liveByKey = computed(() => {
  // keyId 可能还没落下来（请求刚进来），这时按 keyName / keyHint 反查；同名多条就不猜
  const byHint = new Map();
  const byName = new Map();
  for (const key of providerKeys.value) {
    if (key.hint) byHint.set(key.hint, key.id);
    if (key.name) byName.set(key.name, byName.has(key.name) ? '' : key.id);
  }

  const map = new Map();
  // 后端按 startedAt 倒序，所以每条命中的第一条的 phase 就是这把 Key 最新的方向
  for (const item of inFlight.value) {
    const id =
      item.keyId ||
      (item.keyName ? byName.get(item.keyName) : '') ||
      (item.keyHint ? byHint.get(item.keyHint) : '') ||
      '';
    if (!id) continue;

    let entry = map.get(id);
    if (!entry) {
      entry = { count: 0, phase: item.phase || '', models: new Set() };
      map.set(id, entry);
    }
    entry.count += 1;
    const segment = lastSegment(item.model);
    if (segment) entry.models.add(segment);
  }
  return map;
});

// 每张 Key 卡：卡头是 provider-keys 的 name，卡身是它所属 Provider 下的模型
const keyNodes = computed(() =>
  providerKeys.value.map((key) => {
    const live = liveByKey.value.get(key.id);
    const health = key.health || 'HEALTHY';
    const rows = modelsByProvider.value.get(key.providerId) || [];
    return {
      id: key.id,
      name: key.name || '未命名 Key',
      hint: key.hint || '',
      providerId: key.providerId,
      providerName: providerNames.value.get(key.providerId) || key.providerId || '',
      health,
      healthLabel: HEALTH_LABELS[health] || health,
      healthTone: HEALTH_TONES[health] || 'muted',
      disabledUntil: Number(key.disabledUntil) || 0,
      active: Boolean(live && live.count),
      reverse: live?.phase === 'RECEIVING',
      models: rows
        .map((model) => ({
          id: model.id,
          modelId: model.modelId,
          name: model.displayName || model.modelId,
          available: model.available !== false,
          live: Boolean(live && live.models.has(model.modelId)),
        }))
        // 正在用的排最前（「使用中」的绿标签跟第一行），其余保持登记顺序
        .sort((a, b) => Number(b.live) - Number(a.live)),
    };
  }),
);

/* ---------- 流向图 Key 卡片的模型折叠（默认 4 个，其余点开） ---------- */

const MODEL_PREVIEW = 4;
// keyId -> 是否展开。默认折叠
const expandedModels = reactive({});

function shownModels(node) {
  return expandedModels[node.id] ? node.models : node.models.slice(0, MODEL_PREVIEW);
}

function hiddenModelCount(node) {
  return Math.max(0, node.models.length - MODEL_PREVIEW);
}

function toggleModels(nodeId) {
  expandedModels[nodeId] = !expandedModels[nodeId];
}

/* ---------- 中间 carpet 节点要展示的东西 ---------- */

const clientSubjects = computed(() => {
  const out = [];
  for (const item of inFlight.value) {
    if (item.subject && !out.includes(item.subject)) out.push(item.subject);
  }
  return out;
});

// 调用方最多列 4 个，多的折成 +N，别把节点撑成一列
const shownSubjects = computed(() => clientSubjects.value.slice(0, 4));
const extraSubjects = computed(() => Math.max(0, clientSubjects.value.length - 4));

const liveModelNames = computed(() => {
  const out = [];
  for (const item of inFlight.value) {
    const segment = lastSegment(item.model);
    if (!segment) continue;
    const name = displayNameOf(segment);
    if (!out.includes(name)) out.push(name);
  }
  return out;
});

const coreModelLabel = computed(() => {
  const names = liveModelNames.value;
  if (!names.length) return '—';
  if (names.length === 1) return names[0];
  return `${names.length} 个模型`;
});

const liveHints = computed(() => {
  const out = [];
  for (const item of inFlight.value) {
    if (item.keyHint && !out.includes(item.keyHint)) out.push(item.keyHint);
  }
  return out;
});

const coreKeyLabel = computed(() => {
  const hints = liveHints.value;
  if (!hints.length) return '—';
  return hints.length === 1 ? hints[0] : `${hints[0]} +${hints.length - 1}`;
});

// 键禁用时显示剩余冷却时间；每秒重算，所以放在函数里而不是 computed
function cooldownText(node) {
  if (node.health !== 'DISABLED') return '';
  const until = Number(node.disabledUntil) || 0;
  if (!until || until <= tickNow.value) return '';
  const minutes = Math.max(1, Math.ceil((until - tickNow.value) / 60000));
  return ` · 剩余 ${minutes} 分钟`;
}

/* ---------- 连线几何：量真实像素，再连贝塞尔 ---------- */

const flowEl = ref(null);
const clientEl = ref(null);
const coreEl = ref(null);
const keyCardEls = new Map(); // keyId -> DOM 元素
const wireBox = reactive({ w: 0, h: 0 });
const wirePaths = ref({ client: '', keys: {} });

let measureFrame = 0;
let sizeObserver = null;

function setKeyCardEl(id, el) {
  if (el) keyCardEls.set(id, el);
  else keyCardEls.delete(id);
}

// 控制点向两侧各拉出半条横距，出来的是顺滑的 S 形，不是折线
function bezier(x1, y1, x2, y2) {
  const dx = Math.max(16, (x2 - x1) * 0.5);
  return (
    `M ${round1(x1)} ${round1(y1)} ` +
    `C ${round1(x1 + dx)} ${round1(y1)}, ${round1(x2 - dx)} ${round1(y2)}, ${round1(x2)} ${round1(y2)}`
  );
}

function round1(value) {
  return Math.round(value * 10) / 10;
}

function sameKeys(a, b) {
  const left = Object.keys(a);
  const right = Object.keys(b);
  if (left.length !== right.length) return false;
  return left.every((key) => a[key] === b[key]);
}

function measure() {
  const root = flowEl.value;
  if (!root) return;
  if (window.matchMedia(STACK_QUERY).matches) return; // 堆叠时连线由分隔符代替

  const box = root.getBoundingClientRect();
  if (!box.width || !box.height) return;

  const client = clientEl.value?.getBoundingClientRect();
  const core = coreEl.value?.getBoundingClientRect();
  const next = { client: '', keys: {} };

  if (client && core) {
    next.client = bezier(
      client.right - box.left,
      client.top + client.height / 2 - box.top,
      core.left - box.left,
      core.top + core.height / 2 - box.top,
    );
  }

  if (core) {
    const x1 = core.right - box.left;
    const y1 = core.top + core.height / 2 - box.top;
    for (const node of keyNodes.value) {
      const el = keyCardEls.get(node.id);
      if (!el) continue;
      const rect = el.getBoundingClientRect();
      next.keys[node.id] = bezier(x1, y1, rect.left - box.left, rect.top + rect.height / 2 - box.top);
    }
  }

  wireBox.w = Math.round(box.width);
  wireBox.h = Math.round(box.height);
  // 几何没变就别动 DOM：路径重设会让 Vue 反复 patch 属性，动画也跟着抖
  if (next.client === wirePaths.value.client && sameKeys(next.keys, wirePaths.value.keys)) return;
  wirePaths.value = next;
}

function scheduleMeasure() {
  if (measureFrame) return;
  measureFrame = requestAnimationFrame(() => {
    measureFrame = 0;
    measure();
  });
}

/* ---------- 拉数据 ---------- */

function markFresh(snapshot) {
  const rows = Array.isArray(snapshot?.recent) ? snapshot.recent : [];
  const ids = new Set(rows.map((row) => row.traceId));
  if (!firstPoll) {
    const until = Date.now() + FLASH_MS;
    for (const id of ids) if (!seenIds.has(id)) flash[id] = until;
  }
  seenIds = ids;
  firstPoll = false;
}

async function pollActivity() {
  if (polling) return;
  polling = true;
  try {
    const snapshot = await getActivity(RECENT_LIMIT);
    markFresh(snapshot);
    activity.value = snapshot;
    disconnected.value = false;
  } catch {
    // 轮询失败不弹错误：保留上一帧，只在标题旁提示一句
    disconnected.value = true;
  } finally {
    polling = false;
    flowLoading.value = false;
  }
}

async function loadNodes() {
  // 三份节点数据互相独立，某一类挂了不该让图画不出来
  const [keyResult, modelResult, providerResult] = await Promise.allSettled([
    listProviderKeys(),
    listModels(),
    listProviders(),
  ]);
  if (keyResult.status === 'fulfilled') providerKeys.value = keyResult.value || [];
  if (modelResult.status === 'fulfilled') models.value = modelResult.value || [];
  if (providerResult.status === 'fulfilled') providers.value = providerResult.value || [];
  nodesFailed.value = keyResult.status === 'rejected' || modelResult.status === 'rejected';
  nextTick(scheduleMeasure);
}

async function load() {
  loading.value = true;
  error.value = '';
  // 两块数据互相独立：某一块失败（例如预览模式下读不到 GET /）不该把整页拖垮
  const [statusResult, usageResult] = await Promise.allSettled([getStatus(), getUsageSummary(1)]);
  if (statusResult.status === 'fulfilled') status.value = statusResult.value;
  if (usageResult.status === 'fulfilled') summary.value = usageResult.value;

  const failures = [statusResult, usageResult]
    .filter((result) => result.status === 'rejected')
    .map((result) => result.reason?.message)
    .filter(Boolean);
  error.value = failures.join('；');
  loading.value = false;
}

// 「刷新」按钮：状态 / 用量 / 节点 / 流向 一起推一遍
async function refreshAll() {
  await Promise.all([load(), loadNodes(), pollActivity()]);
}

/* ---------- 表格用的格式化（都依赖 tickNow 每秒重算） ---------- */

function relativeTime(ts) {
  const value = Number(ts);
  if (!Number.isFinite(value)) return '—';
  const diff = tickNow.value - value;
  if (diff < 0) return formatDateTime(value);

  const seconds = Math.floor(diff / 1000);
  if (seconds < 3) return '刚刚';
  if (seconds < 60) return `${seconds} 秒前`;
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return `${minutes} 分钟前`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `${hours} 小时前`;
  // 超过一天就别再算「几天前」了，直接给日期
  return formatDateTime(value);
}

function formatLatency(ms) {
  const n = Number(ms);
  if (!Number.isFinite(n) || n < 0) return '—';
  return n >= 1000 ? `${(n / 1000).toFixed(1)} s` : `${Math.round(n)} ms`;
}

function isFresh(traceId) {
  const until = flash[traceId];
  return Boolean(until) && until > tickNow.value;
}

function pruneFlash() {
  const now = Date.now();
  for (const id of Object.keys(flash)) {
    if (flash[id] <= now) delete flash[id];
  }
}

/* ---------- 其它 ---------- */

async function copyBaseUrl() {
  const ok = await copyText(baseUrl.value);
  toast(ok ? '已复制接入地址' : '复制失败，请手动选中复制', ok ? 'success' : 'error');
}

function gotoProviders() {
  window.location.hash = '#/providers';
}

function gotoSnippets() {
  window.location.hash = '#/snippets';
}

watch([inFlight, keyNodes], () => nextTick(scheduleMeasure));

onMounted(async () => {
  await Promise.all([load(), pollActivity(), loadNodes()]);
  nextTick(() => {
    measure();
    if (typeof ResizeObserver !== 'undefined' && flowEl.value) {
      sizeObserver = new ResizeObserver(scheduleMeasure);
      sizeObserver.observe(flowEl.value);
    }
  });

  pollTimer = setInterval(pollActivity, POLL_MS);
  nodesTimer = setInterval(loadNodes, NODES_MS);
  clockTimer = setInterval(() => {
    tickNow.value = Date.now();
    pruneFlash();
  }, 1000);
});

onBeforeUnmount(() => {
  // 三个 timer + 一个 rAF + 一个 observer，一个都不能留
  clearInterval(pollTimer);
  clearInterval(nodesTimer);
  clearInterval(clockTimer);
  if (measureFrame) cancelAnimationFrame(measureFrame);
  sizeObserver?.disconnect();
  sizeObserver = null;
  keyCardEls.clear();
});
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">概览</h1>
        <p class="page-desc">carpet 本机网关的运行状态与今日用量；最下面是实时流向和最近请求。</p>
      </div>
      <div class="toolbar">
        <button class="btn" type="button" :disabled="loading" @click="refreshAll">
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
      </div>
    </div>

    <div v-if="error" class="error-box">
      <span>{{ error }}</span>
      <button class="btn btn-sm" type="button" @click="load">重试</button>
    </div>

    <div class="grid-2">
      <section class="card">
        <div class="card-head">
          <div>
            <div class="card-title">服务</div>
            <div class="card-sub">carpet 自己报的状态</div>
          </div>
          <Badge v-if="status" :tone="status.ok ? 'ok' : 'danger'">
            {{ status.ok ? '运行中' : '异常' }}
          </Badge>
        </div>

        <dl class="kv">
          <dt>名称</dt>
          <dd>{{ status?.name || '—' }}</dd>
          <dt>版本</dt>
          <dd>{{ status?.version || '—' }}</dd>
          <dt>本机地址</dt>
          <dd class="mono">{{ origin }}</dd>
          <dt>Provider</dt>
          <dd>{{ status ? `${status.providers} 个` : '—' }}</dd>
          <dt>模型</dt>
          <dd>{{ status ? `${status.models} 个可用` : '—' }}</dd>
        </dl>

        <div v-if="endpoints.length" class="endpoints">
          <div class="field-label">对外接口</div>
          <ul class="endpoint-list">
            <li v-for="item in endpoints" :key="item.key">
              <span>{{ item.label }}</span>
              <code>{{ item.value }}</code>
            </li>
          </ul>
        </div>
      </section>

      <section class="card">
        <div class="card-head">
          <div>
            <div class="card-title">今日用量</div>
            <div class="card-sub">按本地日期切，含所有调用方</div>
          </div>
        </div>

        <div v-if="!totals" class="empty">{{ loading ? '加载中…' : '没有拿到用量数据' }}</div>
        <template v-else>
          <div class="stat-grid">
            <div class="stat">
              <div class="stat-label">请求数</div>
              <div class="stat-value">{{ formatInt(totals.requests) }}</div>
            </div>
            <div class="stat">
              <div class="stat-label">Token</div>
              <div class="stat-value">{{ formatInt(totals.totalTokens) }}</div>
              <div class="stat-hint">
                入 {{ formatInt(totals.promptTokens) }} · 出 {{ formatInt(totals.completionTokens) }}
              </div>
            </div>
            <div class="stat">
              <div class="stat-label">花费（美元）</div>
              <div class="stat-value">{{ formatUsd(totals.cost) }}</div>
            </div>
            <div class="stat">
              <div class="stat-label">失败 / 中断</div>
              <div class="stat-value">
                {{ formatInt(totals.failedRequests) }} / {{ formatInt(totals.abortedRequests) }}
              </div>
              <div class="stat-hint">状态 ≥ 400 计失败</div>
            </div>
          </div>
          <p v-if="totals.estimatedRequests" class="note hint">
            其中 {{ formatInt(totals.estimatedRequests) }} 次 token 是按字符估算的（上游没回 usage）。
          </p>
        </template>
      </section>
    </div>

    <div class="grid-2">
      <section class="card">
        <div class="card-head">
          <div>
            <div class="card-title">上游 Key 健康</div>
            <div class="card-sub">共 {{ providerKeys.length }} 把，全部 Provider 合计</div>
          </div>
          <button class="btn btn-sm btn-ghost" type="button" @click="gotoProviders">
            管理
          </button>
        </div>

        <div class="stat-grid">
          <div class="stat">
            <div class="stat-label">健康</div>
            <div class="stat-value">{{ keyHealth.healthy }}</div>
            <div class="stat-hint">HEALTHY</div>
          </div>
          <div class="stat">
            <div class="stat-label">降级</div>
            <div class="stat-value">{{ keyHealth.degraded }}</div>
            <div class="stat-hint">
              DEGRADED{{ keyHealth.halfOpen ? `（含半开 ${keyHealth.halfOpen}）` : '' }}
            </div>
          </div>
          <div class="stat">
            <div class="stat-label">禁用</div>
            <div class="stat-value">{{ keyHealth.disabled }}</div>
            <div class="stat-hint">DISABLED</div>
          </div>
        </div>
        <p class="note hint">
          禁用的 Key 在冷却到期后会自动半开探活；也可以到 Provider 页手动恢复。
        </p>
      </section>

      <section class="card">
        <div class="card-head">
          <div>
            <div class="card-title">接入方式</div>
            <div class="card-sub">OpenAI 兼容，客户端只需改 baseURL 和模型名</div>
          </div>
        </div>

        <div class="field">
          <span class="field-label">Base URL</span>
          <div class="baseurl-row">
            <code class="baseurl">{{ baseUrl }}</code>
            <button class="btn btn-sm" type="button" @click="copyBaseUrl">复制</button>
          </div>
        </div>

        <p class="baseurl-note">
          模型名写成 <code>provider/model</code>（例如 <code>xf/deepseek-v4-pro</code>），
          或者 <code>group/名字</code>（例如 <code>group/daily</code>）来走路由组的降级链。
        </p>
        <p class="baseurl-note">
          本机调用不需要 apiKey；给局域网的人用需要 <code>cp_</code> 开头的网关 Key（在「网关 Key」页生成）。
        </p>
        <pre class="code-block">curl {{ baseUrl }}/models</pre>
        <div class="snippets-link">
          <button class="btn btn-sm btn-primary" type="button" @click="gotoSnippets">
            查看各工具的接入片段（Codex / Claude Code / SDK）
          </button>
        </div>
      </section>
    </div>
    <!-- 实时流向：客户端 → carpet → 上游 Key -->
    <section class="card flow-card">
      <div class="card-head">
        <div>
          <div class="card-title">实时流向</div>
          <div class="card-sub">
            客户端 → carpet → 上游 Key；在途 {{ liveCount }} 条
            <template v-if="pendingAssign"> · {{ pendingAssign }} 条还在选 Key</template>
          </div>
        </div>
        <div class="flow-status">
          <span class="live-tag" :class="{ 'is-off': disconnected }">
            <span class="live-dot"></span>
            {{ disconnected ? '连接中断，重试中' : '实时 · 0.8 秒一帧' }}
          </span>
        </div>
      </div>

      <p v-if="!flowLoading && nodesFailed" class="flow-hint hint">
        读不到上游 Key / 模型列表，60 秒后自动重试。
      </p>
      <p v-else-if="!flowLoading && !keyNodes.length" class="flow-hint hint">
        还没有配置上游 Key，图里暂时只有客户端和 carpet。
      </p>

      <div ref="flowEl" class="flow">
        <!-- 连线层：坐标是量出来的真实像素，所以曲线正好从卡片边缘进出 -->
        <svg
          class="flow-wires"
          :width="wireBox.w"
          :height="wireBox.h"
          :viewBox="`0 0 ${wireBox.w || 1} ${wireBox.h || 1}`"
          aria-hidden="true"
        >
          <!-- 客户端 ↔ carpet：路径永远按「请求方向」画，收到响应时只翻 animation-direction -->
          <g
            v-if="wirePaths.client"
            class="wire"
            :class="{ 'is-active': liveCount > 0, 'is-reverse': clientReverse }"
          >
            <path class="wire-base" :d="wirePaths.client" />
            <path class="wire-flow" :d="wirePaths.client" />
            <path class="wire-head" :d="wirePaths.client" pathLength="100" />
          </g>

          <!-- carpet ↔ 每张 Key 卡 -->
          <template v-for="node in keyNodes" :key="node.id">
            <g
              v-if="wirePaths.keys[node.id]"
              class="wire"
              :class="{ 'is-active': node.active, 'is-reverse': node.reverse }"
            >
              <path class="wire-base" :d="wirePaths.keys[node.id]" />
              <path class="wire-flow" :d="wirePaths.keys[node.id]" />
              <path class="wire-head" :d="wirePaths.keys[node.id]" pathLength="100" />
            </g>
          </template>
        </svg>

        <div class="flow-grid">
          <!-- 左：客户端 -->
          <div class="flow-col flow-col--client">
            <div ref="clientEl" class="node node-client" :class="{ 'is-active': liveCount > 0 }">
              <div class="node-eyebrow">客户端</div>
              <div v-if="shownSubjects.length" class="client-chips">
                <span v-for="subject in shownSubjects" :key="subject" class="client-chip">
                  {{ subject }}
                </span>
                <span v-if="extraSubjects" class="client-chip is-extra">+{{ extraSubjects }}</span>
              </div>
              <div v-else class="node-idle">等待请求</div>
              <div class="node-foot">/v1 · OpenAI 兼容</div>
            </div>
          </div>

          <!-- 中：carpet 自己 -->
          <div class="flow-col flow-col--core">
            <div ref="coreEl" class="node node-core" :class="{ 'is-active': liveCount > 0 }">
              <div class="core-brand">carpet</div>
              <div class="core-count">{{ liveCount }}</div>
              <div class="core-unit">在途请求</div>
              <div class="core-meta">
                <span class="core-meta-label">模型</span>
                <span class="core-meta-value" :title="liveModelNames.join('、')">
                  {{ coreModelLabel }}
                </span>
              </div>
              <div class="core-meta">
                <span class="core-meta-label">Key</span>
                <span class="core-meta-value is-mono" :title="liveHints.join('、')">
                  {{ coreKeyLabel }}
                </span>
              </div>
            </div>
          </div>

          <!-- 右：每把上游 Key 一张卡 -->
          <div class="flow-col flow-col--keys">
            <article
              v-for="node in keyNodes"
              :key="node.id"
              :ref="(el) => setKeyCardEl(node.id, el)"
              class="key-card"
              :class="{ 'is-active': node.active }"
            >
              <header class="key-head">
                <div class="key-id">
                  <div class="key-name" :title="node.name">{{ node.name }}</div>
                  <div class="key-sub">
                    <span v-if="node.hint" class="key-hint" :title="node.hint">{{ node.hint }}</span>
                    <span v-if="node.providerName" class="key-provider">{{ node.providerName }}</span>
                  </div>
                </div>
                <Badge :tone="node.healthTone">
                  {{ node.healthLabel }}{{ cooldownText(node) }}
                </Badge>
              </header>

              <ul v-if="node.models.length" class="model-list">
                <li
                  v-for="model in shownModels(node)"
                  :key="model.id"
                  class="model-row"
                  :class="{ 'is-live': model.live, 'is-off': !model.available }"
                  :title="model.modelId"
                >
                  <ModelIcon
                    :model-id="model.modelId"
                    :size="18"
                    :muted="!model.available"
                  />
                  <span class="model-name">{{ model.name }}</span>
                  <span v-if="model.live" class="model-live-badge">使用中</span>
                </li>
              </ul>
              <button
                v-if="hiddenModelCount(node)"
                class="model-toggle"
                type="button"
                @click="toggleModels(node.id)"
              >
                {{ expandedModels[node.id]
                  ? '收起'
                  : `展开其余 ${hiddenModelCount(node)} 个模型`
                }}
              </button>
              <p v-else-if="!node.models.length" class="model-empty">这个 Provider 下还没有登记模型</p>
            </article>
          </div>
        </div>
      </div>

      <p class="flow-legend hint">
        线在流动 = 这条链路上有请求：SENDING 往外走（客户端 → Key），RECEIVING 整条反向（Key → 客户端）。
      </p>
    </section>

    <!-- 最近请求 -->
    <section class="card">
      <div class="card-head">
        <div>
          <div class="card-title">最近请求</div>
          <div class="card-sub">新的在前，最多 20 条；「时间」每秒重算一次。</div>
        </div>
        <Badge v-if="liveCount" tone="info">{{ liveCount }} 条在途</Badge>
      </div>

      <div v-if="!recent.length" class="empty">
        {{ flowLoading ? '加载中…' : '还没有请求记录。客户端发起一次调用就能在这里看到。' }}
      </div>
      <div v-else class="table-wrap">
        <table class="table">
          <thead>
            <tr>
              <th>时间</th>
              <th>模型</th>
              <th>Key</th>
              <th class="num">耗时</th>
              <th>状态</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="row in recent"
              :key="row.traceId"
              :class="{ 'row-new': isFresh(row.traceId) }"
            >
              <td class="time-cell">{{ relativeTime(row.finishedAt) }}</td>
              <td>
                <div class="model-cell">
                  <ModelIcon :model-id="iconIdOf(row.model)" :size="20" />
                  <span class="model-cell-name" :title="row.model || ''">
                    {{ displayNameOf(row.model) }}
                  </span>
                </div>
              </td>
              <td>
                <div class="key-cell">
                  <span class="key-cell-name">{{ row.keyName || row.keyHint || '-' }}</span>
                  <span v-if="row.keyName && row.keyHint" class="key-cell-hint">
                    {{ row.keyHint }}
                  </span>
                </div>
              </td>
              <td class="num">{{ formatLatency(row.latencyMs) }}</td>
              <td class="status-cell">
                <Badge :tone="row.ok ? 'ok' : 'danger'">{{ row.ok ? '成功' : '失败' }}</Badge>
                <span v-if="!row.ok && row.errorCode" class="chip chip-error">
                  {{ row.errorCode }}
                </span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>

  </div>
</template>

<style scoped>
/* ---------- 顶部实时状态 ---------- */

.live-tag {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 26px;
  padding: 0 10px;
  border-radius: 999px;
  background: var(--cp-ok-soft);
  color: var(--cp-ok);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.live-tag.is-off {
  background: var(--cp-warn-soft);
  color: var(--cp-warn);
}

.live-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}

.flow-status {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
}

.flow-hint {
  margin-bottom: 10px;
}

.flow-legend {
  margin-top: 12px;
  text-align: center;
}

/* ---------- 三列骨架 ---------- */

.flow {
  position: relative;
}

.flow-grid {
  display: grid;
  /* 左客户端 / 中 carpet / 右 Key 卡；列间距就是连线走的那段。
     下限写 0 而不是固定 px：视口刚过断点时列会自己收窄，不会把卡片挤出横向滚动条 */
  grid-template-columns: minmax(0, 176px) minmax(0, 168px) minmax(0, 400px);
  column-gap: 72px;
  align-items: stretch;
  justify-content: center;
}

.flow-col {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.flow-col--client,
.flow-col--core {
  justify-content: center;
  align-items: stretch;
}

.flow-col--keys {
  justify-content: center;
  gap: 14px;
}

/* ---------- 节点通用 ---------- */

.node {
  position: relative;
  z-index: 1;
  padding: 14px 16px;
  border: 1px solid var(--cp-border);
  border-radius: 14px;
  background: var(--cp-surface);
  box-shadow: 0 1px 2px rgba(15, 24, 40, 0.06), 0 8px 24px -12px rgba(15, 24, 40, 0.18);
  transition: box-shadow 0.12s ease, transform 0.12s ease, border-color 0.12s ease;
}

/* 活跃链路上的节点给一层柔光环，不闪 */
.node.is-active {
  border-color: #c7d7f7;
  box-shadow: 0 0 0 3px rgba(37, 99, 235, 0.12), 0 1px 2px rgba(15, 24, 40, 0.06),
    0 8px 24px -12px rgba(15, 24, 40, 0.18);
}

.node-eyebrow {
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.08em;
  color: var(--cp-text-3);
  text-transform: uppercase;
}

.node-idle {
  margin-top: 6px;
  font-size: 13px;
  color: var(--cp-text-3);
}

.node-foot {
  margin-top: 8px;
  font-size: 11px;
  color: var(--cp-text-3);
}

.node-client {
  padding: 12px 14px;
}

.node-client:hover {
  transform: translateY(-1px);
  box-shadow: 0 2px 4px rgba(15, 24, 40, 0.07), 0 14px 28px -14px rgba(15, 24, 40, 0.24);
}

.client-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  margin-top: 8px;
}

.client-chip {
  max-width: 100%;
  padding: 2px 8px;
  overflow: hidden;
  border-radius: 999px;
  background: var(--cp-primary-soft);
  color: var(--cp-primary);
  font-family: var(--cp-mono);
  font-size: 11px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.client-chip.is-extra {
  background: #f1f4fa;
  color: var(--cp-text-3);
  font-family: var(--cp-font);
}

/* ---------- 中间 carpet 节点 ---------- */

.node-core {
  padding: 16px 12px 14px;
  border: 0;
  /* 只是一小块品牌色渐变，不做大面积渐变 */
  background: linear-gradient(165deg, #2563eb 0%, #1d4ed8 100%);
  color: #fff;
  text-align: center;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.2), 0 1px 2px rgba(15, 24, 40, 0.08),
    0 10px 24px -14px rgba(29, 78, 216, 0.7);
}

.node-core.is-active {
  box-shadow: 0 0 0 3px rgba(37, 99, 235, 0.12), inset 0 1px 0 rgba(255, 255, 255, 0.2),
    0 12px 28px -12px rgba(29, 78, 216, 0.72);
}

.core-brand {
  font-size: 15px;
  font-weight: 700;
  letter-spacing: 0.01em;
}

.core-count {
  margin-top: 6px;
  font-size: 34px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  line-height: 1.05;
}

.core-unit {
  font-size: 11px;
  opacity: 0.78;
}

.core-meta {
  display: flex;
  align-items: baseline;
  justify-content: center;
  gap: 5px;
  min-width: 0;
  margin-top: 8px;
  font-size: 12px;
}

.core-meta-label {
  flex: none;
  font-size: 11px;
  opacity: 0.66;
}

.core-meta-value {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.core-meta-value.is-mono {
  font-family: var(--cp-mono);
  font-size: 11px;
}

/* ---------- Key 卡片 ---------- */

.key-card {
  position: relative;
  z-index: 1;
  padding: 12px 14px;
  border: 1px solid #e5e9f2;
  border-radius: 14px;
  background: #fff;
  box-shadow: 0 1px 2px rgba(15, 24, 40, 0.06), 0 8px 24px -12px rgba(15, 24, 40, 0.18);
  transition: box-shadow 0.12s ease, transform 0.12s ease, border-color 0.12s ease;
}

.key-card:hover {
  transform: translateY(-1px);
  box-shadow: 0 2px 4px rgba(15, 24, 40, 0.08), 0 14px 30px -14px rgba(15, 24, 40, 0.26);
}

.key-card.is-active {
  border-color: #c7d7f7;
  box-shadow: 0 0 0 3px rgba(37, 99, 235, 0.12), 0 1px 2px rgba(15, 24, 40, 0.06),
    0 8px 24px -12px rgba(15, 24, 40, 0.18);
}

.key-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}

.key-id {
  min-width: 0;
}

.key-name {
  overflow: hidden;
  font-size: 14px;
  font-weight: 600;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.key-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  margin-top: 2px;
  color: var(--cp-text-3);
  font-size: 12px;
}

.key-hint {
  overflow: hidden;
  font-family: var(--cp-mono);
  font-size: 11px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.key-provider {
  flex: none;
  padding: 0 6px;
  border-radius: 5px;
  background: #f3f6fb;
  color: var(--cp-text-2);
  font-size: 11px;
  white-space: nowrap;
}

/* ---------- 卡片里的模型行 ---------- */

.model-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin: 10px 0 0;
  padding: 0;
  list-style: none;
}

.model-row {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding: 4px 6px 4px 8px;
  border-radius: 8px;
  font-size: 13px;
  transition: background-color 0.12s ease, color 0.12s ease;
}

.model-row.is-off {
  opacity: 0.45;
}

/* 正在被请求的那个模型：浅蓝底 + 左侧 3px 竖条 + 脉冲小圆点 */
.model-row.is-live {
  background: var(--cp-primary-soft);
  box-shadow: inset 3px 0 0 var(--cp-primary);
  color: var(--cp-primary);
  font-weight: 600;
}

.model-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 「使用中」绿标签：当前正被请求的模型 */
.model-live-badge {
  flex: none;
  margin-left: auto;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--cp-ok-soft);
  color: var(--cp-ok);
  font-size: 11px;
  font-weight: 600;
  line-height: 1.5;
}

/* 「展开其余 N 个」折叠按钮 */
.model-toggle {
  margin-top: 6px;
  padding: 3px 8px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--cp-text-3);
  font-size: 12px;
  cursor: pointer;
  transition: background-color 0.12s ease, color 0.12s ease;
}

.model-toggle:hover {
  background: var(--cp-primary-soft);
  color: var(--cp-primary);
}

.model-empty {
  margin-top: 8px;
  font-size: 12px;
  color: var(--cp-text-3);
}

/* ---------- 连线与水流 ---------- */

.flow-wires {
  position: absolute;
  top: 0;
  left: 0;
  z-index: 0;
  overflow: visible;
  pointer-events: none;
}

.wire-base {
  fill: none;
  stroke: #dde3ee;
  stroke-width: 1.5;
  stroke-linecap: round;
}

/* 深色虚线水流：只有 stroke-dashoffset 在动，方向靠 animation-direction 翻 */
.wire-flow {
  fill: none;
  stroke: var(--cp-primary);
  stroke-width: 2.5;
  stroke-linecap: round;
  stroke-dasharray: 6 10;
  opacity: 0;
  filter: drop-shadow(0 0 4px rgba(37, 99, 235, 0.45));
  animation: wire-dash 0.9s linear infinite;
  animation-play-state: paused;
}

/* 沿线跑的那个发光点：用一小段圆头虚线冒充圆点，pathLength=100 把它归一化成百分比 */
.wire-head {
  fill: none;
  stroke: #fff;
  stroke-width: 5.5;
  stroke-linecap: round;
  stroke-dasharray: 0.5 120;
  opacity: 0;
  filter: drop-shadow(0 0 5px rgba(37, 99, 235, 0.9));
  animation: wire-dot 2.4s linear infinite;
  animation-play-state: paused;
}

.wire.is-active .wire-base {
  stroke: #c3d3f5;
}

.wire.is-active .wire-flow,
.wire.is-active .wire-head {
  opacity: 1;
  animation-play-state: running;
}

/* 收到上游回话：同一条路径原地反向，元素不重建 → 不会有重启动画的那一帧 */
.wire.is-reverse .wire-flow,
.wire.is-reverse .wire-head {
  animation-direction: reverse;
}

@keyframes wire-dash {
  from {
    stroke-dashoffset: 0;
  }
  to {
    /* 32 = 2 × (6 + 10)，正好两个整周期，循环首尾无缝 */
    stroke-dashoffset: -32;
  }
}

@keyframes wire-dot {
  from {
    stroke-dashoffset: 0;
  }
  to {
    /* pathLength 归一化成 100，走完一整条线正好一个周期，从这头出、那头进 */
    stroke-dashoffset: -100;
  }
}

/* ---------- 表格 ---------- */

.model-cell {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.model-cell-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.key-cell {
  display: flex;
  flex-direction: column;
  line-height: 1.4;
}

.key-cell-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.key-cell-hint {
  color: var(--cp-text-3);
  font-family: var(--cp-mono);
  font-size: 11px;
}

.time-cell {
  color: var(--cp-text-2);
  white-space: nowrap;
}

.status-cell {
  white-space: nowrap;
}

.chip-error {
  margin-left: 6px;
  background: var(--cp-danger-soft);
  color: var(--cp-danger);
}

/* 新到的行闪一下，1.2 秒内自己淡回去 */
.row-new {
  animation: row-flash 1.2s ease-out;
}

@keyframes row-flash {
  from {
    background: var(--cp-primary-soft);
  }
  to {
    background: transparent;
  }
}

/* ---------- 原有卡片的小件 ---------- */

.endpoints {
  margin-top: 14px;
}

.endpoint-list {
  margin: 6px 0 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--cp-text-2);
}

.endpoint-list li {
  display: flex;
  justify-content: space-between;
  gap: 12px;
}

.endpoint-list code {
  color: var(--cp-text);
}

.note {
  margin-top: 10px;
}

.baseurl-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.baseurl {
  flex: 1 1 220px;
  padding: 7px 10px;
  border: 1px solid var(--cp-border);
  border-radius: var(--cp-radius-sm);
  background: #f7f9fd;
  font-size: 13px;
  word-break: break-all;
}

.baseurl-note {
  margin-top: 10px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--cp-text-2);
}

.snippets-link {
  margin-top: 12px;
}

.baseurl-note code {
  padding: 1px 5px;
  border-radius: 4px;
  background: #f3f6fb;
  color: var(--cp-text);
  font-size: 12px;
}

/* ---------- 动效偏好 ---------- */

/* 侧栏还在的窄视口：列间距收一点，仍留出画连线的空当 */
@media (max-width: 1040px) {
  .flow-grid {
    column-gap: 44px;
  }
}

@media (prefers-reduced-motion: reduce) {
  /* 关掉流动动画，但活跃链路的高亮 / 竖条都留着 */
  .wire-flow,
  .row-new {
    animation: none;
  }

  /* 光点停在起点会像个孤立的圆点，干脆不画；静态虚线已经能表达「这条链路是活的」 */
  .wire-head {
    display: none;
  }

  .node-client:hover,
  .key-card:hover {
    transform: none;
  }
}

/* ---------- ≤860px：三列改成纵向堆叠，连线换成竖向箭头 ---------- */

@media (max-width: 860px) {
  .flow-grid {
    grid-template-columns: minmax(0, 1fr);
    column-gap: 0;
    row-gap: 0;
    justify-content: stretch;
  }

  .flow-col--client,
  .flow-col--core,
  .flow-col--keys {
    align-items: stretch;
    justify-content: flex-start;
  }

  .flow-col--core::before,
  .flow-col--keys::before {
    content: '↓';
    display: block;
    margin: 8px 0;
    color: var(--cp-text-3);
    font-size: 15px;
    line-height: 1;
    text-align: center;
  }

  .flow-col--keys {
    gap: 10px;
  }

  /* 堆叠后没有横向连线可画，整层藏掉 */
  .flow-wires {
    display: none;
  }

  .node-core {
    text-align: left;
  }

  .core-meta {
    justify-content: flex-start;
  }

  .flow-legend {
    text-align: left;
  }
}
</style>
