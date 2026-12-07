<script setup>
import { onMounted, reactive, ref } from 'vue';
import AppModal from '../components/AppModal.vue';
import ToggleSwitch from '../components/ToggleSwitch.vue';
import { confirmAction } from '../composables/confirm.js';
import { toast, toastError } from '../composables/toast.js';
import {
  createGatewayKey,
  deleteGatewayKey,
  listGatewayKeys,
  updateGatewayKey,
} from '../api.js';
import { copyText } from '../utils/clipboard.js';
import { formatDateTime, formatRelativeTime, formatUsd, toIntOrNull, toNumberOrNull } from '../utils/format.js';

const keys = ref([]);
const loading = ref(false);
const error = ref('');

const modal = ref(false);
const editingId = ref('');
const saving = ref(false);
const form = reactive({
  name: '',
  allowedModels: '',
  dailyTokenLimit: '',
  dailyCostLimit: '',
  enabled: true,
});

// 新建成功后的明文 token：只在弹窗里出现这一次
const createdToken = ref('');
const createdName = ref('');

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

function openCreate() {
  editingId.value = '';
  Object.assign(form, {
    name: '',
    allowedModels: '',
    dailyTokenLimit: '',
    dailyCostLimit: '',
    enabled: true,
  });
  modal.value = true;
}

function openEdit(key) {
  editingId.value = key.id;
  Object.assign(form, {
    name: key.name || '',
    allowedModels: key.allowedModels || '',
    dailyTokenLimit: key.dailyTokenLimit ?? '',
    dailyCostLimit: key.dailyCostLimit ?? '',
    enabled: key.enabled,
  });
  modal.value = true;
}

async function saveKey() {
  const name = form.name.trim();
  if (!name) {
    toast('请给这把 Key 一个名字（用量里靠它认人）', 'error');
    return;
  }

  const payload = {
    name,
    allowedModels: form.allowedModels.trim() || undefined,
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

onMounted(load);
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
            本机调用不需要 Key；给局域网的人用才需要。允许模型与日限额当前仅登记，网关侧尚未按日强制。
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
              <th>Key 提示</th>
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
              <td class="mono">{{ key.tokenHint }}</td>
              <td>
                <ToggleSwitch
                  :model-value="key.enabled"
                  :label="`启用 ${key.name}`"
                  @update:model-value="toggleKey(key)"
                />
              </td>
              <td>
                <span v-if="key.allowedModels" class="chip">{{ key.allowedModels }}</span>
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
      width="560px"
      @close="modal = false"
    >
      <label class="field">
        <span class="field-label">名称</span>
        <input v-model="form.name" class="input" placeholder="colleague-a" />
        <span class="hint">用量页的「调用方」会显示它</span>
      </label>

      <label class="field">
        <span class="field-label">允许的模型（可选）</span>
        <input v-model="form.allowedModels" class="input" placeholder="xf/deepseek-v4-pro, xf/glm-5.3" />
        <span class="hint">逗号分隔的模型 id；留空 = 不限制</span>
      </label>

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
