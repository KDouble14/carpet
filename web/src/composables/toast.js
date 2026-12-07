import { ref } from 'vue';

/**
 * 极简 toast：模块级单例，任何页面 import 后直接 toast('...')。
 * 成功提示 2.8 秒，错误多留一会儿（5 秒），够看清后端返回的原因。
 */
export const toasts = ref([]);

let seq = 0;

export function toast(message, type = 'success') {
  const id = ++seq;
  toasts.value.push({ id, message, type });
  window.setTimeout(() => dismissToast(id), type === 'error' ? 5000 : 2800);
  return id;
}

export function dismissToast(id) {
  toasts.value = toasts.value.filter((item) => item.id !== id);
}

export function toastError(error, fallback = '操作失败') {
  toast(error?.message || fallback, 'error');
}
