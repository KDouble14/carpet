<script setup>
import { computed, onMounted, ref } from 'vue';
import Badge from '../components/Badge.vue';
import { getStatus, getUsageSummary, listProviderKeys } from '../api.js';
import { toast } from '../composables/toast.js';
import { copyText } from '../utils/clipboard.js';
import { formatInt, formatUsd } from '../utils/format.js';

// 后端 / 返回的 endpoints 用短名字，这里翻成中文
const ENDPOINT_LABELS = { models: '模型列表', chat: '对话补全', admin: '管理接口' };

const status = ref(null);
const summary = ref(null);
const providerKeys = ref([]);
const loading = ref(false);
const error = ref('');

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

async function load() {
  loading.value = true;
  error.value = '';
  // 三块数据互相独立：某一块失败（例如预览模式下读不到 GET /）不该把整页拖垮
  const [statusResult, usageResult, keysResult] = await Promise.allSettled([
    getStatus(),
    getUsageSummary(1),
    listProviderKeys(),
  ]);
  if (statusResult.status === 'fulfilled') status.value = statusResult.value;
  if (usageResult.status === 'fulfilled') summary.value = usageResult.value;
  if (keysResult.status === 'fulfilled') providerKeys.value = keysResult.value;

  const failures = [statusResult, usageResult, keysResult]
    .filter((result) => result.status === 'rejected')
    .map((result) => result.reason?.message)
    .filter(Boolean);
  error.value = failures.join('；');
  loading.value = false;
}

async function copyBaseUrl() {
  const ok = await copyText(baseUrl.value);
  toast(ok ? '已复制接入地址' : '复制失败，请手动选中复制', ok ? 'success' : 'error');
}

function gotoProviders() {
  window.location.hash = '#/providers';
}

onMounted(load);
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">概览</h1>
        <p class="page-desc">carpet 本机网关的运行状态与今日用量。</p>
      </div>
      <div class="toolbar">
        <button class="btn" type="button" :disabled="loading" @click="load">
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
      </section>
    </div>
  </div>
</template>

<style scoped>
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

.baseurl-note code {
  padding: 1px 5px;
  border-radius: 4px;
  background: #f3f6fb;
  color: var(--cp-text);
  font-size: 12px;
}
</style>
