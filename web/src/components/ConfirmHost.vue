<script setup>
import AppModal from './AppModal.vue';
import { confirmState, settle } from '../composables/confirm.js';
</script>

<template>
  <AppModal v-if="confirmState" :title="confirmState.title" width="400px" @close="settle(false)">
    <p class="confirm-text">{{ confirmState.message }}</p>
    <template #footer>
      <button class="btn" type="button" @click="settle(false)">取消</button>
      <button
        class="btn"
        :class="confirmState.danger ? 'btn-danger' : 'btn-primary'"
        type="button"
        @click="settle(true)"
      >
        确定
      </button>
    </template>
  </AppModal>
</template>
