<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue';
import Badge from '../components/Badge.vue';
import { getActivity, listModels, listProviderKeys, listProviders } from '../api.js';
import { formatDateTime } from '../utils/format.js';

/**
 * Magpie 流向：此刻网关里正在发生什么。
 *
 * 数据只有一处来源（GET /api/admin/activity，全在内存里）：inFlight 画动画、recent 填表格。
 * 图用「左 Provider 列 → 中间 carpet 竖条 → 右客户端」三列 flex 拼出来，每个 Provider 那一行
 * 自带一根 6px 高的 SVG 线，线的两端就是该行左右两侧的边缘，所以不需要量 DOM、不需要绝对定位，
 * 宽度怎么变都对得上。水流就是这个 SVG line 上的 stroke-dasharray 动画。
 */

// 轮询节奏：0.8 秒一帧。再密对眼睛没帮助，只会白烧 CPU
const POLL_MS = 800;
// Provider / Key / 模型这些节点变化很慢，60 秒刷一次足够
const NODES_MS = 60000;
const RECENT_LIMIT = 20;
// 新到的行高亮多久（毫秒）
const FLASH_MS = 1600;

const activity = ref(null); // 上一帧快照：轮询失败时保留，不清空
const providers = ref([]);
const providerKeys = ref([]);
const models = ref([]);
const disconnected = ref(false);
const loading = ref(true);
const tickNow = ref(Date.now());
const flash = reactive({}); // traceId -> 高亮到期的时刻

let pollTimer = null;
let nodesTimer = null;
let clockTimer = null;
let polling = false; // 上一轮还没回来就跳过，避免慢接口把请求堆起来
let seenIds = new Set();
let firstPoll = true;

const inFlight = computed(() => activity.value?.inFlight || []);
const recent = computed(() => activity.value?.recent || []);
const liveCount = computed(() => inFlight.value.length);

/* ---------- 节点数据（按 providerId 归堆） ---------- */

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

const keysByProvider = computed(() => groupBy(providerKeys.value, 'providerId'));
const modelsByProvider = computed(() => groupBy(models.value, 'providerId'));
const liveByProvider = computed(() =>
  groupBy(
    inFlight.value.filter((item) => item.providerId),
    'providerId',
  ),
);

// 健康色点：有禁用就是红，有降级/半开就是黄，全健康才是绿
function worstHealth(keys) {
  if (!keys.length) return 'none';
  if (keys.some((key) => key.health === 'DISABLED')) return 'danger';
  if (keys.some((key) => key.health !== 'HEALTHY')) return 'warn';
  return 'ok';
}

// 刻意不按在途数排序：行顺序一帧一变，图会跳
const providerNodes = computed(() =>
  providers.value.map((provider) => {
    const keys = keysByProvider.value.get(provider.id) || [];
    const live = liveByProvider.value.get(provider.id) || [];
    return {
      id: provider.id,
      name: provider.name || provider.id,
      keyCount: keys.length,
      modelCount: (modelsByProvider.value.get(provider.id) || []).length,
      health: worstHealth(keys),
      off: provider.enabled === false,
      live: live.length,
      // 该 Provider 最新那条在途请求的方向：SENDING = 水往外（carpet → provider）
      phase: live[0]?.phase || '',
    };
  }),
);

/* ---------- 方向 ---------- */

const hasSending = computed(() => inFlight.value.some((item) => item.phase === 'SENDING'));
const hasReceiving = computed(() => inFlight.value.some((item) => item.phase === 'RECEIVING'));

/**
 * 客户端那一段的方向：只有「都在等上游」时才表示请求正进来（客户端 → carpet，动画反向）；
 * 一旦有上游回话（RECEIVING），信息量更大的是响应正回去（carpet → 客户端，动画正向）。
 */
const clientReverse = computed(() => hasSending.value && !hasReceiving.value);

// 还没选到 Key 的请求：数还是不动的，但没有可连接的 Provider 节点
const pendingAssign = computed(() => inFlight.value.filter((item) => !item.providerId).length);

const liveHints = computed(() => {
  const hints = [];
  for (const item of inFlight.value) {
    if (item.keyHint && !hints.includes(item.keyHint)) hints.push(item.keyHint);
  }
  return hints;
});
const primaryHint = computed(() => liveHints.value[0] || '');
const extraHints = computed(() => Math.max(0, liveHints.value.length - 1));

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
    // 轮询失败不弹错误：保留上一帧，只在页面顶部提示一句
    disconnected.value = true;
  } finally {
    polling = false;
    loading.value = false;
  }
}

async function loadNodes() {
  // 三份节点数据互相独立，某一类挂了不该让图画不出来
  const [providerResult, keyResult, modelResult] = await Promise.allSettled([
    listProviders(),
    listProviderKeys(),
    listModels(),
  ]);
  if (providerResult.status === 'fulfilled') providers.value = providerResult.value || [];
  if (keyResult.status === 'fulfilled') providerKeys.value = keyResult.value || [];
  if (modelResult.status === 'fulfilled') models.value = modelResult.value || [];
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

onMounted(async () => {
  await Promise.all([pollActivity(), loadNodes()]);
  pollTimer = setInterval(pollActivity, POLL_MS);
  nodesTimer = setInterval(loadNodes, NODES_MS);
  clockTimer = setInterval(() => {
    tickNow.value = Date.now();
    pruneFlash();
  }, 1000);
});

onBeforeUnmount(() => {
  clearInterval(pollTimer);
  clearInterval(nodesTimer);
  clearInterval(clockTimer);
});
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">Magpie 流向</h1>
        <p class="page-desc">
          这张图反映的是此刻网关里正在发生的请求；水流方向 = 数据流动方向。
        </p>
      </div>
      <div class="toolbar">
        <span class="live-tag" :class="{ 'is-off': disconnected }">
          <span class="live-dot"></span>
          {{ disconnected ? '连接中断，重试中' : '实时 · 0.8 秒一帧' }}
        </span>
      </div>
    </div>

    <div class="card flow-card">
      <div class="card-head">
        <div>
          <div class="card-title">此刻的流向</div>
          <div class="card-sub">
            在途 {{ liveCount }} 条 · 最近 {{ recent.length }} 条已结束
            <template v-if="pendingAssign"> · {{ pendingAssign }} 条还在选 Key</template>
          </div>
        </div>
      </div>

      <div v-if="!providerNodes.length" class="empty flow-empty">
        还没有配置上游 Provider；图里暂时只有 carpet 和客户端。
      </div>

      <div class="flow-scroll">
        <div class="flow">
          <!-- 左列：上游 Provider -->
          <div class="flow-left">
            <div v-for="node in providerNodes" :key="node.id" class="flow-row">
              <div
                class="node node-provider"
                :class="{ active: node.live > 0, 'is-off': node.off }"
                :title="`${node.name} · ${node.keyCount} 把 Key · ${node.modelCount} 个模型`"
              >
                <div class="node-line">
                  <span class="health-dot" :class="`dot-${node.health}`"></span>
                  <span class="node-name">{{ node.name }}</span>
                </div>
                <div class="node-sub">{{ node.keyCount }} 把 Key · {{ node.modelCount }} 模型</div>
                <span v-if="node.live" class="node-live">{{ node.live }} 条</span>
              </div>

              <!-- 水流：path 由左向右（provider → carpet），reverse = 水往回 / 往外发 -->
              <svg
                class="wire"
                :class="{ flowing: node.live > 0, reverse: node.phase === 'SENDING' }"
                aria-hidden="true"
              >
                <line class="wire-base" x1="0" y1="50%" x2="100%" y2="50%" />
                <line v-if="node.live > 0" class="wire-flow" x1="0" y1="50%" x2="100%" y2="50%" />
              </svg>
            </div>
          </div>

          <!-- 中间：carpet 自己（撑满整列高度，所有 Provider 的线都落在这条边） -->
          <div class="flow-mid">
            <div class="node node-carpet" :class="{ active: liveCount > 0 }">
              <div class="carpet-name">carpet</div>
              <div class="carpet-ver">网关</div>
              <div class="carpet-count">{{ liveCount }}</div>
              <div class="carpet-unit">在途请求</div>
              <!-- 压在哪把上游 Key 上：只展示一个主 Key，多的折成 +N -->
              <div v-if="liveCount && primaryHint" class="carpet-key">
                {{ primaryHint }}<span v-if="extraHints"> +{{ extraHints }}</span>
              </div>
              <div v-else-if="!liveCount" class="carpet-idle">当前空闲</div>
            </div>
          </div>

          <!-- 右列：客户端 -->
          <div class="flow-right">
            <svg
              class="wire wire-client"
              :class="{ flowing: liveCount > 0, reverse: clientReverse }"
              aria-hidden="true"
            >
              <line class="wire-base" x1="0" y1="50%" x2="100%" y2="50%" />
              <line v-if="liveCount > 0" class="wire-flow" x1="0" y1="50%" x2="100%" y2="50%" />
            </svg>
            <div class="node node-client" :class="{ active: liveCount > 0 }">
              <div class="node-name">客户端</div>
              <div class="node-sub">DSH · /v1</div>
            </div>
          </div>
        </div>
      </div>

      <p class="flow-legend hint">
        线段正在流动 = 这条链路上有请求；往右流是数据回到客户端，往左流是请求发往上游。
      </p>
    </div>

    <div class="card">
      <div class="card-head">
        <div>
          <div class="card-title">最近请求</div>
          <div class="card-sub">新的在前，这里只取 20 条（接口上限 50）；「时间」每秒重算一次。</div>
        </div>
        <Badge v-if="inFlight.length" tone="info">{{ inFlight.length }} 条在途</Badge>
      </div>

      <div v-if="!recent.length" class="empty">
        {{ loading ? '加载中…' : '还没有请求记录。客户端发起一次调用就能在这里看到。' }}
      </div>
      <div v-else class="table-wrap">
        <table class="table">
          <thead>
            <tr>
              <th>时间</th>
              <th>Key</th>
              <th>模型</th>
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
              <td class="mono">{{ row.keyHint || '-' }}</td>
              <td class="mono">{{ row.model || '—' }}</td>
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
    </div>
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

/* ---------- 流向图 ---------- */

.flow-scroll {
  overflow-x: auto;
  /* 上方留一点：第一个 Provider 的「N 条」小气泡是负偏移出卡片的 */
  padding: 8px 0 2px;
}

.flow-empty {
  padding: 0 0 12px;
}

.flow {
  --col-left: clamp(150px, 26%, 230px);
  --col-mid: 96px;
  --col-client: 104px;
  display: flex;
  align-items: stretch;
  min-width: 520px;
  max-width: 780px;
  min-height: 230px;
  margin: 0 auto;
}

.flow-left {
  display: flex;
  flex: none;
  flex-direction: column;
  justify-content: center;
  gap: 10px;
  width: var(--col-left);
}

.flow-row {
  display: flex;
  align-items: center;
  min-width: 0;
}

.flow-mid {
  display: flex;
  flex: none;
  width: var(--col-mid);
}

.flow-right {
  display: flex;
  flex: 1 1 auto;
  align-items: center;
  min-width: 0;
}

/* ---------- 节点 ---------- */

.node-provider {
  position: relative;
  flex: 0 0 auto;
  width: 66%;
  min-width: 0;
  padding: 8px 10px;
  border: 1px solid var(--cp-border);
  border-radius: var(--cp-radius);
  background: var(--cp-surface);
  transition: border-color 0.15s ease, background-color 0.15s ease, box-shadow 0.15s ease;
}

.node-provider.active {
  border-color: var(--cp-primary);
  background: var(--cp-primary-soft);
  box-shadow: 0 0 0 3px rgba(37, 99, 235, 0.12);
}

/* 停用的 Provider 仍然画出来（历史请求可能还挂在上面），只是压低存在感 */
.node-provider.is-off:not(.active) {
  background: #fbfcfe;
  opacity: 0.6;
}

.node-line {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.node-name {
  min-width: 0;
  overflow: hidden;
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.node-sub {
  margin-top: 2px;
  overflow: hidden;
  font-size: 11px;
  color: var(--cp-text-3);
  white-space: nowrap;
  text-overflow: ellipsis;
}

.node-live {
  position: absolute;
  top: -7px;
  right: -6px;
  height: 16px;
  padding: 0 6px;
  border-radius: 999px;
  background: var(--cp-primary);
  color: #fff;
  font-size: 11px;
  line-height: 16px;
}

.health-dot {
  flex: none;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--cp-text-3);
}

.dot-ok {
  background: var(--cp-ok);
}

.dot-warn {
  background: var(--cp-warn);
}

.dot-danger {
  background: var(--cp-danger);
}

.dot-none {
  background: #cdd5e3;
}

.node-carpet {
  display: flex;
  flex: 1;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 2px;
  padding: 16px 8px;
  border-radius: var(--cp-radius);
  background: var(--cp-primary);
  color: #fff;
  text-align: center;
  transition: box-shadow 0.15s ease;
}

.node-carpet.active {
  box-shadow: 0 0 0 4px rgba(37, 99, 235, 0.16);
}

.carpet-name {
  font-size: 17px;
  font-weight: 700;
  letter-spacing: -0.01em;
}

.carpet-ver {
  font-size: 11px;
  opacity: 0.75;
}

.carpet-count {
  margin-top: 10px;
  font-size: 26px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  line-height: 1.1;
}

.carpet-unit {
  font-size: 11px;
  opacity: 0.8;
}

.carpet-key {
  margin-top: 8px;
  font-family: var(--cp-mono);
  font-size: 11px;
  word-break: break-all;
  opacity: 0.92;
}

.carpet-idle {
  margin-top: 8px;
  font-size: 12px;
  opacity: 0.85;
}

.node-client {
  flex: none;
  width: var(--col-client);
  padding: 10px 8px;
  border: 1px solid var(--cp-border-strong);
  border-radius: var(--cp-radius);
  background: var(--cp-surface);
  text-align: center;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.node-client.active {
  border-color: var(--cp-primary);
  box-shadow: 0 0 0 3px rgba(37, 99, 235, 0.12);
}

/* ---------- 连线与水流 ---------- */

.wire {
  flex: 1 1 auto;
  min-width: 20px;
  height: 6px;
  /* 靠 carpet 竖条那一侧不留缝：水流要看起来是从卡片边上出去的 */
  margin: 0 0 0 6px;
  overflow: visible;
}

.wire-client {
  margin: 0 6px 0 0;
}

.wire-base {
  stroke: var(--cp-border-strong);
  stroke-width: 1.5;
  stroke-linecap: round;
}

/* 动的只有 stroke-dashoffset：虚线沿线的位移看起来就是水在流 */
.wire-flow {
  stroke: #1d4ed8;
  stroke-width: 3;
  stroke-linecap: round;
  stroke-dasharray: 7 9;
  filter: drop-shadow(0 0 3px rgba(37, 99, 235, 0.55));
  animation: magpie-flow 0.9s linear infinite;
}

/* 方向翻转：reverse 让虚线朝另一端跑（两端各自都是整周期，不会跳帧） */
.wire.reverse .wire-flow {
  animation-direction: reverse;
}

@keyframes magpie-flow {
  from {
    stroke-dashoffset: 0;
  }
  to {
    /* 32 = 2 × (7 + 9)，正好两个整周期，循环首尾无缝 */
    stroke-dashoffset: -32;
  }
}

@media (prefers-reduced-motion: reduce) {
  .wire-flow {
    animation: none;
  }
}

.flow-legend {
  margin-top: 12px;
  text-align: center;
}

/* ---------- 表格 ---------- */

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

.row-new {
  animation: row-flash 1.6s ease-out;
}

@keyframes row-flash {
  from {
    background: var(--cp-primary-soft);
  }
  to {
    background: transparent;
  }
}

/* ---------- 窄屏 ---------- */

@media (max-width: 860px) {
  .flow {
    --col-mid: 78px;
    --col-client: 88px;
  }

  .carpet-name {
    font-size: 15px;
  }

  .carpet-count {
    font-size: 22px;
  }
}
</style>
