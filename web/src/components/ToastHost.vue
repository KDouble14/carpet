<script setup>
import { dismissToast, toasts } from '../composables/toast.js';
</script>

<template>
  <Teleport to="body">
    <div class="toast-host" aria-live="polite">
      <div
        v-for="item in toasts"
        :key="item.id"
        class="toast"
        :class="`toast-${item.type}`"
        role="status"
        @click="dismissToast(item.id)"
      >
        {{ item.message }}
      </div>
    </div>
  </Teleport>
</template>
