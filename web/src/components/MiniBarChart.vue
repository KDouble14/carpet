<script setup>
import { computed } from 'vue';
import { formatInt, formatUsd } from '../utils/format.js';

// 纯 CSS 柱状图：不引图表库，够看清每天的量级就够了
const props = defineProps({
  points: { type: Array, default: () => [] }, // [{ date, requests, totalTokens, cost }]
  metric: { type: String, default: 'requests' }, // requests | totalTokens | cost
});

const max = computed(() =>
  Math.max(1, ...props.points.map((point) => Number(point[props.metric]) || 0)),
);

const bars = computed(() =>
  props.points.map((point) => {
    const value = Number(point[props.metric]) || 0;
    return {
      date: point.date,
      short: point.date.slice(5), // 2026-12-07 → 12-07
      value,
      height: value > 0 ? Math.max(4, Math.round((value / max.value) * 100)) : 0,
      title: `${point.date} · 请求 ${formatInt(point.requests)} · token ${formatInt(point.totalTokens)} · 花费 ${formatUsd(point.cost)}`,
    };
  }),
);

// 天多的时候只标首尾和等间隔日期，避免横轴挤成一片
const labelStep = computed(() => Math.max(1, Math.ceil(bars.value.length / 8)));
</script>

<template>
  <div v-if="!bars.length" class="empty">这个区间还没有请求</div>
  <div v-else class="bar-chart">
    <div class="bar-track">
      <div v-for="bar in bars" :key="bar.date" class="bar-col" :title="bar.title">
        <div class="bar" :class="{ 'bar-empty': bar.value === 0 }" :style="bar.value > 0 ? { height: `${bar.height}%` } : null" />
      </div>
    </div>
    <div class="bar-axis">
      <span
        v-for="(bar, index) in bars"
        :key="bar.date"
        class="bar-label"
        :class="{ 'label-hidden': bars.length > 10 && index % labelStep !== 0 && index !== bars.length - 1 }"
      >
        {{ bar.short }}
      </span>
    </div>
  </div>
</template>

<style scoped>
.bar-chart {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.bar-track {
  display: flex;
  align-items: flex-end;
  gap: 4px;
  height: 150px;
  padding-top: 6px;
  border-bottom: 1px solid var(--cp-border);
}

.bar-col {
  flex: 1 1 0;
  height: 100%;
  display: flex;
  align-items: flex-end;
  min-width: 2px;
}

.bar {
  width: 100%;
  background: var(--cp-primary);
  border-radius: 4px 4px 0 0;
}

.bar-empty {
  background: #e8edf6;
  height: 2px;
}

.bar-axis {
  display: flex;
  gap: 4px;
}

.bar-label {
  flex: 1 1 0;
  text-align: center;
  font-size: 11px;
  color: var(--cp-text-3);
  white-space: nowrap;
  overflow: hidden;
}

.label-hidden {
  visibility: hidden;
}
</style>
