<script setup>
import { computed, onMounted, ref } from 'vue';
import { toast } from '../composables/toast.js';
import { getStatus, listModels } from '../api.js';
import { copyText } from '../utils/clipboard.js';

const status = ref(null);
const models = ref([]);
const selectedModel = ref('');
const loading = ref(true);

const baseUrl = computed(() => `${window.location.origin.replace(/\/$/, '')}/v1`);
const origin = computed(() => window.location.origin.replace(/\/$/, ''));

const availableModels = computed(() => (models.value || []).filter((m) => m.available));
const modelId = computed(() => selectedModel.value || availableModels.value[0]?.id || 'xf/model');

async function load() {
  loading.value = true;
  try {
    const [s, m] = await Promise.all([getStatus(), listModels()]);
    status.value = s;
    models.value = m || [];
    if (!selectedModel.value && availableModels.value.length) {
      selectedModel.value = availableModels.value[0].id;
    }
  } finally {
    loading.value = false;
  }
}

onMounted(load);

async function copy(text, what) {
  try {
    await copyText(text);
    toast(`已复制${what || ''}`);
  } catch {
    toast('复制失败，请手动选中复制', 'error');
  }
}

/* ---------- 通用 OpenAI 兼容（DSH、各种 SDK） ---------- */
const curlSnippet = computed(() => `curl ${baseUrl.value}/chat/completions \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${modelId.value}",
    "messages": [{"role": "user", "content": "你好"}]
  }'`);

const pythonSnippet = computed(() => `from openai import OpenAI

client = OpenAI(
    base_url="${baseUrl.value}",
    api_key="不需要"        # 本机直连；局域网填 cp_ 开头的网关 Key
)
resp = client.chat.completions.create(
    model="${modelId.value}",
    messages=[{"role": "user", "content": "你好"}],
)
print(resp.choices[0].message.content)`);

const jsSnippet = computed(() => `import OpenAI from "openai";

const client = new OpenAI({
  baseURL: "${baseUrl.value}",
  apiKey: "不需要"        // 本机直连；局域网填 cp_ 开头的网关 Key
});
const resp = await client.chat.completions.create({
  model: "${modelId.value}",
  messages: [{ role: "user", content: "你好" }],
});
console.log(resp.choices[0].message.content);`);

/* ---------- Codex ---------- */
const codexSnippet = computed(() => `# ~/.codex/config.toml
model = "${modelId.value}"
model_provider = "carpet"

[model_providers.carpet]
name = "carpet"
base_url = "${baseUrl.value}"
wire_api = "responses"
# 本机调用不需要 Key。给局域网的人用时，加一行：
# env_key = "CARPET_API_KEY"   # 然后在系统环境变量里设 CARPET_API_KEY=cp_xxx`);

/* ---------- Claude Code ---------- */
const claudePwshSnippet = computed(() => `# PowerShell（写进 $PROFILE 或会话里设一次）
$env:ANTHROPIC_BASE_URL = "${origin.value}"
$env:ANTHROPIC_MODEL = "${modelId.value}"
# 本机调用不需要 Key；给局域网的人用时再加：
# $env:ANTHROPIC_API_KEY = "cp_xxx"   # carpet 认 x-api-key 这个头`);

const claudeBashSnippet = computed(() => `# bash / zsh（写进 ~/.bashrc 或 ~/.zshrc）
export ANTHROPIC_BASE_URL="${origin.value}"
export ANTHROPIC_MODEL="${modelId.value}"
# 本机调用不需要 Key；给局域网的人用时再加：
# export ANTHROPIC_API_KEY="cp_xxx"   # carpet 认 x-api-key 这个头`);
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h1>接入片段</h1>
      <p class="page-sub">
        carpet 不改你任何 agent 的配置——这里只生成可复制的片段，粘到对应工具里即可。
      </p>
    </div>

    <div class="card snippet-controls">
      <label class="field">
        <span class="field-label">模型（片段里的 model 字段会用它）</span>
        <select v-model="selectedModel" class="select">
          <option v-for="m in availableModels" :key="m.id" :value="m.id">{{ m.id }}</option>
        </select>
        <span v-if="!loading && !availableModels.length" class="hint">
          没有可用模型——先到「模型」页登记或从上游拉取。
        </span>
      </label>
    </div>

    <div class="snippets">
      <!-- 通用 OpenAI 兼容 -->
      <section class="card">
        <div class="card-head">
          <div>
            <div class="card-title">通用 · OpenAI 兼容客户端</div>
            <div class="card-sub">DSH 的 provider、任何 OpenAI SDK——改 baseURL 和模型名就行</div>
          </div>
        </div>

        <div class="snippet-block">
          <div class="snippet-label">
            <span>curl</span>
            <button class="btn btn-sm" type="button" @click="copy(curlSnippet, ' curl 片段')">复制</button>
          </div>
          <pre class="code-block">{{ curlSnippet }}</pre>
        </div>

        <div class="snippet-block">
          <div class="snippet-label">
            <span>Python（openai SDK）</span>
            <button class="btn btn-sm" type="button" @click="copy(pythonSnippet, ' Python 片段')">复制</button>
          </div>
          <pre class="code-block">{{ pythonSnippet }}</pre>
        </div>

        <div class="snippet-block">
          <div class="snippet-label">
            <span>JavaScript / TypeScript（openai SDK）</span>
            <button class="btn btn-sm" type="button" @click="copy(jsSnippet, ' JS 片段')">复制</button>
          </div>
          <pre class="code-block">{{ jsSnippet }}</pre>
        </div>
      </section>

      <!-- Codex -->
      <section class="card">
        <div class="card-head">
          <div>
            <div class="card-title">Codex</div>
            <div class="card-sub">Responses 协议；粘到 ~/.codex/config.toml</div>
          </div>
        </div>
        <div class="snippet-block">
          <div class="snippet-label">
            <span>config.toml</span>
            <button class="btn btn-sm" type="button" @click="copy(codexSnippet, ' Codex 配置')">复制</button>
          </div>
          <pre class="code-block">{{ codexSnippet }}</pre>
        </div>
      </section>

      <!-- Claude Code -->
      <section class="card">
        <div class="card-head">
          <div>
            <div class="card-title">Claude Code</div>
            <div class="card-sub">Anthropic Messages 协议；carpet 认 x-api-key</div>
          </div>
        </div>
        <div class="snippet-block">
          <div class="snippet-label">
            <span>PowerShell</span>
            <button class="btn btn-sm" type="button" @click="copy(claudePwshSnippet, ' PowerShell 片段')">复制</button>
          </div>
          <pre class="code-block">{{ claudePwshSnippet }}</pre>
        </div>
        <div class="snippet-block">
          <div class="snippet-label">
            <span>bash / zsh</span>
            <button class="btn btn-sm" type="button" @click="copy(claudeBashSnippet, ' bash 片段')">复制</button>
          </div>
          <pre class="code-block">{{ claudeBashSnippet }}</pre>
        </div>
      </section>
    </div>

    <p class="note hint">
      本机（127.0.0.1）调用不需要任何 Key；局域网调用需要在「网关 Key」页生成 cp_ 开头的 Key 填进 apiKey 字段。
    </p>
  </div>
</template>

<style scoped>
.snippet-controls {
  margin-bottom: 16px;
}

.snippets {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.snippet-block {
  margin-bottom: 4px;
}

.snippet-block:last-child {
  margin-bottom: 0;
}

.snippet-label {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 6px;
  font-size: 12px;
  color: var(--cp-text-2);
  font-weight: 500;
}
</style>
