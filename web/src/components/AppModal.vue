<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue';

defineProps({
  title: { type: String, default: '' },
  width: { type: String, default: '560px' },
});

const emit = defineEmits(['close']);

// ESC 关闭：窗口级的监听在组件卸载时一定要摘掉，否则会泄漏
function onKeydown(event) {
  if (event.key === 'Escape') emit('close');
}

// 修「拖选文本滑出弹窗会误关」：mousedown 在遮罩上才算点外面。
// 只在遮罩上按下、又在遮罩上松开才关——从弹窗里拖出去选文本不会误触。
const downOnMask = ref(false);
function onMaskMousedown(event) {
  downOnMask.value = event.target === event.currentTarget;
}
function onMaskMouseup(event) {
  if (downOnMask.value && event.target === event.currentTarget) emit('close');
  downOnMask.value = false;
}

onMounted(() => window.addEventListener('keydown', onKeydown));
onBeforeUnmount(() => window.removeEventListener('keydown', onKeydown));
</script>

<template>
  <Teleport to="body">
    <div
      class="modal-mask"
      @mousedown="onMaskMousedown"
      @mouseup="onMaskMouseup"
    >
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
