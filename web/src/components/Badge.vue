<script setup>
// 通用小徽章：tone 决定配色（ok / warn / danger / info / muted），文案由插槽给
defineProps({
  tone: { type: String, default: 'muted' },
});
</script>

<template>
  <span class="badge" :class="`badge-${tone}`"><slot /></span>
</template>
