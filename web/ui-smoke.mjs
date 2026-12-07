// 管理台冒烟：用 jsdom 真的把构建产物跑起来，逐页渲染，抓运行时错误。
// 只验证「页面能不能渲染出内容、有没有抛异常」，不验证像素。
// 用法：npm run ui-smoke（需要先 npm run build）
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)));
const staticDir = path.join(root, '..', 'src', 'main', 'resources', 'static', 'admin');
const PORT = 8899;

const FIXTURES = {
  '/': { name: 'carpet', version: '0.1.0-SNAPSHOT', ok: true, providers: 1, models: 4, endpoints: {} },
  '/api/admin/providers': [{ id: 'xf', name: '中转站', preset: null, baseUrl: 'https://relay.example/v1', protocol: 'openai-chat', extraHeaders: null, errorRemap: null, enabled: true, createdAt: 1, updatedAt: 1 }],
  '/api/admin/provider-keys': [{ id: 'pk_1', providerId: 'xf', name: 'main', hint: 'sk-****zP0Z', weight: 10, priority: 0, health: 'HEALTHY', failStreak: 0, disabledUntil: null, disabledReason: null, lastUsedAt: Date.now() }],
  '/api/admin/models': [{ id: 'xf/deepseek-flash', providerId: 'xf', modelId: 'deepseek-flash', displayName: 'DeepSeek Flash', contextWindow: 128000, maxOutput: 8192, supportsTools: true, supportsVision: false, supportsReasoning: false, inputPrice: 0.14, outputPrice: 0.28, cacheReadPrice: 0.014, available: true, source: 'manual', createdAt: 1, updatedAt: 1 }],
  '/api/admin/routing-groups': [{ id: 'daily', description: '日常主力', mode: 'order', requireTools: true, minContext: 32000, maxPriceRatio: 1.5, enabled: true, members: [{ modelId: 'xf/deepseek-flash', position: 0, enabled: true }] }],
  '/api/admin/gateway-keys': [{ id: 'gk_1', name: 'dsh-local', tokenHint: 'cp_****tkvP', enabled: true, allowedModels: null, dailyTokenLimit: null, dailyCostLimit: null, lastUsedAt: Date.now(), createdAt: 1 }],
  '/api/admin/usage/summary': {
    from: '2026-12-01T00:00:00Z', to: '2026-12-07T00:00:00Z', days: 7,
    totals: { requests: 27, promptTokens: 300, completionTokens: 200, totalTokens: 500, cost: 0.0000485, estimatedRequests: 1, failedRequests: 2, abortedRequests: 1 },
    byModel: [{ name: 'xf/deepseek-flash', hint: 'xf/deepseek-flash', requests: 20, totalTokens: 400, cost: 0.00004 }],
    byProvider: [{ name: 'xf', hint: 'xf', requests: 27, totalTokens: 500, cost: 0.0000485 }],
    byKey: [{ name: 'pk_1', hint: 'sk-****zP0Z', requests: 27, totalTokens: 500, cost: 0.0000485 }],
    series: [{ date: '2026-12-07', requests: 27, totalTokens: 500, cost: 0.0000485 }],
  },
  '/api/admin/usage/recent': [{
    id: 1, ts: Date.now(), traceId: 'abc123', subject: 'local', route: 'group/daily', modelActual: 'xf/deepseek-flash',
    providerId: 'xf', keyId: 'pk_1', keyHint: 'sk-****zP0Z', status: 200, stream: true, latencyMs: 826, ttftMs: 3,
    promptTokens: 35, completionTokens: 18, cachedTokens: 3, reasoningTokens: 0, totalTokens: 53, estimated: false,
    cost: 0.000025, fallbackReason: 'model_gone', errorCode: null, clientAborted: false,
  }],
  '/v1/models': { object: 'list', data: [{ id: 'xf/deepseek-flash', object: 'model' }] },
};

function serve(req, res) {
  const url = new URL(req.url, `http://127.0.0.1:${PORT}`);
  let p = decodeURIComponent(url.pathname);
  if (p.startsWith('/admin')) p = p.slice('/admin'.length) || '/';
  if (p === '/' || p === '') p = 'index.html';
  const file = path.join(staticDir, p);
  if (!file.startsWith(staticDir) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) {
    res.writeHead(404).end('not found');
    return;
  }
  const type = p.endsWith('.js') ? 'text/javascript' : p.endsWith('.css') ? 'text/css' : 'text/html';
  res.writeHead(200, { 'content-type': type + '; charset=utf-8' }).end(fs.readFileSync(file));
}

const server = http.createServer(serve);
await new Promise((r) => server.listen(PORT, '127.0.0.1', r));

const { JSDOM, VirtualConsole } = await import('jsdom');
const errors = [];
const virtualConsole = new VirtualConsole();
virtualConsole.on('jsdomError', (e) => errors.push('jsdomError: ' + (e.message || e)));
virtualConsole.on('error', (...a) => errors.push('console.error: ' + a.join(' ')));

const dom = new JSDOM('', {
  url: `http://127.0.0.1:${PORT}/admin/`,
  runScripts: 'dangerously',
  resources: 'usable',
  pretendToBeVisual: true,
  virtualConsole,
  beforeParse(window) {
    window.fetch = async (input) => {
      const u = typeof input === 'string' ? input : input.url;
      const key = new URL(u, `http://127.0.0.1:${PORT}`).pathname;
      const body = FIXTURES[key] ?? (key.startsWith('/api/') ? [] : {});
      const payload = JSON.stringify(body);
      return {
        ok: true, status: 200, url: u,
        headers: { get: () => 'application/json' },
        json: async () => JSON.parse(payload),
        text: async () => payload,
        body: null,
      };
    };
    window.addEventListener('error', (e) => errors.push('window.error: ' + (e.message || e.error)));
    window.addEventListener('unhandledrejection', (e) => errors.push('unhandledrejection: ' + e.reason));
  },
});

// 把构建出来的 index.html 直接灌给 jsdom（它会去上面那个本地服务器取 JS/CSS）
const html = fs.readFileSync(path.join(staticDir, 'index.html'), 'utf8');
dom.window.document.open();
dom.window.document.write(html);
dom.window.document.close();
await new Promise((r) => setTimeout(r, 1500));

const pages = [
  ['#/', '概览'],
  ['#/providers', '上游'],
  ['#/models', '模型'],
  ['#/groups', '路由组'],
  ['#/gateway-keys', '网关'],
  ['#/usage', '用量'],
  ['#/chat', '对话'],
];

let failed = 0;
const report = [];
for (const [hash, keyword] of pages) {
  errors.length = 0;
  dom.window.location.hash = hash;
  await new Promise((r) => setTimeout(r, 800));
  const text = dom.window.document.body.innerText || '';
  const appHtml = dom.window.document.getElementById('app')?.innerHTML || '';
  const rendered = appHtml.length > 200;
  const hasKeyword = text.includes(keyword);
  const ok = rendered && hasKeyword && errors.length === 0;
  if (!ok) failed++;
  report.push({ page: hash, keyword, ok, rendered, hasKeyword, chars: text.length, errors: [...errors] });
}

for (const r of report) {
  console.log(`[${r.ok ? 'PASS' : 'FAIL'}] ${r.page.padEnd(16)} 渲染=${r.rendered} 含「${r.keyword}」=${r.hasKeyword} 文本=${r.chars}字`);
  for (const e of r.errors) console.log('        ' + String(e).slice(0, 400));
}
console.log(`\n== ui-smoke: ${report.length - failed}/${report.length} 页渲染正常 ==`);
server.close();
process.exit(failed === 0 ? 0 : 1);
