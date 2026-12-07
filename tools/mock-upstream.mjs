// 本地联调用的假上游：模拟一个「OpenAI Chat Completions」中转站。零依赖，Node 18+ 即可。
// 用法：node tools/mock-upstream.mjs [port]      默认 9901，只监听 127.0.0.1
//
// 行为约定（smoke.ps1 依赖这些）：
//   Key = good-key / good-key-2 … good-key-6     → 正常
//   Key = ratelimit-key                          → 429 rate_limit_exceeded（带 Retry-After）
//   Key = quota-key                              → 402 insufficient_quota
//   Key = server-key                             → 500 internal_error
//   Key = quota-once-key                         → 第一次 402，之后正常（验证 HALF_OPEN 探活恢复）
//   其它任何 Key                                  → 401 invalid_api_key
//   body.messages 为空数组                        → 400 empty_array（模拟「请求本身有问题」）
//   body.model 里带 '/'                           → 400 model_not_found（真实中转站不认 provider/model 前缀）
//   body.stream === true                         → text/event-stream，每 200ms 一块，共 6 块后 [DONE]
//   流式且某条 content 含 "abort"                 → 发 3 块后直接断开连接（模拟上游中途挂掉）
//   GET /v1/models                               → 模型列表
//
// ⚠️ 这个假上游要「刻薄」：越像真实中转站越好。P0 就是被「太好说话的假上游」掩盖了一个真 bug
// （网关没把 provider/modelId 改写成 modelId，真机 503，假上游却放行）。
import http from 'node:http';

const port = Number(process.argv[2] ?? 9901);
const PIECES = ['你', '好', '，', '我是', '假上游', '。'];

/** 这些 Key 一切正常（不同 provider 下各用一把，避免指纹去重冲突）。 */
const VALID = new Set(['good-key', 'good-key-2', 'good-key-3', 'good-key-4', 'good-key-5', 'good-key-6', 'good-key-7']);
/** 故障 Key：用来驱动网关的故障分类与健康状态机。 */
const FAULTS = new Map([
  ['ratelimit-key', 'ratelimit'],
  ['quota-key', 'quota'],
  ['server-key', 'server'],
  // 只在第一次请求上余额不足，之后正常：用来验证「冷却到期 → HALF_OPEN 探活 → 回到 HEALTHY」
  ['quota-once-key', 'quota-once'],
]);
const quotaOnceUsed = new Set();

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

function json(res, status, obj, extraHeaders = {}) {
  const s = JSON.stringify(obj);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(s), ...extraHeaders });
  res.end(s);
}

const errorBody = (message, code, param = null) => ({
  error: { message, type: 'invalid_request_error', param, code },
});

function chunk(model, delta, finish = null) {
  return {
    id: 'chatcmpl-mock',
    object: 'chat.completion.chunk',
    created: Math.floor(Date.now() / 1000),
    model,
    choices: [{ index: 0, delta, finish_reason: finish }],
  };
}

function completion(model, text) {
  return {
    id: 'chatcmpl-mock',
    object: 'chat.completion',
    created: Math.floor(Date.now() / 1000),
    model,
    system_fingerprint: 'fp_mock',
    choices: [{ index: 0, message: { role: 'assistant', content: text, refusal: null }, logprobs: null, finish_reason: 'stop' }],
    usage: { prompt_tokens: 7, completion_tokens: 9, total_tokens: 16 },
  };
}

const server = http.createServer(async (req, res) => {
  if (req.method === 'GET' && req.url === '/v1/models') {
    return json(res, 200, { object: 'list', data: [{ id: 'm1', object: 'model', created: 1700000000, owned_by: 'mock' }] });
  }
  if (req.method !== 'POST' || req.url !== '/v1/chat/completions') {
    return json(res, 404, errorBody(`Not found: ${req.url}`, null));
  }

  // ---------- 认证与故障注入（先于 body 解析：Key 不对就不该走到解析逻辑） ----------
  const key = (req.headers.authorization ?? '').replace(/^Bearer\s+/, '');
  switch (FAULTS.get(key)) {
    case 'ratelimit':
      return json(res, 429, errorBody('Rate limit reached for requests', 'rate_limit_exceeded'), { 'Retry-After': '1' });
    case 'quota':
      return json(res, 402, errorBody('You exceeded your current quota (余额不足)', 'insufficient_quota'));
    case 'quota-once':
      if (!quotaOnceUsed.has(key)) {
        quotaOnceUsed.add(key);
        return json(res, 402, errorBody('You exceeded your current quota (余额不足)', 'insufficient_quota'));
      }
      break;
    case 'server':
      return json(res, 500, errorBody('upstream internal error', 'internal_error'));
    default:
      break;
  }
  if (!VALID.has(key) && !FAULTS.has(key)) {
    return json(res, 401, errorBody('Incorrect API key provided', 'invalid_api_key'));
  }

  let body;
  try {
    body = JSON.parse((await readBody(req)) || '{}');
  } catch {
    return json(res, 400, errorBody('We could not parse the JSON body of your request.', 'invalid_json'));
  }
  if (!Array.isArray(body.messages) || body.messages.length === 0) {
    return json(res, 400, errorBody("[] is too short - 'messages'", 'empty_array', 'messages'));
  }
  // 像真实中转站一样严格：只认裸模型名。带 '/' 的说明网关没把 provider/modelId 改写成 modelId
  // （真机上这就是 503 "No available channel for model xf/deepseek-v4-pro"）。
  if (typeof body.model === 'string' && body.model.includes('/')) {
    return json(res, 400, errorBody(`unknown model: ${body.model}`, 'model_not_found', 'model'));
  }
  // 「这个模型在上游已经没了」：P2 用来验证 MODEL_GONE → 标记不可用 → 降级到下一个成员
  if (typeof body.model === 'string' && body.model.startsWith('gone')) {
    return json(res, 404, errorBody(`The model \`${body.model}\` does not exist`, 'model_not_found', 'model'));
  }

  const model = body.model ?? 'mock-model';
  const text = JSON.stringify(body.messages);

  if (body.stream) {
    res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache', Connection: 'keep-alive' });
    let i = 0;
    const timer = setInterval(() => {
      if (text.includes('abort') && i >= 3) {
        clearInterval(timer);
        // 模拟上游中途断开：发 RST 强制复位连接（而不是正常关闭）。正常关闭在客户端看来是干净的 EOF，
        // 纯字节透传的网关分不出「提前结束」和「正常结束」——只有连接被掐断才会抛 I/O 异常。
        if (typeof req.socket.resetAndDestroy === 'function') req.socket.resetAndDestroy();
        else req.socket.destroy();
        return;
      }
      if (i < PIECES.length) {
        res.write(`data: ${JSON.stringify(chunk(model, { content: PIECES[i++] }))}\n\n`);
      } else {
        res.write(`data: ${JSON.stringify(chunk(model, {}, 'stop'))}\n\n`);
        // 像 OpenAI 一样：只有客户端要了 include_usage，才有这个纯元数据的最后一帧
        if (body.stream_options?.include_usage) {
          const promptTokens = 11;
          const completionTokens = 7;
          res.write(`data: ${JSON.stringify({
            id: 'chatcmpl-mock', object: 'chat.completion.chunk', created: Math.floor(Date.now() / 1000),
            model, choices: [],
            usage: {
              prompt_tokens: promptTokens, completion_tokens: completionTokens,
              total_tokens: promptTokens + completionTokens,
              prompt_tokens_details: { cached_tokens: 3 },
              completion_tokens_details: { reasoning_tokens: 0 },
            },
          })}\n\n`);
        }
        res.write('data: [DONE]\n\n');
        res.end();
        clearInterval(timer);
      }
    }, 200);
    req.on('close', () => clearInterval(timer));
    return;
  }

  // 「这个上游不返 usage」：P3 验证估算兜底（estimated=true）
  const payload = completion(model, '你好，我是假上游。');
  if (body.model === 'no-usage') delete payload.usage;
  json(res, 200, payload);
});

server.listen(port, '127.0.0.1', () => {
  console.log(`mock upstream: http://127.0.0.1:${port}/v1  (keys: good-key, good-key-2..6; faults: ratelimit-key/quota-key/server-key)`);
});
