import { ref } from 'vue';

/**
 * 破坏性操作（删除 Provider / Key / 模型……）统一走这里：
 * confirmAction({...}) 返回 Promise<boolean>，对话框由 App 里的 <ConfirmHost> 渲染。
 */
export const confirmState = ref(null);

let resolver = null;

export function confirmAction({ title = '确认操作', message, danger = true } = {}) {
  // 上一个还没答完就当作「取消」，避免 Promise 永远悬着
  if (resolver) settle(false);
  return new Promise((resolve) => {
    resolver = resolve;
    confirmState.value = { title, message, danger };
  });
}

export function settle(ok) {
  const resolve = resolver;
  resolver = null;
  confirmState.value = null;
  if (resolve) resolve(ok);
}
