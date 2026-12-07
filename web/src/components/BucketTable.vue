<script setup>
import { formatInt, formatUsd } from '../utils/format.js';

// 用量页的「按模型 / 按 Provider / 按上游 Key」共用一张聚合表
defineProps({
  title: { type: String, required: true },
  rows: { type: Array, default: () => [] }, // [{ name, hint, requests, totalTokens, cost }]
});
</script>

<template>
  <div class="card">
    <div class="card-head">
      <div>
        <div class="card-title">{{ title }}</div>
        <div class="card-sub">按花费倒序</div>
      </div>
    </div>

    <div v-if="!rows.length" class="empty">这个区间没有请求</div>
    <div v-else class="table-wrap">
      <table class="table">
        <thead>
          <tr>
            <th>名称</th>
            <th class="num">请求</th>
            <th class="num">Token</th>
            <th class="num">花费</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, index) in rows" :key="index">
            <td>
              <div>{{ row.name || '未记录' }}</div>
              <div v-if="row.hint && row.hint !== row.name" class="hint mono">{{ row.hint }}</div>
            </td>
            <td class="num">{{ formatInt(row.requests) }}</td>
            <td class="num">{{ formatInt(row.totalTokens) }}</td>
            <td class="num">{{ formatUsd(row.cost) }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>
