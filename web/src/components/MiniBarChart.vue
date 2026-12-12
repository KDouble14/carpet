<script setup>
import { computed, ref } from 'vue';
import { formatInt, formatUsd } from '../utils/format.js';

// 纯 CSS 柱状图：不引图表库，够看清每天的量级就够了。
// 数值用自绘 tooltip 即时显示——原生 title 要悬停一秒多才出来，样式也不受控，等于没有。
const props = defineProps({
  points: { type: Array, default: () => [] }, // [{ date, requests, totalTokens, cost }]
  metric: { type: String, default: 'requests' }, // requests | totalTokens | cost
});

const hovered = ref(null);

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
      requests: Number(point.requests) || 0,
      totalTokens: Number(point.totalTokens) || 0,
      cost: Number(point.cost) || 0,
    };
  }),
);

// 天多的时候只标首尾和等间隔日期，避免横轴挤成一片
const labelStep = computed(() => Math.max(1, Math.ceil(bars.value.length / 8)));

const hoveredBar = computed(() => bars.value.find((bar) => bar.date === hovered.value) || null);
</script>

<template>
  <div v-if="!bars.length" class="empty">这个区间还没有请求</div>
  <div v-else class="bar-chart">
    <div class="bar-track">
      <div
        v-for="(bar, index) in bars"
        :key="bar.date"
        class="bar-col"
        :class="{ 'is-hover': hovered === bar.date, 'is-first': index === 0, 'is-last': index === bars.length - 1 }"
        @mouseenter="hovered = bar.date"
        @mouseleave="hovered = null"
        @focus="hovered = bar.date"
        @blur="hovered = null"
        tabindex="0"
        role="img"
        :aria-label="`${bar.date} 请求 ${bar.requests} 次，${bar.totalTokens} tokens，${formatUsd(bar.cost)} 美元`"
      >
        <div class="bar" :class="{ 'bar-empty': bar.value === 0 }" :style="bar.value > 0 ? { height: `${bar.height}%` } : null" />

        <!-- 自绘 tooltip：跟随当前列，首尾列贴边不越界 -->
        <div v-if="hovered === bar.date" class="tip" role="tooltip">
          <div class="tip-date">{{ bar.date }}</div>
          <div class="tip-row">
            <span class="tip-key">请求</span>
            <span class="tip-val">{{ formatInt(bar.requests) }}</span>
          </div>
          <div class="tip-row">
            <span class="tip-key">token</span>
            <span class="tip-val">{{ formatInt(bar.totalTokens) }}</span>
          </div>
          <div class="tip-row">
            <span class="tip-key">花费</span>
            <span class="tip-val">{{ formatUsd(bar.cost) }}</span>
          </div>
        </div>
      </div>
    </div>

    <div class="bar-axis">
      <span
        v-for="(bar, index) in bars"
        :key="bar.date"
        class="bar-label"
        :class="{
          'label-hidden': bars.length > 10 && index % labelStep !== 0 && index !== bars.length - 1,
          'label-active': hovered === bar.date,
        }"
      >
        {{ bar.short }}
      </span>
    </div>

    <!-- 读出条：鼠标不在图上时显示区间合计，免得信息只有悬停才看得到 -->
    <div class="readout">
      <template v-if="hoveredBar">
        <strong>{{ hoveredBar.date }}</strong>
        <span>请求 {{ formatInt(hoveredBar.requests) }}</span>
        <span>token {{ formatInt(hoveredBar.totalTokens) }}</span>
        <span>花费 {{ formatUsd(hoveredBar.cost) }}</span>
      </template>
      <template v-else>
        <span class="readout-hint">鼠标移到柱子上看当天明细</span>
      </template>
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
  /* tooltip 要能画到柱子上方，别被裁掉 */
  overflow: visible;
}

.bar-col {
  position: relative;
  flex: 1 1 0;
  height: 100%;
  display: flex;
  align-items: flex-end;
  min-width: 2px;
  outline: none;
  cursor: default;
}

.bar-col.is-hover .bar:not(.bar-empty) {
  background: #1d4ed8;
}

.bar {
  width: 100%;
  background: var(--cp-primary);
  border-radius: 4px 4px 0 0;
  transition: background 120ms ease;
}

.bar-empty {
  background: #e8edf6;
  height: 2px;
}

.tip {
  position: absolute;
  bottom: calc(100% + 8px);
  left: 50%;
  transform: translateX(-50%);
  z-index: 5;
  min-width: 132px;
  padding: 8px 10px;
  border-radius: 10px;
  background: #1f2a37;
  color: #fff;
  font-size: 12px;
  line-height: 1.5;
  box-shadow: 0 6px 20px rgb(15 24 40 / 22%);
  pointer-events: none;
}

/* 首尾列贴边：避免 tooltip 超出卡片 */
.bar-col.is-first .tip {
  left: 0;
  transform: none;
}

.bar-col.is-last .tip {
  left: auto;
  right: 0;
  transform: none;
}

.tip-date {
  font-weight: 600;
  margin-bottom: 2px;
  color: #e5e9f2;
}

.tip-row {
  display: flex;
  justify-content: space-between;
  gap: 12px;
}

.tip-key {
  color: #9aa4b2;
}

.tip-val {
  font-variant-numeric: tabular-nums;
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

.label-active {
  color: var(--cp-primary);
  font-weight: 600;
}

.readout {
  display: flex;
  align-items: center;
  gap: 12px;
  min-height: 20px;
  font-size: 12px;
  color: var(--cp-text-2);
  font-variant-numeric: tabular-nums;
}

.readout strong {
  color: var(--cp-text);
}

.readout-hint {
  color: var(--cp-text-3);
}
</style>
