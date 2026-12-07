<script setup>
import { onBeforeUnmount, onMounted, reactive, ref } from 'vue';
import Badge from '../components/Badge.vue';
import { listChatModels, listGroups, streamChat } from '../api.js';
import { toast } from '../composables/toast.js';

const models = ref([]);
const groups = ref([]);
const model = ref('');
const input = ref('');
const messages = ref([]);
const streaming = ref(false);
const elapsed = ref(0);
const loadingModels = ref(false);
const modelsError = ref('');
const reasoningOpen = ref({});
const scrollEl = ref(null);

let controller = null;
let timer = null;
let scrollScheduled = false;

async function loadModels() {
  loadingModels.value = true;
  modelsError.value = '';
  try {
    models.value = await listChatModels();
    // 路由组不在 /v1/models 里（那里只有模型），顺手从管理接口补上，自测降级时能直接选
    groups.value = await listGroups().catch(() => []);
    if (!model.value) {
      model.value = models.value[0]?.id || (groups.value[0] ? `group/${groups.value[0].id}` : '');
    }
  } catch (e) {
    modelsError.value = e.message;
  } finally {
    loadingModels.value = false;
  }
}

// 每收到一块就滚一次太重，用 rAF 合并成每帧最多一次
function scheduleScroll() {
  if (scrollScheduled) return;
  scrollScheduled = true;
  requestAnimationFrame(() => {
    scrollScheduled = false;
    const el = scrollEl.value;
    if (el) el.scrollTop = el.scrollHeight;
  });
}

function toggleReasoning(index) {
  reasoningOpen.value[index] = !reasoningOpen.value[index];
}

function stop() {
  if (controller) controller.abort();
}

function clearChat() {
  if (streaming.value) stop();
  messages.value = [];
  elapsed.value = 0;
  reasoningOpen.value = {};
}

async function send() {
  const text = input.value.trim();
  if (!text || streaming.value) return;
  if (!model.value) {
    toast('还没有可用模型，先去「模型」页登记一个', 'error');
    return;
  }

  // 只把有正文的历史发给上游（空回复、报错的轮次不带上）
  const history = messages.value
    .filter((message) => message.content && message.content.trim())
    .map((message) => ({ role: message.role, content: message.content }));

  messages.value.push({ role: 'user', content: text });

  // 用独立的对象引用而不是「下标回查」：用户在流式过程中清空对话时，
  // 回调仍然写这个对象（只是不再显示），不会因为下标失效而抛 TypeError
  const assistant = reactive({
    role: 'assistant',
    content: '',
    reasoning: '',
    error: '',
    stopped: false,
    fallback: '',
    elapsed: 0,
    ttft: null,
  });
  messages.value.push(assistant);
  input.value = '';

  const startedAt = performance.now();
  let firstChunkAt = null;

  streaming.value = true;
  elapsed.value = 0;
  timer = window.setInterval(() => {
    elapsed.value = (performance.now() - startedAt) / 1000;
  }, 100);

  const abortController = new AbortController();
  controller = abortController;
  scheduleScroll();

  try {
    const result = await streamChat({
      model: model.value,
      messages: [...history, { role: 'user', content: text }],
      signal: abortController.signal,
      // 每收到一块就写一次响应式数据，Vue 在本帧把字画出来——这就是「逐字出现」
      onDelta: (chunk) => {
        if (firstChunkAt === null) firstChunkAt = performance.now();
        assistant.content += chunk;
        scheduleScroll();
      },
      onReasoning: (chunk) => {
        assistant.reasoning += chunk;
        scheduleScroll();
      },
    });
    if (result.fallback) assistant.fallback = result.fallbackReason || '1';
  } catch (e) {
    if (e?.name === 'AbortError') {
      assistant.stopped = true;
    } else {
      assistant.error = e?.message || '请求失败';
    }
  } finally {
    window.clearInterval(timer);
    timer = null;
    controller = null;
    streaming.value = false;

    const total = (performance.now() - startedAt) / 1000;
    elapsed.value = total;
    assistant.elapsed = total;
    assistant.ttft = firstChunkAt === null ? null : (firstChunkAt - startedAt) / 1000;
    scheduleScroll();
  }
}

onMounted(loadModels);
onBeforeUnmount(() => {
  if (timer) window.clearInterval(timer);
  if (controller) controller.abort();
});
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">自测对话</h1>
        <p class="page-desc">
          直接走 carpet 自己的 /v1 接口，逐块流式渲染；顺便看一眼有没有触发降级。
        </p>
      </div>
      <div class="toolbar">
        <select
          v-model="model"
          class="select select-inline"
          :disabled="streaming || loadingModels"
        >
          <option v-if="!models.length && !groups.length" value="">（没有可用模型）</option>
          <optgroup v-if="models.length" label="模型">
            <option v-for="item in models" :key="item.id" :value="item.id">{{ item.id }}</option>
          </optgroup>
          <optgroup v-if="groups.length" label="路由组">
            <option v-for="group in groups" :key="group.id" :value="`group/${group.id}`">
              group/{{ group.id }}
            </option>
          </optgroup>
        </select>
        <button class="btn" type="button" :disabled="loadingModels" @click="loadModels">
          {{ loadingModels ? '读取中…' : '刷新模型' }}
        </button>
        <button class="btn" type="button" :disabled="!messages.length" @click="clearChat">清空</button>
      </div>
    </div>

    <div v-if="modelsError" class="error-box">
      <span>模型列表读取失败：{{ modelsError }}</span>
      <button class="btn btn-sm" type="button" @click="loadModels">重试</button>
    </div>

    <div class="card chat-card">
      <div ref="scrollEl" class="chat-scroll">
        <div v-if="!messages.length" class="empty">
          <p>还没有对话。</p>
          <p v-if="!loadingModels && !model" class="chat-empty-hint">
            没有可用模型：先去「模型」页登记一个，再回来。
          </p>
          <p v-else class="chat-empty-hint">选一个模型，输入一句话试试。</p>
        </div>

        <div
          v-for="(message, index) in messages"
          :key="index"
          class="msg"
          :class="`msg-${message.role}`"
        >
          <div class="msg-role">{{ message.role === 'user' ? '我' : 'carpet' }}</div>
          <div class="msg-body">
            <div v-if="message.reasoning" class="msg-reasoning">
              <button class="reason-toggle" type="button" @click="toggleReasoning(index)">
                {{ reasoningOpen[index] ? '收起思考过程' : '展开思考过程' }}
              </button>
              <pre v-if="reasoningOpen[index]" class="reason-text">{{ message.reasoning }}</pre>
            </div>

            <div v-if="message.fallback" class="msg-fallback">
              <Badge tone="warn">
                本次发生了降级{{ message.fallback !== '1' ? `（${message.fallback}）` : '' }}
              </Badge>
            </div>

            <div class="msg-text">
              <span class="msg-content">{{ message.content }}</span>
              <span v-if="streaming && index === messages.length - 1" class="caret" />
            </div>

            <div v-if="message.error" class="msg-error">{{ message.error }}</div>

            <div
              v-if="message.role === 'assistant' && (message.elapsed || message.error || message.stopped)"
              class="msg-meta"
            >
              <span v-if="message.elapsed">耗时 {{ message.elapsed.toFixed(2) }} s</span>
              <span v-if="message.ttft != null">首字 {{ message.ttft.toFixed(2) }} s</span>
              <span v-if="message.stopped">已手动停止</span>
            </div>
          </div>
        </div>
      </div>

      <div v-if="streaming" class="chat-status">
        <span class="status-dot" />
        <span>生成中… {{ elapsed.toFixed(2) }} s</span>
        <button class="btn btn-sm btn-danger-ghost" type="button" @click="stop">停止</button>
      </div>

      <div class="chat-composer">
        <textarea
          v-model="input"
          class="textarea chat-input"
          rows="3"
          :disabled="!model"
          placeholder="输入消息，Enter 发送，Shift+Enter 换行"
          @keydown.enter.exact.prevent="send"
        ></textarea>
        <div class="chat-actions">
          <span class="hint">模型：{{ model || '未选择' }}</span>
          <button
            class="btn btn-primary"
            type="button"
            :disabled="streaming || !input.trim() || !model"
            @click="send"
          >
            {{ streaming ? '生成中…' : '发送' }}
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.card.chat-card {
  display: flex;
  flex-direction: column;
  padding: 0;
  overflow: hidden;
}

.chat-scroll {
  display: flex;
  flex-direction: column;
  gap: 16px;
  height: min(52vh, 520px);
  min-height: 260px;
  padding: 18px 20px;
  overflow-y: auto;
}

.chat-empty-hint {
  margin-top: 6px;
}

.msg {
  display: flex;
  gap: 10px;
}

.msg-user {
  flex-direction: row-reverse;
}

.msg-role {
  flex: none;
  width: 40px;
  padding-top: 9px;
  color: var(--cp-text-3);
  font-size: 12px;
  text-align: center;
}

.msg-body {
  max-width: 78%;
}

.msg-user .msg-body {
  text-align: right;
}

.msg-text {
  display: inline-block;
  padding: 10px 14px;
  border-radius: 12px;
  background: #f4f7fc;
  color: var(--cp-text);
  font-size: 14px;
  line-height: 1.7;
  text-align: left;
  word-break: break-word;
}

/* 正文的换行由内容自己决定；white-space 放在内层 span 上，
   避免模板缩进被 pre-wrap 当成真的空白 */
.msg-content {
  white-space: pre-wrap;
  word-break: break-word;
}

.msg-user .msg-text {
  background: var(--cp-primary);
  color: #fff;
}

.msg-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 6px;
  color: var(--cp-text-3);
  font-size: 12px;
}

.msg-user .msg-meta {
  justify-content: flex-end;
}

.msg-error {
  margin-top: 6px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--cp-danger-soft);
  color: var(--cp-danger);
  font-size: 13px;
  text-align: left;
}

.msg-reasoning {
  margin-bottom: 6px;
  text-align: left;
}

.msg-fallback {
  margin-bottom: 6px;
  text-align: left;
}

.reason-toggle {
  padding: 0 0 4px;
  border: 0;
  background: transparent;
  color: var(--cp-text-2);
  font-size: 12px;
  cursor: pointer;
}

.reason-text {
  max-height: 200px;
  margin: 0;
  padding: 8px 10px;
  overflow-y: auto;
  border: 1px dashed var(--cp-border-strong);
  border-radius: 8px;
  background: #fbfcfe;
  color: var(--cp-text-2);
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

.caret {
  display: inline-block;
  width: 7px;
  height: 15px;
  margin-left: 2px;
  background: var(--cp-primary);
  vertical-align: text-bottom;
  animation: caret-blink 1s step-end infinite;
}

@keyframes caret-blink {
  50% {
    opacity: 0;
  }
}

.chat-status {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 20px;
  border-top: 1px solid var(--cp-border);
  background: #fbfcfe;
  color: var(--cp-text-2);
  font-size: 12px;
}

.status-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--cp-primary);
}

.chat-composer {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 14px 20px;
  border-top: 1px solid var(--cp-border);
}

.chat-input {
  min-height: 66px;
}

.chat-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
</style>
