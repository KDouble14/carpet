/** 展示层的小工具：金额、时间、健康的文案与颜色。页面里不重复写这些逻辑。 */

/* ---------- 数字与金额 ---------- */

export function formatInt(value) {
  const n = Number(value);
  if (!Number.isFinite(n)) return '—';
  return n.toLocaleString('zh-CN');
}

// 单次请求的花费常在分以下，两位小数会全变成 0.00，所以小额保留 6 位
function costDigits(value) {
  const n = Number(value);
  if (!Number.isFinite(n)) return '—';
  if (n === 0) return '0.00';
  return Math.abs(n) < 0.01 ? n.toFixed(6) : n.toFixed(2);
}

export function formatUsd(value) {
  const digits = costDigits(value);
  return digits === '—' ? digits : `$${digits}`;
}

// 每百万 token 的单价：够大就两位小数，小额保留三位有效数字，别显示成 0.00
export function formatPrice(value) {
  const n = Number(value);
  if (!Number.isFinite(n) || n === 0) return '0';
  if (n >= 1) return n.toFixed(2);
  return String(Number(n.toPrecision(3)));
}

/* ---------- 时间 ---------- */

export function formatDateTime(ts) {
  if (ts == null) return '—';
  const date = new Date(Number(ts));
  if (Number.isNaN(date.getTime())) return '—';
  return date.toLocaleString('zh-CN', { hour12: false });
}

export function formatTime(ts) {
  if (ts == null) return '—';
  const date = new Date(Number(ts));
  if (Number.isNaN(date.getTime())) return '—';
  return date.toLocaleTimeString('zh-CN', { hour12: false });
}

export function formatDay(ts) {
  if (ts == null) return '—';
  const date = new Date(Number(ts));
  if (Number.isNaN(date.getTime())) return '—';
  const month = String(date.getMonth() + 1).padStart(2, '0');
  const day = String(date.getDate()).padStart(2, '0');
  return `${month}-${day}`;
}

export function formatRelativeTime(ts) {
  if (ts == null) return '—';
  const value = Number(ts);
  if (!Number.isFinite(value)) return '—';
  const diff = Date.now() - value;
  if (diff < 0) return formatDateTime(value);

  const minutes = Math.floor(diff / 60000);
  if (minutes < 1) return '刚刚';
  if (minutes < 60) return `${minutes} 分钟前`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `${hours} 小时前`;
  const days = Math.floor(hours / 24);
  if (days < 30) return `${days} 天前`;
  return formatDateTime(value);
}

// 毫秒时长：超过 1 秒换成秒，读起来比 1234 ms 直观
export function formatDuration(ms) {
  const n = Number(ms);
  if (!Number.isFinite(n) || n < 0) return '—';
  return n >= 1000 ? `${(n / 1000).toFixed(2)} s` : `${Math.round(n)} ms`;
}

/* ---------- 表单里的数字转换 ---------- */

export function toNumberOrNull(value) {
  if (value === '' || value === null || value === undefined) return null;
  const n = Number(value);
  return Number.isFinite(n) ? n : null;
}

export function toIntOrNull(value) {
  const n = toNumberOrNull(value);
  return n === null ? null : Math.max(0, Math.round(n));
}

/* ---------- 状态文案 / 颜色 ---------- */

export function healthTone(health) {
  switch (health) {
    case 'HEALTHY':
      return 'ok';
    case 'DEGRADED':
      return 'warn';
    case 'HALF_OPEN':
      return 'info';
    case 'DISABLED':
      return 'muted';
    default:
      return 'muted';
  }
}

export function healthLabel(health) {
  switch (health) {
    case 'HEALTHY':
      return '健康';
    case 'DEGRADED':
      return '降级';
    case 'HALF_OPEN':
      return '半开';
    case 'DISABLED':
      return '禁用';
    default:
      return health || '未知';
  }
}

export function statusTone(status) {
  const s = Number(status);
  if (s >= 200 && s < 300) return 'ok';
  if (s >= 500) return 'danger';
  if (s >= 400) return 'warn';
  return 'muted';
}
