/**
 * 所有 HTTP 调用都收在这里：页面只拿数据，不碰 fetch / SSE 细节。
 *
 * 接口全部同源（管理台和后端是同一个 Spring Boot），所以路径一律写相对路径，不设 baseURL。
 * 非 2xx 时后端返回 {"error":{"message":"...","type":"...","code":"..."}}，由 toApiError 统一抽成 ApiError。
 */

const JSON_HEADERS = { 'Content-Type': 'application/json' };

// 概览页要 GET /（服务信息）。开发时 "/" 被 Vite 自己占着，走 vite.config.js 里的代理别名；
// 生产构建里直接请求根路径，由后端的 StatusController 处理。
const STATUS_PATH = import.meta.env.DEV ? '/__carpet/status' : '/';

export class ApiError extends Error {
  constructor(message, { status = 0, code = '', type = '' } = {}) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.type = type;
  }
}

// 把任意失败响应翻译成一条人能看懂的错误，优先级：标准错误体 > 纯文本 > HTTP 状态码
async function toApiError(res) {
  const fallback = `请求失败（HTTP ${res.status}）`;
  let text = '';
  try {
    text = await res.text();
  } catch {
    return new ApiError(fallback, { status: res.status });
  }
  if (!text) return new ApiError(fallback, { status: res.status });

  try {
    const body = JSON.parse(text);
    const error = body?.error;
    if (error && typeof error === 'object') {
      return new ApiError(error.message || fallback, {
        status: res.status,
        code: error.code,
        type: error.type,
      });
    }
    if (typeof body?.message === 'string' && body.message) {
      return new ApiError(body.message, { status: res.status });
    }
  } catch {
    // 不是 JSON，下面当纯文本处理
  }
  return new ApiError(text.slice(0, 300), { status: res.status });
}

async function request(path, { method = 'GET', body, signal } = {}) {
  const res = await fetch(path, {
    method,
    headers: body === undefined ? undefined : JSON_HEADERS,
    body: body === undefined ? undefined : JSON.stringify(body),
    signal,
    cache: 'no-store',
  });

  if (!res.ok) throw await toApiError(res);
  if (res.status === 204) return null;

  const text = await res.text();
  if (!text) return null;
  try {
    return JSON.parse(text);
  } catch {
    // 典型的代理配错：请求落到前端 dev server 上，返回了 index.html
    throw new ApiError('服务端返回的不是 JSON，检查代理是否指向 carpet（127.0.0.1:8787）', {
      status: res.status,
    });
  }
}

export const getStatus = () => request(STATUS_PATH);

/* ---------- Providers（上游 / 中转站） ---------- */

export const listProviders = () => request('/api/admin/providers');

export const createProvider = (body) => request('/api/admin/providers', { method: 'POST', body });

export const updateProvider = (id, body) =>
  request(`/api/admin/providers/${encodeURIComponent(id)}`, { method: 'PUT', body });

export const deleteProvider = (id) =>
  request(`/api/admin/providers/${encodeURIComponent(id)}`, { method: 'DELETE' });

/* ---------- Provider Keys（上游 Key，明文只进不出） ---------- */

export const listProviderKeys = (providerId) =>
  request(`/api/admin/provider-keys${providerId ? `?providerId=${encodeURIComponent(providerId)}` : ''}`);

export const createProviderKey = (body) =>
  request('/api/admin/provider-keys', { method: 'POST', body });

// 传 { health: 'HEALTHY' } 就是手动恢复正常；传 { secret } 是轮换明文
export const updateProviderKey = (id, body) =>
  request(`/api/admin/provider-keys/${encodeURIComponent(id)}`, { method: 'PUT', body });

export const deleteProviderKey = (id) =>
  request(`/api/admin/provider-keys/${encodeURIComponent(id)}`, { method: 'DELETE' });

/** 立刻去中转站刷这把 Key 的额度（billing 接口）。 */
export const refreshProviderKeyQuota = (id) =>
  request(`/api/admin/provider-keys/${encodeURIComponent(id)}/refresh-quota`, { method: 'POST' });

/* ---------- Models（模型、能力位、单价） ---------- */

export const listModels = (providerId) =>
  request(`/api/admin/models${providerId ? `?providerId=${encodeURIComponent(providerId)}` : ''}`);

/** 去上游中转站拉「能用什么模型」（GET {base_url}/models）。 */
export const fetchRemoteModels = (providerId) =>
  request(`/api/admin/models/remote?providerId=${encodeURIComponent(providerId)}`);

export const createModel = (body) => request('/api/admin/models', { method: 'POST', body });

// 模型 id 形如 "xf/deepseek-flash"（provider/modelId），自带一个斜杠。
// encodeURIComponent 会把 / 变成 %2F，Tomcat 直接拒绝（400）——所以**不编码**，
// 让后端的 @{PutMapping("/{providerId}/{modelId}")} 两段路由去接。
export const updateModel = (id, body) =>
  request(`/api/admin/models/${id}`, { method: 'PUT', body });

export const deleteModel = (id) =>
  request(`/api/admin/models/${id}`, { method: 'DELETE' });

/* ---------- Routing Groups（路由组 / 跨模型降级） ---------- */

export const listGroups = () => request('/api/admin/routing-groups');

export const createGroup = (body) => request('/api/admin/routing-groups', { method: 'POST', body });

export const updateGroup = (id, body) =>
  request(`/api/admin/routing-groups/${encodeURIComponent(id)}`, { method: 'PUT', body });

export const deleteGroup = (id) =>
  request(`/api/admin/routing-groups/${encodeURIComponent(id)}`, { method: 'DELETE' });

/* ---------- Gateway Keys（发给客户端的 cp_ 密钥） ---------- */

export const listGatewayKeys = () => request('/api/admin/gateway-keys');

/** 「眼睛」按钮：拿一把 Key 的完整明文（后端解密，loopback-only）。 */
export const revealGatewayKey = (id) =>
  request(`/api/admin/gateway-keys/${encodeURIComponent(id)}/token`);

export const createGatewayKey = (body) =>
  request('/api/admin/gateway-keys', { method: 'POST', body });

export const updateGatewayKey = (id, body) =>
  request(`/api/admin/gateway-keys/${encodeURIComponent(id)}`, { method: 'PUT', body });

export const deleteGatewayKey = (id) =>
  request(`/api/admin/gateway-keys/${encodeURIComponent(id)}`, { method: 'DELETE' });

/* ---------- Usage（用量与成本） ---------- */

export const getUsageSummary = (days) =>
  request(`/api/admin/usage/summary?days=${encodeURIComponent(days)}`);

export const listRecentUsage = (limit = 50) =>
  request(`/api/admin/usage/recent?limit=${encodeURIComponent(limit)}`);

/* ---------- Activity（此刻的流向：在途请求 + 最近结束） ---------- */

// 全在内存里，读一次是微秒级；管理台 0.8 秒轮询一次足够，别更密
export const getActivity = (limit = 20) =>
  request(`/api/admin/activity?limit=${encodeURIComponent(limit)}`);

/* ---------- Chat（自测对话，走 OpenAI 兼容接口） ---------- */

export const listChatModels = async () => {
  const body = await request('/v1/models');
  return Array.isArray(body?.data) ? body.data : [];
};

const SSE_DONE = Symbol('sse-done');

/**
 * 解析一行 SSE。只认 "data:" 开头的行（event:、注释、空行都跳过），
 * 返回 { content, reasoning } / SSE_DONE / null；上游把错误塞进流里时抛 ApiError。
 */
function parseDataLine(line) {
  if (!line.startsWith('data:')) return null;
  const payload = line.slice(5).trim();
  if (!payload) return null;
  if (payload === '[DONE]') return SSE_DONE;

  let chunk;
  try {
    chunk = JSON.parse(payload);
  } catch {
    // 半截 JSON 不猜，直接丢掉；后续块会把内容补齐
    return null;
  }

  if (chunk?.error) {
    throw new ApiError(chunk.error.message || '上游返回错误', {
      code: chunk.error.code,
      type: chunk.error.type,
    });
  }

  const delta = chunk?.choices?.[0]?.delta;
  if (!delta) return null;
  return {
    content: typeof delta.content === 'string' ? delta.content : '',
    // 推理模型先吐 reasoning_content，界面单独折叠展示，主气泡只放正文
    reasoning: typeof delta.reasoning_content === 'string' ? delta.reasoning_content : '',
  };
}

/**
 * 流式对话：自己读 ReadableStream，每收到一块就回调一次，页面据此逐字更新 DOM。
 * 返回 { fallback, fallbackReason }（来自 X-Fallback 响应头）。
 */
export async function streamChat({ model, messages, signal, onDelta, onReasoning }) {
  const res = await fetch('/v1/chat/completions', {
    method: 'POST',
    headers: JSON_HEADERS,
    body: JSON.stringify({ model, messages, stream: true }),
    signal,
  });

  if (!res.ok) throw await toApiError(res);
  if (!res.body) throw new ApiError('当前浏览器不支持流式读取（response.body 为空）');

  const fallback = res.headers.get('X-Fallback') || '';
  const fallbackReason = res.headers.get('X-Fallback-Reason') || '';

  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let finished = false;

  try {
    while (!finished) {
      const { value, done } = await reader.read();
      if (done) break;

      // stream: true —— 多字节字符被切在块边界上时不会变成乱码
      buffer += decoder.decode(value, { stream: true });

      let newline;
      while (!finished && (newline = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, newline).replace(/\r$/, '');
        buffer = buffer.slice(newline + 1);

        const parsed = parseDataLine(line);
        if (parsed === SSE_DONE) {
          finished = true;
          break;
        }
        if (!parsed) continue;
        if (parsed.content) onDelta(parsed.content);
        if (parsed.reasoning && onReasoning) onReasoning(parsed.reasoning);
      }
    }

    // 流结束时最后一行可能没有换行符，补处理一次
    if (!finished && buffer) {
      const parsed = parseDataLine(buffer.replace(/\r$/, ''));
      if (parsed && parsed !== SSE_DONE) {
        if (parsed.content) onDelta(parsed.content);
        if (parsed.reasoning && onReasoning) onReasoning(parsed.reasoning);
      }
    }
  } finally {
    // 正常读完或中途 abort 都取消底层流，避免连接悬着
    reader.cancel().catch(() => {});
  }

  return { fallback, fallbackReason };
}
