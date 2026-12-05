// 本地联调用的假上游：模拟一个「OpenAI Chat Completions」中转站。零依赖，Node 18+ 即可。
// 用法：node tools/mock-upstream.mjs [port]      默认 9901，只监听 127.0.0.1
//
// 行为约定（smoke.ps1 依赖这些）：
//   Authorization: Bearer good-key            → 正常
//   其它任何 Key                                → 401 invalid_api_key
//   body.messages 为空数组                      → 400 empty_array（模拟「请求本身有问题」）
//   body.model 里带 '/'                         → 400 model_not_found（真实中转站不认 provider/model 前缀）
//   body.stream === true                       → text/event-stream，每 200ms 一块，共 6 块后 [DONE]
//   流式且某条 content 含 "abort"               → 发 3 块后直接断开连接（模拟上游中途挂掉）
//   GET /v1/models                             → 模型列表
import http from 'node:http';

const port = Number(process.argv[2] ?? 9901);
const GOOD_KEY = 'good-key';
const PIECES = ['你', '好', '，', '我是', '假上游', '。'];

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

function json(res, status, obj) {
  const s = JSON.stringify(obj);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(s) });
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
  if (req.headers.authorization !== `Bearer ${GOOD_KEY}`) {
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
        res.write('data: [DONE]\n\n');
        res.end();
        clearInterval(timer);
      }
    }, 200);
    req.on('close', () => clearInterval(timer));
    return;
  }

  json(res, 200, completion(model, '你好，我是假上游。'));
});

server.listen(port, '127.0.0.1', () => {
  console.log(`mock upstream: http://127.0.0.1:${port}/v1  (key: ${GOOD_KEY})`);
});
