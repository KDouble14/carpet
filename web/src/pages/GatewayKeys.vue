<script setup>
import { computed, onMounted, reactive, ref } from 'vue';
import AppModal from '../components/AppModal.vue';
import ToggleSwitch from '../components/ToggleSwitch.vue';
import { confirmAction } from '../composables/confirm.js';
import { toast, toastError } from '../composables/toast.js';
import {
  createGatewayKey,
  deleteGatewayKey,
  listGatewayKeys,
  listModels,
  revealGatewayKey,
  updateGatewayKey,
} from '../api.js';
import { copyText } from '../utils/clipboard.js';
import { formatDateTime, formatRelativeTime, formatUsd, toIntOrNull, toNumberOrNull } from '../utils/format.js';

const keys = ref([]);
const loading = ref(false);
const error = ref('');

// 「眼睛」：key.id → 完整明文。null / 未设置 = 打码状态。
const revealed = reactive({});
const revealing = ref('');

const modal = ref(false);
const editingId = ref('');
const saving = ref(false);
const form = reactive({
  name: '',
  dailyTokenLimit: '',
  dailyCostLimit: '',
  enabled: true,
});

/* ---------- 允许的模型：可点选 chips ---------- */

// 模型表（GET /api/admin/models），用来渲染可点的 chip；拉不到也不挡住列表页
const models = ref([]);
const modelsLoading = ref(false);
const modelsError = ref('');

// 选中的模型 id；数组顺序就是提交时的顺序
const selectedModels = ref([]);
const modelSearch = ref('');
// 编辑前的原值：后端 PUT 对空值会保留原值，清空时要提示一句
const originAllowedModels = ref('');

// 逗号（半角/全角）、分号、换行都当分隔符：库里可能有手填的脏值
const SEPARATORS = /[,，;；\r\n]+/;

/**
 * 把库里的逗号串解析成 id 数组。
 * 容错：去掉前后空格、丢掉空段与重复项；不认识的 id 也保留——未知模型不该被静默丢掉。
 */
function parseAllowedModels(raw) {
  const ids = [];
  for (const part of String(raw ?? '').split(SEPARATORS)) {
    const id = part.trim();
    if (id && !ids.includes(id)) ids.push(id);
  }
  return ids;
}

// 序列化：英文逗号拼接；一个都不选 = 空字符串 = 不限制
const allowedModelsText = computed(() => selectedModels.value.join(','));

const modelIndex = computed(() => {
  const map = new Map();
  for (const model of models.value) if (model?.id) map.set(model.id, model);
  return map;
});

// 弹窗里要渲染的 chips：先模型表里的（可按搜索词过滤），再把库里的未知 id 补在最后
const modelOptions = computed(() => {
  const keyword = modelSearch.value.trim().toLowerCase();
  const matched = (text) => !keyword || String(text).toLowerCase().includes(keyword);

  const options = [];
  for (const model of models.value) {
    if (!model?.id) continue;
    const label = model.displayName || '';
    if (!matched(model.id) && !matched(label)) continue;
    options.push({ id: model.id, known: true, available: model.available !== false });
  }
  // 未知 id 不受搜索词影响，始终列在最后：用户得看得见「库里还有它」才好决定清不清
  for (const id of selectedModels.value) {
    if (!modelIndex.value.has(id)) options.push({ id, known: false, available: false });
  }
  return options;
});

// 列表页用：每个 Key 前 3 个模型 + 余量
const keyModelChips = computed(() => {
  const map = new Map();
  for (const key of keys.value) {
    const ids = parseAllowedModels(key.allowedModels);
    map.set(key.id, {
      total: ids.length,
      shown: ids.slice(0, 3),
      more: Math.max(0, ids.length - 3),
    });
  }
  return map;
});

function isSelected(id) {
  return selectedModels.value.includes(id);
}

function toggleModel(id) {
  selectedModels.value = isSelected(id)
    ? selectedModels.value.filter((item) => item !== id)
    : [...selectedModels.value, id];
}

// 全选 = 模型表全选 + 库里那些未知 id（点全选不该顺手清掉脏数据）
function selectAllModels() {
  const ids = [];
  for (const model of models.value) if (model?.id && !ids.includes(model.id)) ids.push(model.id);
  for (const id of selectedModels.value) if (!ids.includes(id)) ids.push(id);
  selectedModels.value = ids;
}

// 只选当前可用：未知 id 保留（模型表里没有不代表它不存在）
function selectAvailableModels() {
  const ids = [];
  for (const model of models.value) {
    if (model?.id && model.available !== false && !ids.includes(model.id)) ids.push(model.id);
  }
  for (const id of selectedModels.value) if (!ids.includes(id)) ids.push(id);
  selectedModels.value = ids;
}

function clearModels() {
  selectedModels.value = [];
}

/* ---------- 列表 ---------- */

async function load() {
  loading.value = true;
  error.value = '';
  try {
    keys.value = await listGatewayKeys();
  } catch (e) {
    error.value = e.message;
  } finally {
    loading.value = false;
  }
}

async function loadModels() {
  modelsLoading.value = true;
  modelsError.value = '';
  try {
    models.value = await listModels();
  } catch (e) {
    modelsError.value = e.message;
  } finally {
    modelsLoading.value = false;
  }
}

/* ---------- 弹窗 ---------- */

// 新建成功后的明文 token：只在弹窗里出现这一次
const createdToken = ref('');
const createdName = ref('');

function openCreate() {
  editingId.value = '';
  Object.assign(form, {
    name: '',
    dailyTokenLimit: '',
    dailyCostLimit: '',
    enabled: true,
  });
  selectedModels.value = [];
  originAllowedModels.value = '';
  modelSearch.value = '';
  modal.value = true;
  // 模型表可能还没拉过 / 上次失败了，打开弹窗时补一次
  if (!models.value.length && !modelsLoading.value) loadModels();
}

function openEdit(key) {
  editingId.value = key.id;
  Object.assign(form, {
    name: key.name || '',
    dailyTokenLimit: key.dailyTokenLimit ?? '',
    dailyCostLimit: key.dailyCostLimit ?? '',
    enabled: key.enabled,
  });
  selectedModels.value = parseAllowedModels(key.allowedModels);
  originAllowedModels.value = key.allowedModels || '';
  modelSearch.value = '';
  modal.value = true;
  if (!models.value.length && !modelsLoading.value) loadModels();
}

async function saveKey() {
  const name = form.name.trim();
  if (!name) {
    toast('请给这把 Key 一个名字（用量里靠它认人）', 'error');
    return;
  }

  const payload = {
    name,
    // 空字符串 = 明确清空（改为「不限制」）；后端把 null 当「不改」，空串当「清空」
    allowedModels: allowedModelsText.value,
    dailyTokenLimit: toIntOrNull(form.dailyTokenLimit),
    dailyCostLimit: toNumberOrNull(form.dailyCostLimit),
    enabled: form.enabled,
  };

  saving.value = true;
  try {
    if (editingId.value) {
      await updateGatewayKey(editingId.value, payload);
      toast('网关 Key 已更新');
    } else {
      const created = await createGatewayKey(payload);
      createdToken.value = created.token;
      createdName.value = created.key?.name || name;
      toast('创建成功，明文只显示这一次');
    }
    modal.value = false;
    await load();
  } catch (e) {
    toastError(e);
  } finally {
    saving.value = false;
  }
}

async function toggleKey(key) {
  try {
    const updated = await updateGatewayKey(key.id, {
      name: key.name,
      allowedModels: key.allowedModels,
      dailyTokenLimit: key.dailyTokenLimit,
      dailyCostLimit: key.dailyCostLimit,
      enabled: !key.enabled,
    });
    Object.assign(key, updated);
    toast(updated.enabled ? '网关 Key 已启用' : '网关 Key 已停用');
  } catch (e) {
    toastError(e);
  }
}

/** 眼睛按钮：切换打码 / 显示完整 Key。第一次点会请求后端解密，之后就缓存着。 */
async function toggleReveal(key) {
  if (revealed[key.id]) {
    delete revealed[key.id];
    return;
  }
  if (revealing.value) return;
  revealing.value = key.id;
  try {
    const result = await revealGatewayKey(key.id);
    revealed[key.id] = result.token;
  } catch (e) {
    toastError(e);
  } finally {
    revealing.value = '';
  }
}

/** 复制按钮：把完整 Key 复制到剪贴板（必须先点开才能复制）。 */
async function copyToken(key) {
  const token = revealed[key.id];
  if (!token) return;
  try {
    await copyText(token);
    toast('已复制');
  } catch {
    toast('复制失败，请手动选中复制', 'error');
  }
}

async function removeKey(key) {
  const ok = await confirmAction({
    title: '删除网关 Key',
    message: `确定删除「${key.name}」吗？已经配了这把 Key 的客户端会立刻收到 401，需要换一把新的。`,
  });
  if (!ok) return;

  try {
    await deleteGatewayKey(key.id);
    toast('网关 Key 已删除');
    await load();
  } catch (e) {
    toastError(e);
  }
}

async function copyCreatedToken() {
  const ok = await copyText(createdToken.value);
  toast(ok ? '已复制，存到安全的地方' : '复制失败，请手动选中复制', ok ? 'success' : 'error');
}

onMounted(() => {
  load();
  loadModels();
});
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">网关 Key</h1>
        <p class="page-desc">
          发给客户端的 <code>cp_</code> 密钥。明文只在创建时显示一次，库里只有 SHA-256 哈希。
        </p>
      </div>
      <div class="toolbar">
        <button class="btn" type="button" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
        <button class="btn btn-primary" type="button" @click="openCreate">新建网关 Key</button>
      </div>
    </div>

    <div v-if="error" class="error-box">
      <span>{{ error }}</span>
      <button class="btn btn-sm" type="button" @click="load">重试</button>
    </div>

    <div class="card">
      <div class="card-head">
        <div>
          <div class="card-title">已发出的 Key</div>
          <div class="card-sub">
            本机调用不需要 Key；给局域网的人用才需要。允许模型已强制；日 token / 日花费限额超了会直接 429（按本地时区零点重置）。
          </div>
        </div>
      </div>

      <div v-if="loading && !keys.length" class="empty">加载中…</div>
      <div v-else-if="!keys.length && !error" class="empty">
        还没有网关 Key。局域网开放后，每个调用方发一把，用量里就能分清谁在花钱。
      </div>
      <div v-else-if="!keys.length" class="empty">加载失败，点上面的「重试」。</div>
      <div v-else class="table-wrap">
        <table class="table">
          <thead>
            <tr>
              <th>名称</th>
              <th class="key-col">Key</th>
              <th>启用</th>
              <th>允许模型</th>
              <th class="num">日 token 上限</th>
              <th class="num">日花费上限</th>
              <th>最近使用</th>
              <th>创建时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="key in keys" :key="key.id">
              <td>
                <div>{{ key.name }}</div>
                <div class="hint mono">{{ key.id }}</div>
              </td>
              <td class="key-col">
                <div class="key-cell">
                  <code v-if="revealed[key.id]" class="mono key-full">{{ revealed[key.id] }}</code>
                  <code v-else class="mono">{{ key.tokenHint }}</code>
                  <button
                    class="btn btn-sm btn-icon"
                    type="button"
                    :title="revealed[key.id] ? '隐藏 Key' : '查看完整 Key'"
                    :aria-label="revealed[key.id] ? '隐藏 Key' : '查看完整 Key'"
                    @click="toggleReveal(key)"
                  >
                    <!-- 睁眼 = 正在看完整 Key；闭眼 = 打码状态 -->
                    <svg v-if="revealed[key.id]" class="ic" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                      <path d="M2 12s3-7 10-7 10 7 10 7-3 7-10 7-10-7-10-7Z"/>
                      <circle cx="12" cy="12" r="3"/>
                    </svg>
                    <svg v-else class="ic" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                      <path d="M9.88 9.88a3 3 0 1 0 4.24 4.24"/>
                      <path d="M10.73 5.08A10.43 10.43 0 0 1 12 5c7 0 10 7 10 7a13.16 13.16 0 0 1-1.67 2.68"/>
                      <path d="M6.61 6.61A13.526 13.526 0 0 0 2 12s3 7 10 7a9.74 9.74 0 0 0 5.39-1.61"/>
                      <line x1="2" y1="2" x2="22" y2="22"/>
                    </svg>
                  </button>
                  <button
                    v-if="revealed[key.id]"
                    class="btn btn-sm btn-icon"
                    type="button"
                    title="复制完整 Key"
                    aria-label="复制完整 Key"
                    @click="copyToken(key)"
                  >
                    <svg class="ic" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                      <rect width="14" height="14" x="8" y="8" rx="2" ry="2"/>
                      <path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/>
                    </svg>
                  </button>
                </div>
              </td>
              <td>
                <ToggleSwitch
                  :model-value="key.enabled"
                  :label="`启用 ${key.name}`"
                  @update:model-value="toggleKey(key)"
                />
              </td>
              <td>
                <div v-if="keyModelChips.get(key.id)?.total" class="model-chips">
                  <span v-for="id in keyModelChips.get(key.id).shown" :key="id" class="chip">
                    {{ id }}
                  </span>
                  <span v-if="keyModelChips.get(key.id).more" class="chip chip-more">
                    +{{ keyModelChips.get(key.id).more }}
                  </span>
                </div>
                <span v-else class="hint">不限制</span>
              </td>
              <td class="num">{{ key.dailyTokenLimit ?? '不限制' }}</td>
              <td class="num">
                {{ key.dailyCostLimit == null ? '不限制' : formatUsd(key.dailyCostLimit) }}
              </td>
              <td>{{ formatRelativeTime(key.lastUsedAt) }}</td>
              <td>{{ formatDateTime(key.createdAt) }}</td>
              <td class="actions">
                <button class="btn btn-sm" type="button" @click="openEdit(key)">编辑</button>
                <button class="btn btn-sm btn-danger-ghost" type="button" @click="removeKey(key)">
                  删除
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <AppModal
      v-if="modal"
      :title="editingId ? '编辑网关 Key' : '新建网关 Key'"
      width="620px"
      @close="modal = false"
    >
      <label class="field">
        <span class="field-label">名称</span>
        <input v-model="form.name" class="input" placeholder="colleague-a" />
        <span class="hint">用量页的「调用方」会显示它</span>
      </label>

      <div class="field">
        <span class="field-label">允许的模型（可选）</span>

        <div class="model-tools">
          <button class="btn btn-sm" type="button" :disabled="!models.length" @click="selectAllModels">
            全选
          </button>
          <button
            class="btn btn-sm"
            type="button"
            :disabled="!selectedModels.length"
            @click="clearModels"
          >
            清空
          </button>
          <button
            class="btn btn-sm"
            type="button"
            :disabled="!models.length"
            @click="selectAvailableModels"
          >
            只选当前可用模型
          </button>
          <span class="hint model-count">已选 {{ selectedModels.length }} 个</span>
        </div>

        <input v-model="modelSearch" class="input" placeholder="搜索模型 id（例如 deepseek）…" />

        <div v-if="modelsError" class="error-box">
          <span>模型列表没拉到：{{ modelsError }}</span>
          <button class="btn btn-sm" type="button" @click="loadModels">重试</button>
        </div>
        <div v-else class="chip-picker">
          <div v-if="modelsLoading && !models.length" class="empty">加载中…</div>
          <div v-else-if="!modelOptions.length" class="empty">
            {{ models.length ? '没有匹配的模型' : '还没有登记模型，先去「模型」页加一个' }}
          </div>
          <button
            v-for="option in modelOptions"
            :key="option.id"
            type="button"
            class="chip chip-select"
            :class="{
              'is-on': isSelected(option.id),
              'is-unknown': !option.known,
              'is-unavailable': option.known && !option.available,
            }"
            @click="toggleModel(option.id)"
          >
            <span class="chip-id">{{ option.id }}</span>
            <span v-if="!option.known" class="chip-tag">未知</span>
            <span v-else-if="!option.available" class="chip-tag">不可用</span>
          </button>
        </div>

        <span class="hint">
          点一下切换选中。<strong>一个都不选 = 不限制</strong>（允许所有模型）；提交时按英文逗号拼成
          <code>xf/deepseek-flash,xf/glm-5.3</code> 这样的串。
        </span>
      </div>

      <div v-if="editingId && originAllowedModels && !selectedModels.length" class="warn-box">
        这把 Key 原本限制了模型，现在一个都没选——保存后它会变成「不限制」，任何已注册模型都能用。
      </div>

      <div class="form-grid">
        <label class="field">
          <span class="field-label">每日 token 上限</span>
          <input v-model="form.dailyTokenLimit" class="input" type="number" min="0" step="1000" placeholder="不限制" />
        </label>
        <label class="field">
          <span class="field-label">每日花费上限（美元）</span>
          <input v-model="form.dailyCostLimit" class="input" type="number" min="0" step="0.1" placeholder="不限制" />
        </label>
      </div>
      <p class="hint">编辑时留空不会清空已有值（后端 PUT 对空值保留原值）。</p>

      <label class="switch-row">
        <ToggleSwitch v-model="form.enabled" />
        <span>启用这把 Key</span>
      </label>

      <template #footer>
        <button class="btn" type="button" @click="modal = false">取消</button>
        <button class="btn btn-primary" type="button" :disabled="saving" @click="saveKey">
          {{ saving ? '保存中…' : editingId ? '保存' : '创建' }}
        </button>
      </template>
    </AppModal>

    <AppModal v-if="createdToken" title="网关 Key 已生成" width="560px" @close="createdToken = ''">
      <div class="warn-box">
        明文<strong>只显示这一次</strong>，关掉就再也拿不到；丢了只能重新生成一把。carpet 库里只有 SHA-256 哈希。
      </div>

      <div class="field">
        <span class="field-label">{{ createdName }}</span>
        <code class="token-value">{{ createdToken }}</code>
      </div>

      <template #footer>
        <button class="btn" type="button" @click="createdToken = ''">我已保存</button>
        <button class="btn btn-primary" type="button" @click="copyCreatedToken">复制 Key</button>
      </template>
    </AppModal>
  </div>
</template>

<style scoped>
/* ---------- Key 列（打码 / 显示完整 / 复制） ---------- */

/* 固定列宽：展开/收起不打架别的列；完整 Key 在格内换行 */
.key-col {
  width: 260px;
  min-width: 260px;
  max-width: 260px;
}

.key-cell {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.key-cell .mono {
  overflow-wrap: anywhere;
}

.key-full {
  flex: 1;
  min-width: 0;
  font-size: 11px;
  color: var(--cp-text-1);
  background: var(--cp-primary-soft);
  padding: 2px 6px;
  border-radius: 4px;
  word-break: break-all;
}

/* 图标按钮：方形的、图标居中 */
.btn-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  padding: 0;
  flex-shrink: 0;
}

.ic {
  width: 14px;
  height: 14px;
  flex-shrink: 0;
}

/* ---------- 列表页里的模型 chip ---------- */

.model-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  max-width: 280px;
}

.chip-more {
  background: var(--cp-primary-soft);
  color: var(--cp-primary);
}

/* ---------- 弹窗里的可点选 chips ---------- */

.model-tools {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.model-count {
  margin-left: auto;
}

.chip-picker {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  max-height: 200px;
  padding: 8px;
  overflow-y: auto;
  border: 1px solid var(--cp-border);
  border-radius: var(--cp-radius-sm);
  background: #fbfcfe;
}

/* 选中蓝底白字，未选中白底灰边 */
.chip-select {
  gap: 5px;
  padding: 3px 8px;
  border: 1px solid var(--cp-border-strong);
  border-radius: 6px;
  background: var(--cp-surface);
  color: var(--cp-text-2);
  font-family: var(--cp-mono);
  font-size: 12px;
  line-height: 1.5;
  cursor: pointer;
  transition: background-color 0.12s ease, border-color 0.12s ease, color 0.12s ease;
}

.chip-select:hover {
  border-color: var(--cp-primary);
  color: var(--cp-primary);
}

.chip-select.is-on {
  border-color: var(--cp-primary);
  background: var(--cp-primary);
  color: #fff;
}

.chip-select.is-on:hover {
  border-color: var(--cp-primary-hover);
  background: var(--cp-primary-hover);
}

/* 库里存在、模型表里没有的 id：未选中时标灰 + 虚线边，选中后照常蓝底（虚线留着当提示） */
.chip-select.is-unknown:not(.is-on) {
  border-style: dashed;
  background: #f2f4f8;
  color: var(--cp-text-3);
}

.chip-select.is-unknown.is-on {
  border-style: dashed;
}

.chip-select.is-unavailable:not(.is-on) {
  color: var(--cp-text-3);
}

.chip-select.is-on .chip-tag {
  color: #fff;
  opacity: 0.85;
}

.chip-tag {
  font-family: var(--cp-font);
  font-size: 11px;
  color: var(--cp-text-3);
}
</style>
