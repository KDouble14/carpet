<script setup>
import { onMounted, reactive, ref } from 'vue';
import AppModal from '../components/AppModal.vue';
import Badge from '../components/Badge.vue';
import ToggleSwitch from '../components/ToggleSwitch.vue';
import { confirmAction } from '../composables/confirm.js';
import { toast, toastError } from '../composables/toast.js';
import {
  createProvider,
  createProviderKey,
  deleteProvider,
  deleteProviderKey,
  listProviderKeys,
  listProviders,
  refreshProviderKeyQuota,
  updateProvider,
  updateProviderKey,
} from '../api.js';
import {
  formatDateTime,
  formatRelativeTime,
  healthLabel,
  healthTone,
} from '../utils/format.js';

const providers = ref([]);
const loading = ref(false);
const error = ref('');
const refreshingQuota = ref('');

// providerId -> 该 Provider 的上游 Key。用普通 reactive 对象，模板里直接下标取值
const keysByProvider = reactive({});
const keysExpanded = reactive({});
const keysLoading = reactive({});
const keysError = reactive({});

const providerModal = ref(false);
const editingId = ref('');
const savingProvider = ref(false);
const providerForm = reactive({
  id: '',
  name: '',
  preset: '',
  baseUrl: '',
  protocol: 'openai-chat',
  extraHeaders: '',
  errorRemap: '',
  enabled: true,
});

const keyModal = ref(false);
const keyProvider = ref(null);
const savingKey = ref(false);
const keyForm = reactive({ name: '', secret: '', weight: 1, priority: 0 });

async function load() {
  loading.value = true;
  error.value = '';
  try {
    providers.value = await listProviders();
  } catch (e) {
    error.value = e.message;
  } finally {
    loading.value = false;
  }
  // 展开着的卡片在整页刷新后顺手把 Key 也更新一遍
  await Promise.all(
    providers.value.filter((p) => keysExpanded[p.id]).map((p) => loadKeys(p.id)),
  );
}

async function loadKeys(providerId) {
  keysLoading[providerId] = true;
  keysError[providerId] = '';
  try {
    keysByProvider[providerId] = await listProviderKeys(providerId);
  } catch (e) {
    keysError[providerId] = e.message;
  } finally {
    keysLoading[providerId] = false;
  }
}

async function toggleExpand(provider) {
  const next = !keysExpanded[provider.id];
  keysExpanded[provider.id] = next;
  if (next && !keysByProvider[provider.id]) await loadKeys(provider.id);
}

function openCreate() {
  editingId.value = '';
  Object.assign(providerForm, {
    id: '',
    name: '',
    preset: '',
    baseUrl: '',
    protocol: 'openai-chat',
    extraHeaders: '',
    errorRemap: '',
    enabled: true,
  });
  providerModal.value = true;
}

function openEdit(provider) {
  editingId.value = provider.id;
  Object.assign(providerForm, {
    id: provider.id,
    name: provider.name || '',
    preset: provider.preset || '',
    baseUrl: provider.baseUrl || '',
    protocol: provider.protocol || 'openai-chat',
    extraHeaders: provider.extraHeaders || '',
    errorRemap: provider.errorRemap || '',
    enabled: provider.enabled,
  });
  providerModal.value = true;
}

// extraHeaders / errorRemap 在库里是原样字符串，提交前先确认它是合法 JSON
function parseJsonField(value, label) {
  const text = value.trim();
  if (!text) return { ok: true, value: undefined };
  try {
    JSON.parse(text);
    return { ok: true, value: text };
  } catch {
    return { ok: false, message: `${label} 不是合法 JSON` };
  }
}

async function saveProvider() {
  const id = providerForm.id.trim().toLowerCase();
  const baseUrl = providerForm.baseUrl.trim();

  if (!editingId.value && !/^[a-z0-9][a-z0-9_.:-]{0,63}$/.test(id)) {
    toast('id 只能用小写字母、数字、- _ . :，且以字母或数字开头', 'error');
    return;
  }
  if (!baseUrl) {
    toast('请填写 baseUrl（一直填到 /v1）', 'error');
    return;
  }

  const headers = parseJsonField(providerForm.extraHeaders, 'extraHeaders');
  if (!headers.ok) {
    toast(headers.message, 'error');
    return;
  }
  const remap = parseJsonField(providerForm.errorRemap, 'errorRemap');
  if (!remap.ok) {
    toast(remap.message, 'error');
    return;
  }

  const payload = {
    id: editingId.value ? undefined : id,
    name: providerForm.name.trim() || undefined,
    preset: providerForm.preset.trim() || undefined,
    baseUrl,
    protocol: providerForm.protocol,
    extraHeaders: headers.value,
    errorRemap: remap.value,
    enabled: providerForm.enabled,
  };

  savingProvider.value = true;
  try {
    if (editingId.value) {
      await updateProvider(editingId.value, payload);
      toast('Provider 已更新');
    } else {
      await createProvider(payload);
      toast('Provider 已创建');
    }
    providerModal.value = false;
    await load();
  } catch (e) {
    toastError(e);
  } finally {
    savingProvider.value = false;
  }
}

async function toggleProvider(provider) {
  try {
    const updated = await updateProvider(provider.id, {
      name: provider.name,
      preset: provider.preset,
      baseUrl: provider.baseUrl,
      protocol: provider.protocol,
      extraHeaders: provider.extraHeaders,
      errorRemap: provider.errorRemap,
      enabled: !provider.enabled,
    });
    Object.assign(provider, updated);
    toast(updated.enabled ? 'Provider 已启用' : 'Provider 已停用');
  } catch (e) {
    toastError(e);
  }
}

async function removeProvider(provider) {
  const ok = await confirmAction({
    title: '删除 Provider',
    message: `确定删除「${provider.name || provider.id}」吗？它名下的上游 Key 和模型登记会一起删掉，调用这些模型的客户端会开始报错。`,
  });
  if (!ok) return;

  try {
    await deleteProvider(provider.id);
    delete keysByProvider[provider.id];
    delete keysExpanded[provider.id];
    toast('Provider 已删除');
    await load();
  } catch (e) {
    toastError(e);
  }
}

function openKeyModal(provider) {
  keyProvider.value = provider;
  Object.assign(keyForm, { name: '', secret: '', weight: 1, priority: 0 });
  keyModal.value = true;
}

async function saveKey() {
  const secret = keyForm.secret.trim();
  if (!secret) {
    toast('请填写上游 Key 的明文', 'error');
    return;
  }

  savingKey.value = true;
  try {
    await createProviderKey({
      providerId: keyProvider.value.id,
      name: keyForm.name.trim() || undefined,
      secret,
      // 后端是 int，输入框给的是字符串，四舍五入后再发，避免浮点被拒
      weight: Math.max(1, Math.round(Number(keyForm.weight) || 1)),
      priority: Math.round(Number(keyForm.priority) || 0),
    });
    keyModal.value = false;
    keysExpanded[keyProvider.value.id] = true;
    await load();
    toast('已加密入库，明文不再显示');
  } catch (e) {
    toastError(e);
  } finally {
    savingKey.value = false;
  }
}

async function restoreKey(providerId, key) {
  try {
    // 只传 health，后端会保留其余的字段
    await updateProviderKey(key.id, { health: 'HEALTHY' });
    await loadKeys(providerId);
    toast('已标记为健康');
  } catch (e) {
    toastError(e);
  }
}

/** 手动刷新一把 Key 的额度（后台每 5 分钟也会自动刷一轮）。 */
async function refreshQuota(providerId, key) {
  refreshingQuota.value = key.id;
  try {
    const updated = await refreshProviderKeyQuota(key.id);
    // 就地更新这一行，别整表重载（闪）
    Object.assign(key, updated);
    if (updated.quotaRemainingUsd != null) {
      toast(`额度已刷新：剩 $${updated.quotaRemainingUsd.toFixed(2)}`);
    } else if (updated.quotaTotalUsd != null) {
      toast(`总额度 $${updated.quotaTotalUsd.toFixed(2)}（已用查不到）`);
    } else {
      toast(updated.quotaError || '中转站不支持额度查询', 'error');
    }
  } catch (e) {
    toastError(e);
  } finally {
    refreshingQuota.value = '';
  }
}

async function removeKey(providerId, key) {
  const ok = await confirmAction({
    title: '删除上游 Key',
    message: `确定删除「${key.name || key.hint}」吗？删除后无法恢复，需要重新录入明文。`,
  });
  if (!ok) return;

  try {
    await deleteProviderKey(key.id);
    await loadKeys(providerId);
    toast('上游 Key 已删除');
  } catch (e) {
    toastError(e);
  }
}

// disabledUntil 是毫秒时间戳：未到期显示剩余分钟，到期了显示本地时间
function cooldownText(key) {
  if (!key.disabledUntil) return '—';
  const until = Number(key.disabledUntil);
  if (until <= Date.now()) return `已到期 · ${formatDateTime(until)}`;
  const minutes = Math.ceil((until - Date.now()) / 60000);
  return `还剩 ${minutes} 分 · ${formatDateTime(until)}`;
}

onMounted(load);
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">上游 Provider</h1>
        <p class="page-desc">
          中转站 / 厂商，以及各自的 Key 池。Key 明文只在录入时经过一次，库里只有 AES-GCM 密文和脱敏提示。
        </p>
      </div>
      <div class="toolbar">
        <button class="btn" type="button" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
        <button class="btn btn-primary" type="button" @click="openCreate">新建 Provider</button>
      </div>
    </div>

    <div v-if="error" class="error-box">
      <span>{{ error }}</span>
      <button class="btn btn-sm" type="button" @click="load">重试</button>
    </div>

    <div v-if="loading && !providers.length" class="card empty">加载中…</div>

    <div v-else-if="!providers.length && !error" class="card empty-card">
      <p>还没有配置上游。先添加一个中转站，再往里录 Key 和模型。</p>
      <button class="btn btn-primary" type="button" @click="openCreate">添加第一个 Provider</button>
    </div>

    <section v-for="p in providers" :key="p.id" class="card provider-card">
      <div class="provider-head">
        <div class="provider-title">
          <h2 class="provider-name">{{ p.name || p.id }}</h2>
          <code class="chip">{{ p.id }}</code>
          <span v-if="p.preset" class="chip">{{ p.preset }}</span>
          <Badge :tone="p.enabled ? 'ok' : 'muted'">{{ p.enabled ? '已启用' : '已停用' }}</Badge>
        </div>
        <div class="toolbar">
          <ToggleSwitch
            :model-value="p.enabled"
            :label="`启用 ${p.name || p.id}`"
            @update:model-value="toggleProvider(p)"
          />
          <button class="btn btn-sm" type="button" @click="openEdit(p)">编辑</button>
          <button class="btn btn-sm btn-danger-ghost" type="button" @click="removeProvider(p)">
            删除
          </button>
        </div>
      </div>

      <dl class="kv provider-meta">
        <dt>Base URL</dt>
        <dd class="mono">{{ p.baseUrl }}</dd>
        <dt>协议</dt>
        <dd>{{ p.protocol }}</dd>
        <dt>额外请求头</dt>
        <dd class="mono">{{ p.extraHeaders || '—' }}</dd>
        <dt>错误重映射</dt>
        <dd class="mono">{{ p.errorRemap || '—' }}</dd>
      </dl>

      <div class="provider-foot">
        <button class="btn btn-sm btn-ghost" type="button" @click="toggleExpand(p)">
          {{ keysExpanded[p.id] ? '收起上游 Key' : '查看上游 Key' }}
        </button>
        <button class="btn btn-sm" type="button" @click="openKeyModal(p)">新建上游 Key</button>
      </div>

      <div v-if="keysExpanded[p.id]" class="keys-panel">
        <div v-if="keysLoading[p.id]" class="empty">加载中…</div>
        <div v-else-if="keysError[p.id]" class="error-box">
          <span>{{ keysError[p.id] }}</span>
          <button class="btn btn-sm" type="button" @click="loadKeys(p.id)">重试</button>
        </div>
        <div v-else-if="!(keysByProvider[p.id] || []).length" class="empty">
          还没有上游 Key。点「新建上游 Key」录入明文，提交后库里只留密文。
        </div>
        <div v-else class="table-wrap">
          <table class="table">
            <thead>
              <tr>
                <th>名称</th>
                <th>Key 提示</th>
                <th>额度</th>
                <th>健康</th>
                <th class="num">权重</th>
                <th class="num">优先级</th>
                <th class="num">失败</th>
                <th>冷却 / 禁用</th>
                <th>最近使用</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="k in keysByProvider[p.id]" :key="k.id">
                <td>
                  <div>{{ k.name || '未命名' }}</div>
                  <div class="hint mono">{{ k.id }}</div>
                </td>
                <td class="mono">{{ k.hint }}</td>
                <td>
                  <div v-if="refreshingQuota === k.id" class="hint">查询中…</div>
                  <template v-else-if="k.quotaRemainingUsd != null">
                    <div class="quota-value">剩 ${{ k.quotaRemainingUsd.toFixed(2) }}</div>
                    <div class="hint">
                      30天用 ${{ k.quotaUsedUsd != null ? k.quotaUsedUsd.toFixed(2) : '—' }}
                      · {{ formatRelativeTime(k.quotaCheckedAt) }}
                    </div>
                  </template>
                  <template v-else-if="k.quotaTotalUsd != null">
                    <div class="quota-value">总 ${{ k.quotaTotalUsd.toFixed(2) }}</div>
                    <div class="hint">已用查不到 · {{ formatRelativeTime(k.quotaCheckedAt) }}</div>
                  </template>
                  <div v-else-if="k.quotaError" class="hint" :title="k.quotaError">不支持</div>
                  <div v-else class="hint">—</div>
                </td>
                <td>
                  <Badge :tone="healthTone(k.health)">{{ healthLabel(k.health) }}</Badge>
                  <div v-if="k.disabledReason" class="hint">{{ k.disabledReason }}</div>
                </td>
                <td class="num">{{ k.weight }}</td>
                <td class="num">{{ k.priority }}</td>
                <td class="num">{{ k.failStreak }}</td>
                <td>{{ cooldownText(k) }}</td>
                <td>{{ formatRelativeTime(k.lastUsedAt) }}</td>
                <td class="actions">
                  <button
                    class="btn btn-sm"
                    type="button"
                    :disabled="refreshingQuota === k.id"
                    title="立刻去中转站查这把 Key 的额度（平时每 5 分钟自动刷）"
                    @click="refreshQuota(p.id, k)"
                  >
                    刷额度
                  </button>
                  <button
                    v-if="k.health !== 'HEALTHY'"
                    class="btn btn-sm"
                    type="button"
                    @click="restoreKey(p.id, k)"
                  >
                    恢复健康
                  </button>
                  <button
                    class="btn btn-sm btn-danger-ghost"
                    type="button"
                    @click="removeKey(p.id, k)"
                  >
                    删除
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </section>

    <AppModal
      v-if="providerModal"
      :title="editingId ? '编辑 Provider' : '新建 Provider'"
      width="620px"
      @close="providerModal = false"
    >
      <div class="form-grid">
        <label class="field">
          <span class="field-label">id</span>
          <input
            v-model="providerForm.id"
            class="input"
            :disabled="!!editingId"
            placeholder="xf"
            autocomplete="off"
          />
          <span class="hint">模型名会写成 id/模型名；创建后不可改</span>
        </label>

        <label class="field">
          <span class="field-label">显示名</span>
          <input v-model="providerForm.name" class="input" placeholder="我的中转站" />
        </label>

        <label class="field span-2">
          <span class="field-label">Base URL</span>
          <input
            v-model="providerForm.baseUrl"
            class="input"
            placeholder="https://your-relay.example.com/v1"
          />
          <span class="hint">填到 /v1 为止，carpet 会自己拼 /chat/completions</span>
        </label>

        <label class="field">
          <span class="field-label">协议</span>
          <select v-model="providerForm.protocol" class="select">
            <option value="openai-chat">openai-chat</option>
          </select>
        </label>

        <label class="field">
          <span class="field-label">预设（可选）</span>
          <input v-model="providerForm.preset" class="input" placeholder="留空即可" />
        </label>

        <label class="field span-2">
          <span class="field-label">额外请求头（JSON，可选）</span>
          <textarea
            v-model="providerForm.extraHeaders"
            class="textarea"
            placeholder='{"X-Title": "carpet"}'
          ></textarea>
          <span class="hint">原样加到每个上游请求上；留空 = 不修改已有值</span>
        </label>

        <label class="field span-2">
          <span class="field-label">错误重映射（JSON，可选）</span>
          <textarea
            v-model="providerForm.errorRemap"
            class="textarea"
            placeholder='{"429": "ratelimit"}'
          ></textarea>
          <span class="hint">把上游的状态码映射成 carpet 的失败分类；留空 = 不修改已有值</span>
        </label>
      </div>

      <label class="switch-row">
        <ToggleSwitch v-model="providerForm.enabled" />
        <span>启用这个 Provider</span>
      </label>

      <template #footer>
        <button class="btn" type="button" @click="providerModal = false">取消</button>
        <button class="btn btn-primary" type="button" :disabled="savingProvider" @click="saveProvider">
          {{ savingProvider ? '保存中…' : '保存' }}
        </button>
      </template>
    </AppModal>

    <AppModal
      v-if="keyModal"
      :title="`新建上游 Key · ${keyProvider?.name || keyProvider?.id || ''}`"
      width="520px"
      @close="keyModal = false"
    >
      <label class="field">
        <span class="field-label">名称</span>
        <input v-model="keyForm.name" class="input" placeholder="主力" />
      </label>

      <label class="field">
        <span class="field-label">上游 Key 明文</span>
        <input
          v-model="keyForm.secret"
          class="input"
          type="password"
          autocomplete="new-password"
          placeholder="sk-..."
        />
        <span class="hint">提交后加密入库（AES-GCM），明文不再显示，只保留 sk-****1234 这样的提示</span>
      </label>

      <div class="form-grid">
        <label class="field">
          <span class="field-label">权重</span>
          <input v-model="keyForm.weight" class="input" type="number" min="1" step="1" />
          <span class="hint">越大越容易被选中</span>
        </label>
        <label class="field">
          <span class="field-label">优先级</span>
          <input v-model="keyForm.priority" class="input" type="number" step="1" />
          <span class="hint">数值小的先用</span>
        </label>
      </div>

      <template #footer>
        <button class="btn" type="button" @click="keyModal = false">取消</button>
        <button class="btn btn-primary" type="button" :disabled="savingKey" @click="saveKey">
          {{ savingKey ? '保存中…' : '加密保存' }}
        </button>
      </template>
    </AppModal>
  </div>
</template>

<style scoped>
/* 额度列：数值 + 说明 */
.quota-value {
  font-size: 13px;
  font-weight: 600;
  color: var(--cp-text-1);
}

.provider-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
}

.provider-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.provider-name {
  font-size: 16px;
}

.provider-meta {
  margin-top: 14px;
  grid-template-columns: 92px minmax(0, 1fr);
}

.provider-foot {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 14px;
  padding-top: 14px;
  border-top: 1px solid #f0f3f9;
}

.keys-panel {
  margin-top: 14px;
}
</style>
