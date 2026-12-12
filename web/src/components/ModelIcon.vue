<script setup>
import { computed } from 'vue';

/**
 * 模型图标：不引外部图片、不画别人的商标，只用「品牌色圆角方块 + 字母」表示模型家族。
 *
 * 家族按 modelId 的末段判断（xf/deepseek-v4-pro → deepseek-v4-pro → DeepSeek），
 * 因为前缀是 Provider，末段才是真正的模型名。
 */
const props = defineProps({
  modelId: { type: String, default: '' },
  size: { type: Number, default: 20 },
  // 置灰：用于不可用的模型、或表格里的弱化展示
  muted: { type: Boolean, default: false },
});

// 顺序有意义：从上往下第一个命中的赢
const FAMILIES = [
  { pattern: /^deepseek/i, bg: '#4D6BFE', label: 'DS' },
  { pattern: /^(chatglm|glm)/i, bg: '#3B5BFF', label: 'GLM' },
  { pattern: /^grok/i, bg: '#111827', label: 'GK' },
  { pattern: /^mimo/i, bg: '#F97316', label: 'Mi' },
  { pattern: /^qwen/i, bg: '#7C3AED', label: 'QW' },
  { pattern: /^claude/i, bg: '#D97757', label: 'C' },
  { pattern: /^(gpt|o[13])/i, bg: '#10A37F', label: 'AI' },
  { pattern: /^gemini/i, bg: '#4285F4', label: 'GM' },
];

const FALLBACK_BG = '#64748B';
// 内部一律按 32 的视口画，外层只改 size，任何尺寸下比例都一致
const VIEW = 32;

const glyph = computed(() => {
  const raw = String(props.modelId || '').trim();
  const segment = raw.split('/').filter(Boolean).pop() || raw;
  const hit = FAMILIES.find((family) => family.pattern.test(segment));
  const label = hit ? hit.label : segment ? segment.charAt(0).toUpperCase() : '?';
  // 字母越多字号越小：3 个字母按 0.3 算，粗体平均字宽约 0.62em，
  // 3 × 0.62 × 0.3 × 32 ≈ 17.8，稳稳落在 32 的方块里（方块留了 8 的圆角，实际可用约 22）
  const ratio = label.length >= 3 ? 0.3 : label.length === 2 ? 0.42 : 0.56;

  return {
    label,
    bg: props.muted ? '#94A3B8' : hit ? hit.bg : FALLBACK_BG,
    fontSize: VIEW * ratio,
  };
});
</script>

<template>
  <svg
    class="model-icon"
    :class="{ 'is-muted': muted }"
    :width="size"
    :height="size"
    :viewBox="`0 0 ${VIEW} ${VIEW}`"
    role="img"
    :aria-label="modelId || '模型'"
  >
    <rect :width="VIEW" :height="VIEW" rx="8" :fill="glyph.bg" />
    <!-- 字母直接贴着写，别留换行：SVG 里的多余空白会影响 text-anchor 的居中 -->
    <text
      class="model-icon-text"
      x="16"
      y="16"
      text-anchor="middle"
      dominant-baseline="central"
      :font-size="glyph.fontSize"
    >{{ glyph.label }}</text>
  </svg>
</template>

<style scoped>
.model-icon {
  display: block;
  flex: none;
}

/* 降饱和：灰底 + 整体压淡，一眼能看出「这个不能用」 */
.model-icon.is-muted {
  opacity: 0.55;
}

.model-icon-text {
  fill: #fff;
  font-family: var(--cp-font);
  font-weight: 700;
  letter-spacing: 0;
  user-select: none;
}
</style>
