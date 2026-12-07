<script setup>
import { onBeforeUnmount, onMounted } from 'vue';

defineProps({
  title: { type: String, default: '' },
  width: { type: String, default: '560px' },
});

const emit = defineEmits(['close']);

// ESC 关闭：窗口级的监听在组件卸载时一定要摘掉，否则会泄漏
function onKeydown(event) {
  if (event.key === 'Escape') emit('close');
}

onMounted(() => window.addEventListener('keydown', onKeydown));
onBeforeUnmount(() => window.removeEventListener('keydown', onKeydown));
</script>

<template>
  <Teleport to="body">
    <div class="modal-mask" @click.self="emit('close')">
      <div class="modal" :style="{ width }" role="dialog" aria-modal="true" :aria-label="title">
        <header class="modal-head">
          <h2>{{ title }}</h2>
          <button class="icon-btn" type="button" aria-label="关闭" @click="emit('close')">×</button>
        </header>
        <div class="modal-body">
          <slot />
        </div>
        <footer v-if="$slots.footer" class="modal-foot">
          <slot name="footer" />
        </footer>
      </div>
    </div>
  </Teleport>
</template>
