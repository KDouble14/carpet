<script setup>
import { onMounted, reactive, ref } from 'vue';
import AppModal from '../components/AppModal.vue';
import Badge from '../components/Badge.vue';
import ToggleSwitch from '../components/ToggleSwitch.vue';
import { confirmAction } from '../composables/confirm.js';
import { toast, toastError } from '../composables/toast.js';
import { createModel, deleteModel, fetchRemoteModels, listModels, listProviders, updateModel } from '../api.js';
import { formatInt, formatPrice, toIntOrNull, toNumberOrNull } from '../utils/format.js';

const models = ref([]);
const providers = ref([]);
const providerFilter = ref('');
const loading = ref(false);
const error = ref('');

/* ---------- 从上游拉取模型 ---------- */
const importModal = ref(false);
const importProviderId = ref('');
const importFetching = ref(false);
const importSaving = ref(false);
const remoteList = ref([]);          // 拉回来的 [{id, exists}]（exists=本地已登记）
const remoteChecked = reactive({});  // id → true/false
const remoteKeyName = ref('');       // 用哪把 Key 拉的（显示用）
const staleList = ref([]);           // 本地有、上游没有的（失效模型）

const modal = ref(false);
const editingId = ref('');
const saving = ref(false);
const form = reactive({
  providerId: '',
  modelId: '',
  displayName: '',
  contextWindow: '',
  maxOutput: '',
  supportsTools: true,
  supportsVision: false,
  supportsReasoning: false,
  inputPrice: 0,
  outputPrice: 0,
  cacheReadPrice: 0,
  available: true,
});

async function load() {
  loading.value = true;
  error.value = '';
  try {
    const [list, providerList] = await Promise.all([
      listModels(providerFilter.value || undefined),
      listProviders(),
    ]);
    models.value = list;
    providers.value = providerList;
  } catch (e) {
    error.value = e.message;
  } finally {
    loading.value = false;
  }
}

/* ---------- 从上游拉取模型 ---------- */

function openImport() {
  importProviderId.value = providerFilter.value || providers.value[0]?.id || '';
  remoteList.value = [];
  staleList.value = [];
  Object.keys(remoteChecked).forEach((k) => delete remoteChecked[k]);
  remoteKeyName.value = '';
  importModal.value = true;
  if (importProviderId.value) doFetchRemote();
}

async function doFetchRemote() {
  if (!importProviderId.value) return;
  importFetching.value = true;
  remoteList.value = [];
  staleList.value = [];
  try {
    const fetched = await fetchRemoteModels(importProviderId.value);
    remoteKeyName.value = fetched.keyName;
    const pid = importProviderId.value;
    // 本页此刻登记着的这个 Provider 的模型（拿全量，不能只拿当前过滤后的——导入要看全）
    const all = providerFilter.value === pid ? models.value : await listModels(pid);
    const existing = new Set(all.map((m) => m.id));
    remoteList.value = fetched.models.map((id) => ({
      id,
      exists: existing.has(`${pid}/${id}`),
    }));
    // 默认勾上所有本地还没有的
    for (const m of remoteList.value) remoteChecked[m.id] = !m.exists;
    // 反向：本地有、上游没有 → 失效模型（删 Key 换分组后常见），提示清理
    const remoteIds = new Set(fetched.models);
    staleList.value = all.filter((m) => !remoteIds.has(m.modelId));
  } catch (e) {
    toastError(e);
  } finally {
    importFetching.value = false;
  }
}

async function importSelected() {
  const selected = remoteList.value.filter((m) => remoteChecked[m.id] && !m.exists);
  if (!selected.length) {
    importModal.value = false;
    return;
  }
  importSaving.value = true;
  let ok = 0;
  let fail = 0;
  for (const m of selected) {
    try {
      await createModel({ providerId: importProviderId.value, modelId: m.id });
      ok++;
    } catch {
      fail++;
    }
  }
  importSaving.value = false;
  importModal.value = false;
  if (ok) await load();
  toast(fail ? `导入 ${ok} 个，失败 ${fail} 个` : `已导入 ${ok} 个模型`);
}

/** 清理本地登记了、但上游已经没有的模型（删 Key / 换分组后的残留）。 */
async function cleanupStale() {
  const stale = staleList.value;
  if (!stale.length) return;
  const ok = await confirmAction({
    title: `清理 ${stale.length} 个失效模型？`,
    message: `这些模型还登记在 carpet 里，但上游已经不提供了（用 Key「${remoteKeyName.value}」拉的）：\n${stale
      .map((m) => m.modelId)
      .join('、')}\n\n删除后调用方将看不到它们。`,
    confirmText: '删除',
  });
  if (!ok) return;
  importSaving.value = true;
  let done = 0;
  for (const m of stale) {
    try {
      await deleteModel(`${importProviderId.value}/${m.modelId}`);
      done++;
    } catch {
      /* 单个失败继续删下一个 */
    }
  }
  importSaving.value = false;
  staleList.value = [];
  await load();
  toast(done ? `已清理 ${done} 个失效模型` : '清理失败，请手动删除');
}

function capabilities(model) {
  const out = [];
  if (model.supportsTools) out.push('TOOLS');
  if (model.supportsVision) out.push('VISION');
  if (model.supportsReasoning) out.push('REASONING');
  return out;
}

function openCreate() {
  editingId.value = '';
  Object.assign(form, {
    providerId: providers.value[0]?.id || '',
    modelId: '',
    displayName: '',
    contextWindow: '',
    maxOutput: '',
    supportsTools: true,
    supportsVision: false,
    supportsReasoning: false,
    inputPrice: 0,
    outputPrice: 0,
    cacheReadPrice: 0,
    available: true,
  });
  modal.value = true;
}

function openEdit(model) {
  editingId.value = model.id;
  Object.assign(form, {
    providerId: model.providerId,
    modelId: model.modelId,
    displayName: model.displayName || '',
    contextWindow: model.contextWindow ?? '',
    maxOutput: model.maxOutput ?? '',
    supportsTools: model.supportsTools,
    supportsVision: model.supportsVision,
    supportsReasoning: model.supportsReasoning,
    inputPrice: model.inputPrice,
    outputPrice: model.outputPrice,
    cacheReadPrice: model.cacheReadPrice,
    available: model.available,
  });
  modal.value = true;
}

async function saveModel() {
  const providerId = form.providerId;
  const modelId = form.modelId.trim();

  if (!providerId) {
    toast('请先在上游 Provider 页创建一个 Provider', 'error');
    return;
  }
  if (!modelId) {
    toast('请填写模型 id（上游的真实模型名）', 'error');
    return;
  }
  if (modelId.includes('/')) {
    toast("模型 id 不能包含 '/'，Provider 会自动作为前缀", 'error');
    return;
  }

  const payload = {
    providerId,
    modelId,
    displayName: form.displayName.trim() || undefined,
    contextWindow: toIntOrNull(form.contextWindow),
    maxOutput: toIntOrNull(form.maxOutput),
    supportsTools: form.supportsTools,
    supportsVision: form.supportsVision,
    supportsReasoning: form.supportsReasoning,
    inputPrice: toNumberOrNull(form.inputPrice) ?? 0,
    outputPrice: toNumberOrNull(form.outputPrice) ?? 0,
    cacheReadPrice: toNumberOrNull(form.cacheReadPrice) ?? 0,
    available: form.available,
  };

  saving.value = true;
  try {
    if (editingId.value) {
      await updateModel(editingId.value, payload);
      toast('模型已更新');
    } else {
      await createModel(payload);
      toast('模型已创建');
    }
    modal.value = false;
    await load();
  } catch (e) {
    toastError(e);
  } finally {
    saving.value = false;
  }
}

// PUT 是全量覆盖，所以把整行字段原样带回去，只改需要改的那一位
function payloadOf(model, overrides = {}) {
  return {
    providerId: model.providerId,
    modelId: model.modelId,
    displayName: model.displayName,
    contextWindow: model.contextWindow,
    maxOutput: model.maxOutput,
    supportsTools: model.supportsTools,
    supportsVision: model.supportsVision,
    supportsReasoning: model.supportsReasoning,
    inputPrice: model.inputPrice,
    outputPrice: model.outputPrice,
    cacheReadPrice: model.cacheReadPrice,
    available: model.available,
    ...overrides,
  };
}

async function toggleAvailable(model) {
  try {
    const updated = await updateModel(model.id, payloadOf(model, { available: !model.available }));
    Object.assign(model, updated);
    toast(updated.available ? '已上架' : '已下架');
  } catch (e) {
    toastError(e);
  }
}

async function removeModel(model) {
  const ok = await confirmAction({
    title: '删除模型',
    message: `确定删除「${model.id}」吗？引用它的路由组成员会一起失效。`,
  });
  if (!ok) return;

  try {
    await deleteModel(model.id);
    toast('模型已删除');
    await load();
  } catch (e) {
    toastError(e);
  }
}

onMounted(load);
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">模型</h1>
        <p class="page-desc">
          登记上游真实模型名、能力位与单价。价格单位是<strong>美元 / 每百万 token</strong>，用量页的花费按它计算。
        </p>
      </div>
      <div class="toolbar">
        <select v-model="providerFilter" class="select select-inline" @change="load">
          <option value="">全部 Provider</option>
          <option v-for="p in providers" :key="p.id" :value="p.id">
            {{ p.name || p.id }}（{{ p.id }}）
          </option>
        </select>
        <button class="btn" type="button" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
        <button class="btn" type="button" @click="openImport">从上游拉取</button>
        <button class="btn btn-primary" type="button" @click="openCreate">新建模型</button>
      </div>
    </div>

    <div v-if="error" class="error-box">
      <span>{{ error }}</span>
      <button class="btn btn-sm" type="button" @click="load">重试</button>
    </div>

    <div class="card">
      <div v-if="loading && !models.length" class="empty">加载中…</div>
      <div v-else-if="!models.length && !error" class="empty">
        还没有登记模型。先建一个 Provider，再把它的模型名登记进来。
      </div>
      <div v-else-if="!models.length" class="empty">加载失败，点上面的「重试」。</div>
      <div v-else class="table-wrap">
        <table class="table">
          <thead>
            <tr>
              <th>模型 id</th>
              <th>显示名</th>
              <th class="num">上下文</th>
              <th>能力</th>
              <th class="num">输入价</th>
              <th class="num">输出价</th>
              <th class="num">缓存价</th>
              <th>可用</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="model in models" :key="model.id">
              <td>
                <div class="mono">{{ model.id }}</div>
                <div class="hint">{{ model.providerId }}</div>
              </td>
              <td>{{ model.displayName || model.modelId }}</td>
              <td class="num">
                <div>{{ model.contextWindow ? formatInt(model.contextWindow) : '—' }}</div>
                <div v-if="model.maxOutput" class="hint">输出 ≤ {{ formatInt(model.maxOutput) }}</div>
              </td>
              <td>
                <div v-if="capabilities(model).length" class="row">
                  <Badge v-for="cap in capabilities(model)" :key="cap" tone="info">{{ cap }}</Badge>
                </div>
                <span v-else class="hint">纯文本</span>
              </td>
              <td class="num">{{ formatPrice(model.inputPrice) }}</td>
              <td class="num">{{ formatPrice(model.outputPrice) }}</td>
              <td class="num">{{ formatPrice(model.cacheReadPrice) }}</td>
              <td>
                <ToggleSwitch
                  :model-value="model.available"
                  :label="`可用开关 ${model.id}`"
                  @update:model-value="toggleAvailable(model)"
                />
              </td>
              <td class="actions">
                <button class="btn btn-sm" type="button" @click="openEdit(model)">编辑</button>
                <button class="btn btn-sm btn-danger-ghost" type="button" @click="removeModel(model)">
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
      :title="editingId ? '编辑模型' : '新建模型'"
      width="640px"
      @close="modal = false"
    >
      <div class="form-grid">
        <label class="field">
          <span class="field-label">Provider</span>
          <select v-model="form.providerId" class="select" :disabled="!!editingId">
            <option v-for="p in providers" :key="p.id" :value="p.id">
              {{ p.name || p.id }}（{{ p.id }}）
            </option>
          </select>
        </label>

        <label class="field">
          <span class="field-label">模型 id</span>
          <input
            v-model="form.modelId"
            class="input"
            :disabled="!!editingId"
            placeholder="deepseek-v4-pro"
            autocomplete="off"
          />
          <span class="hint">上游的真实模型名，最终 id 是 provider/model</span>
        </label>

        <label class="field span-2">
          <span class="field-label">显示名</span>
          <input v-model="form.displayName" class="input" placeholder="留空则用模型 id" />
        </label>

        <label class="field">
          <span class="field-label">上下文窗口（token）</span>
          <input v-model="form.contextWindow" class="input" type="number" min="0" step="1" placeholder="不填 = 未知" />
        </label>

        <label class="field">
          <span class="field-label">最大输出（token）</span>
          <input v-model="form.maxOutput" class="input" type="number" min="0" step="1" placeholder="不填 = 未知" />
        </label>

        <div class="field span-2">
          <span class="field-label">能力</span>
          <div class="capability-row">
            <label class="switch-row"><ToggleSwitch v-model="form.supportsTools" /><span>工具调用</span></label>
            <label class="switch-row"><ToggleSwitch v-model="form.supportsVision" /><span>视觉</span></label>
            <label class="switch-row"><ToggleSwitch v-model="form.supportsReasoning" /><span>推理</span></label>
          </div>
        </div>

        <label class="field">
          <span class="field-label">输入价（美元 / 百万 token）</span>
          <input v-model="form.inputPrice" class="input" type="number" min="0" step="0.01" />
        </label>

        <label class="field">
          <span class="field-label">输出价（美元 / 百万 token）</span>
          <input v-model="form.outputPrice" class="input" type="number" min="0" step="0.01" />
        </label>

        <label class="field">
          <span class="field-label">缓存读取价（美元 / 百万 token）</span>
          <input v-model="form.cacheReadPrice" class="input" type="number" min="0" step="0.01" />
        </label>
      </div>

      <label class="switch-row">
        <ToggleSwitch v-model="form.available" />
        <span>对客户端可用（下架后不会出现在 /v1/models，也不能被调用）</span>
      </label>

      <template #footer>
        <button class="btn" type="button" @click="modal = false">取消</button>
        <button class="btn btn-primary" type="button" :disabled="saving" @click="saveModel">
          {{ saving ? '保存中…' : '保存' }}
        </button>
      </template>
    </AppModal>

    <!-- 从上游拉取模型 -->
    <AppModal v-if="importModal" title="从上游拉取模型" width="560px" @close="importModal = false">
      <label class="field">
        <span class="field-label">Provider</span>
        <select v-model="importProviderId" class="select" @change="doFetchRemote">
          <option v-for="p in providers" :key="p.id" :value="p.id">
            {{ p.name || p.id }}（{{ p.id }}）
          </option>
        </select>
        <span v-if="remoteKeyName" class="hint">用 Key「{{ remoteKeyName }}」拉的</span>
      </label>

      <div v-if="importFetching" class="empty">正在问上游…</div>
      <div v-else-if="!remoteList.length" class="empty">
        选一个 Provider，carpet 会去它的 /models 接口问「能用什么模型」。
      </div>
      <div v-else class="remote-list">
        <div class="remote-head">
          <span>勾选要导入的模型（已登记的标灰、不可选）：</span>
          <span class="hint">{{ remoteList.filter((m) => remoteChecked[m.id]).length }} / {{ remoteList.length }}</span>
        </div>
        <label v-for="m in remoteList" :key="m.id" class="remote-row" :class="{ exists: m.exists }">
          <input v-model="remoteChecked[m.id]" type="checkbox" :disabled="m.exists" />
          <code class="mono">{{ m.id }}</code>
          <span v-if="m.exists" class="hint">已登记</span>
        </label>
      </div>

      <!-- 本地有、上游没有的：删 Key / 换分组后的残留，一键清理 -->
      <div v-if="staleList.length" class="stale-box">
        <div class="stale-head">
          <span>上游已不提供、但本地还登记着 {{ staleList.length }} 个：</span>
          <button class="btn btn-sm" type="button" :disabled="importSaving" @click="cleanupStale">清理这些</button>
        </div>
        <div class="stale-rows">
          <code v-for="m in staleList" :key="m.modelId" class="mono">{{ m.modelId }}</code>
        </div>
        <span class="hint">按这把 Key 能看到的模型算的；如果池子里其他 Key 还能用它们，就别清理。</span>
      </div>

      <template #footer>
        <button class="btn" type="button" :disabled="importFetching" @click="doFetchRemote">重新拉取</button>
        <button class="btn" type="button" @click="importModal = false">取消</button>
        <button
          class="btn btn-primary"
          type="button"
          :disabled="importSaving || importFetching || !remoteList.some((m) => remoteChecked[m.id] && !m.exists)"
          @click="importSelected"
        >
          {{ importSaving ? '导入中…' : '导入勾选的' }}
        </button>
      </template>
    </AppModal>
  </div>
</template>

<style scoped>
.capability-row {
  display: flex;
  flex-wrap: wrap;
  gap: 18px;
  padding: 8px 0 2px;
}

/* ---------- 从上游拉取 ---------- */

.remote-list {
  max-height: 360px;
  overflow-y: auto;
  border: 1px solid var(--cp-border);
  border-radius: var(--cp-radius-sm);
  padding: 6px;
}

.remote-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 4px 8px 8px;
  font-size: 12px;
  color: var(--cp-text-2);
}

.remote-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 8px;
  border-radius: 4px;
  cursor: pointer;
}

.remote-row:hover {
  background: #f7f9fd;
}

.remote-row.exists {
  cursor: default;
  opacity: 0.55;
}

.remote-row .mono {
  font-size: 12px;
}

/* 失效模型（本地有、上游没有） */
.stale-box {
  margin-top: 12px;
  padding: 8px 10px;
  border: 1px solid #f3dcc8;
  border-radius: var(--cp-radius-sm);
  background: #fdf7f0;
}

.stale-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: #9a6b2f;
}

.stale-rows {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 6px 0;
}

.stale-rows .mono {
  font-size: 11px;
  padding: 2px 6px;
  background: #f6e8d8;
  border-radius: 4px;
  color: #7a5526;
}
</style>
