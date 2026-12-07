<script setup>
import { computed, onMounted, ref } from 'vue';
import Badge from '../components/Badge.vue';
import BucketTable from '../components/BucketTable.vue';
import MiniBarChart from '../components/MiniBarChart.vue';
import { getUsageSummary, listRecentUsage } from '../api.js';
import {
  formatDay,
  formatDuration,
  formatInt,
  formatTime,
  formatUsd,
  statusTone,
} from '../utils/format.js';

const DAY_OPTIONS = [1, 7, 30];
const METRICS = [
  { key: 'requests', label: '请求数' },
  { key: 'totalTokens', label: 'Token' },
  { key: 'cost', label: '花费' },
];

const days = ref(7);
const summary = ref(null);
const recent = ref([]);
const loading = ref(false);
const error = ref('');
const metric = ref('requests');

const totals = computed(() => summary.value?.totals || null);
const series = computed(() => summary.value?.series || []);
const byModel = computed(() => summary.value?.byModel || []);
const byProvider = computed(() => summary.value?.byProvider || []);
const byKey = computed(() => summary.value?.byKey || []);

// 柱状图的峰值，用来在卡片头上标一个量级
const peak = computed(() => {
  if (!series.value.length) return 0;
  return Math.max(...series.value.map((point) => Number(point[metric.value]) || 0));
});
const peakLabel = computed(() => (metric.value === 'cost' ? formatUsd(peak.value) : formatInt(peak.value)));
const metricLabel = computed(
  () => METRICS.find((item) => item.key === metric.value)?.label || '请求数',
);

async function load() {
  loading.value = true;
  error.value = '';
  try {
    const [result, rows] = await Promise.all([
      getUsageSummary(days.value),
      listRecentUsage(50),
    ]);
    summary.value = result;
    recent.value = rows;
  } catch (e) {
    error.value = e.message;
  } finally {
    loading.value = false;
  }
}

function switchDays(value) {
  if (days.value === value) return;
  days.value = value;
  load();
}

onMounted(load);
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">用量与成本</h1>
        <p class="page-desc">
          每次调用都按实际模型单价记一笔台账。金额是<strong>美元</strong>（单价随上游），估算的 token 会单独标出来。
        </p>
      </div>
      <div class="toolbar">
        <div class="tabs">
          <button
            v-for="option in DAY_OPTIONS"
            :key="option"
            type="button"
            :class="{ active: days === option }"
            @click="switchDays(option)"
          >
            {{ option === 1 ? '今天' : `${option} 天` }}
          </button>
        </div>
        <button class="btn" type="button" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
      </div>
    </div>

    <div v-if="error" class="error-box">
      <span>{{ error }}</span>
      <button class="btn btn-sm" type="button" @click="load">重试</button>
    </div>

    <div v-if="!totals" class="card empty">{{ loading ? '加载中…' : '没有拿到用量数据' }}</div>
    <template v-else>
      <div class="stat-grid">
        <div class="stat">
          <div class="stat-label">请求数</div>
          <div class="stat-value">{{ formatInt(totals.requests) }}</div>
          <div class="stat-hint">{{ days === 1 ? '今天' : `最近 ${days} 天` }}</div>
        </div>
        <div class="stat">
          <div class="stat-label">Token 总量</div>
          <div class="stat-value">{{ formatInt(totals.totalTokens) }}</div>
          <div class="stat-hint">
            入 {{ formatInt(totals.promptTokens) }} · 出 {{ formatInt(totals.completionTokens) }}
          </div>
        </div>
        <div class="stat">
          <div class="stat-label">花费（美元）</div>
          <div class="stat-value">{{ formatUsd(totals.cost) }}</div>
          <div class="stat-hint">按模型单价累加</div>
        </div>
        <div class="stat">
          <div class="stat-label">失败 / 中断</div>
          <div class="stat-value">
            {{ formatInt(totals.failedRequests) }} / {{ formatInt(totals.abortedRequests) }}
          </div>
          <div class="stat-hint">状态 ≥ 400 计失败</div>
        </div>
      </div>

      <p v-if="totals.estimatedRequests" class="hint">
        其中 {{ formatInt(totals.estimatedRequests) }} 次 token 为估算值（上游没回 usage）。
      </p>

      <div class="card">
        <div class="card-head">
          <div>
            <div class="card-title">按日趋势</div>
            <div class="card-sub">{{ metricLabel }}峰值 {{ peakLabel }}</div>
          </div>
          <div class="tabs">
            <button
              v-for="item in METRICS"
              :key="item.key"
              type="button"
              :class="{ active: metric === item.key }"
              @click="metric = item.key"
            >
              {{ item.label }}
            </button>
          </div>
        </div>
        <MiniBarChart :points="series" :metric="metric" />
      </div>

      <div class="grid-3">
        <BucketTable title="按模型" :rows="byModel" />
        <BucketTable title="按 Provider" :rows="byProvider" />
        <BucketTable title="按上游 Key" :rows="byKey" />
      </div>

      <div class="card">
        <div class="card-head">
          <div>
            <div class="card-title">最近请求</div>
            <div class="card-sub">最近 50 条。model 是实际使用的模型，与请求名不同就说明发生了降级。</div>
          </div>
        </div>

        <div v-if="!recent.length" class="empty">还没有请求记录。</div>
        <div v-else class="table-wrap">
          <table class="table">
            <thead>
              <tr>
                <th>时间</th>
                <th>调用方</th>
                <th>模型</th>
                <th>状态</th>
                <th class="num">耗时</th>
                <th class="num">TTFT</th>
                <th class="num">Tokens</th>
                <th class="num">花费</th>
                <th>标记</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in recent" :key="row.id">
                <td class="num">
                  <div>{{ formatTime(row.ts) }}</div>
                  <div class="hint">{{ formatDay(row.ts) }}</div>
                </td>
                <td>{{ row.subject || '—' }}</td>
                <td>
                  <div class="mono">{{ row.modelActual || row.route || '—' }}</div>
                  <div v-if="row.route && row.route !== row.modelActual" class="hint">
                    请求 {{ row.route }}
                  </div>
                </td>
                <td>
                  <Badge :tone="statusTone(row.status)">{{ row.status }}</Badge>
                  <div class="row marks">
                    <span v-if="row.stream" class="chip">流式</span>
                    <span v-if="row.clientAborted" class="chip">客户端中断</span>
                  </div>
                </td>
                <td class="num">{{ formatDuration(row.latencyMs) }}</td>
                <td class="num">{{ row.ttftMs == null ? '—' : formatDuration(row.ttftMs) }}</td>
                <td class="num">
                  <div>{{ formatInt(row.totalTokens) }}</div>
                  <div class="hint">
                    入 {{ formatInt(row.promptTokens) }} / 出 {{ formatInt(row.completionTokens) }}
                  </div>
                </td>
                <td class="num">{{ formatUsd(row.cost) }}</td>
                <td>
                  <div class="row">
                    <Badge v-if="row.estimated" tone="warn">估算</Badge>
                    <Badge v-if="row.errorCode" tone="danger">{{ row.errorCode }}</Badge>
                    <Badge v-if="row.fallbackReason" tone="warn">降级 {{ row.fallbackReason }}</Badge>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </template>
  </div>
</template>

<style scoped>
.marks {
  margin-top: 4px;
  gap: 4px;
}
</style>
