<script setup>
// 受控开关：配合 v-model 使用（modelValue / update:modelValue）
defineProps({
  modelValue: { type: Boolean, default: false },
  disabled: { type: Boolean, default: false },
  label: { type: String, default: '' },
});

const emit = defineEmits(['update:modelValue']);
</script>

<template>
  <button
    class="switch"
    :class="{ 'is-on': modelValue }"
    type="button"
    role="switch"
    :aria-checked="modelValue"
    :aria-label="label || '开关'"
    :disabled="disabled"
    @click="emit('update:modelValue', !modelValue)"
  >
    <span class="switch-dot" />
  </button>
</template>
