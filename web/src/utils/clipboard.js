/**
 * 复制到剪贴板。
 * Clipboard API 只在安全上下文（localhost / https）可用；carpet 也能在局域网 http 下打开，
 * 所以留一条 textarea + execCommand 的兜底路径。
 */
export async function copyText(text) {
  if (!text) return false;

  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    // 继续走兜底
  }

  try {
    const area = document.createElement('textarea');
    area.value = text;
    area.setAttribute('readonly', '');
    area.style.position = 'fixed';
    area.style.top = '-1000px';
    area.style.opacity = '0';
    document.body.appendChild(area);
    area.select();
    const ok = document.execCommand('copy');
    document.body.removeChild(area);
    return ok;
  } catch {
    return false;
  }
}
