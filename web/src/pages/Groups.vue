<script setup>
import { computed, onMounted, reactive, ref } from 'vue';
import AppModal from '../components/AppModal.vue';
import Badge from '../components/Badge.vue';
import ToggleSwitch from '../components/ToggleSwitch.vue';
import { confirmAction } from '../composables/confirm.js';
import { toast, toastError } from '../composables/toast.js';
import {
  createGroup,
  deleteGroup,
  listGroups,
  listModels,
  updateGroup,
} from '../api.js';
import { formatInt, toIntOrNull, toNumberOrNull } from '../utils/format.js';

const groups = ref([]);
const models = ref([]);
const loading = ref(false);
const error = ref('');

const modal = ref(false);
const editingId = ref('');
const saving = ref(false);
const form = reactive({
  id: '',
  description: '',
  requireTools: false,
  minContext: '',
  maxPriceRatio: '',
  enabled: true,
  members: [],
});

const availableModels = computed(() =>
  models.value.filter((model) => !form.members.includes(model.id)),
);

async function load() {
  loading.value = true;
  error.value = '';
  try {
    const [groupList, modelList] = await Promise.all([listGroups(), listModels()]);
    groups.value = groupList;
    models.value = modelList;
  } catch (e) {
    error.value = e.message;
  } finally {
    loading.value = false;
  }
}

function openCreate() {
  editingId.value = '';
  Object.assign(form, {
    id: '',
    description: '',
    requireTools: false,
    minContext: '',
    maxPriceRatio: '',
    enabled: true,
    members: [],
  });
  modal.value = true;
}

function openEdit(group) {
  editingId.value = group.id;
  Object.assign(form, {
    id: group.id,
    description: group.description || '',
    requireTools: group.requireTools,
    minContext: group.minContext ?? '',
    maxPriceRatio: group.maxPriceRatio ?? '',
    enabled: group.enabled,
    // 接口返回的 members 自带 position，但顺序就是数组顺序，这里只留 modelId
    members: group.members.map((member) => member.modelId),
  });
  modal.value = true;
}

function addMember(modelId) {
  if (!form.members.includes(modelId)) form.members.push(modelId);
}

function removeMember(index) {
  form.members.splice(index, 1);
}

function moveMember(index, delta) {
  const target = index + delta;
  if (target < 0 || target >= form.members.length) return;
  const [moved] = form.members.splice(index, 1);
  form.members.splice(target, 0, moved);
}

async function saveGroup() {
  const id = form.id.trim();
  if (!editingId.value && !id) {
    toast('请填写组 id（客户端会用 group/id 调用）', 'error');
    return;
  }
  if (!form.members.length) {
    toast('至少放一个模型进降级链', 'error');
    return;
  }

  const payload = {
    id: editingId.value ? undefined : id,
    description: form.description.trim() || undefined,
    mode: 'order',
    requireTools: form.requireTools,
    minContext: toIntOrNull(form.minContext),
    maxPriceRatio: toNumberOrNull(form.maxPriceRatio),
    enabled: form.enabled,
    members: form.members.slice(),
  };

  saving.value = true;
  try {
    if (editingId.value) {
      await updateGroup(editingId.value, payload);
      toast('路由组已更新');
    } else {
      await createGroup(payload);
      toast('路由组已创建');
    }
    modal.value = false;
    await load();
  } catch (e) {
    toastError(e);
  } finally {
    saving.value = false;
  }
}

async function toggleGroup(group) {
  try {
    const updated = await updateGroup(group.id, {
      description: group.description,
      mode: group.mode,
      requireTools: group.requireTools,
      minContext: group.minContext,
      maxPriceRatio: group.maxPriceRatio,
      enabled: !group.enabled,
      members: group.members.map((member) => member.modelId),
    });
    Object.assign(group, updated);
    toast(updated.enabled ? '路由组已启用' : '路由组已停用');
  } catch (e) {
    toastError(e);
  }
}

async function removeGroup(group) {
  const ok = await confirmAction({
    title: '删除路由组',
    message: `确定删除 group/${group.id} 吗？还在用这个名字的客户端会直接收到「模型不存在」。`,
  });
  if (!ok) return;

  try {
    await deleteGroup(group.id);
    toast('路由组已删除');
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
        <h1 class="page-title">路由组</h1>
        <p class="page-desc">
          一组候选模型，按顺序降级。首选坏了才降级，闸门拦住能力不满足的成员——绝不静默降级。
        </p>
      </div>
      <div class="toolbar">
        <button class="btn" type="button" :disabled="loading" @click="load">
          {{ loading ? '刷新中…' : '刷新' }}
        </button>
        <button class="btn btn-primary" type="button" @click="openCreate">新建路由组</button>
      </div>
    </div>

    <div v-if="error" class="error-box">
      <span>{{ error }}</span>
      <button class="btn btn-sm" type="button" @click="load">重试</button>
    </div>

    <div v-if="loading && !groups.length" class="card empty">加载中…</div>

    <div v-else-if="!groups.length && !error" class="card empty-card">
      <p>还没有路由组。把两个模型编成一组，客户端只写 group/名字 就能自动降级。</p>
      <button class="btn btn-primary" type="button" @click="openCreate">新建第一个路由组</button>
    </div>

    <section v-for="group in groups" :key="group.id" class="card">
      <div class="card-head">
        <div>
          <div class="row">
            <h2 class="group-name mono">group/{{ group.id }}</h2>
            <Badge :tone="group.enabled ? 'ok' : 'muted'">
              {{ group.enabled ? '启用中' : '已停用' }}
            </Badge>
            <span class="chip">mode: {{ group.mode }}</span>
          </div>
          <p class="card-sub">{{ group.description || '没有描述' }}</p>
        </div>
        <div class="toolbar">
          <ToggleSwitch
            :model-value="group.enabled"
            :label="`启用 ${group.id}`"
            @update:model-value="toggleGroup(group)"
          />
          <button class="btn btn-sm" type="button" @click="openEdit(group)">编辑</button>
          <button class="btn btn-sm btn-danger-ghost" type="button" @click="removeGroup(group)">
            删除
          </button>
        </div>
      </div>

      <div class="row guards">
        <Badge v-if="group.requireTools" tone="info">需要工具调用</Badge>
        <Badge v-if="group.minContext != null" tone="info">
          上下文 ≥ {{ formatInt(group.minContext) }}
        </Badge>
        <Badge v-if="group.maxPriceRatio != null" tone="info">
          输出价 ≤ 首选 {{ group.maxPriceRatio }}×
        </Badge>
        <span
          v-if="!group.requireTools && group.minContext == null && group.maxPriceRatio == null"
          class="hint"
        >
          没配闸门：所有成员都能接住
        </span>
      </div>

      <ol class="chain">
        <li v-for="(member, index) in group.members" :key="member.modelId">
          <span class="chain-index">{{ index + 1 }}</span>
          <span class="mono">{{ member.modelId }}</span>
          <span v-if="index === 0" class="chip">首选</span>
          <Badge v-if="!member.enabled" tone="muted">成员已关</Badge>
        </li>
        <li v-if="!group.members.length" class="hint">这个组还没有成员，调用会直接 503。</li>
      </ol>
    </section>

    <AppModal
      v-if="modal"
      :title="editingId ? `编辑 group/${editingId}` : '新建路由组'"
      width="760px"
      @close="modal = false"
    >
      <div class="form-grid">
        <label class="field">
          <span class="field-label">组 id</span>
          <input
            v-model="form.id"
            class="input"
            :disabled="!!editingId"
            placeholder="daily"
            autocomplete="off"
          />
          <span class="hint">客户端调用时写 group/{{ form.id || 'daily' }}</span>
        </label>

        <label class="field">
          <span class="field-label">描述</span>
          <input v-model="form.description" class="input" placeholder="日常主力" />
        </label>
      </div>

      <div class="member-editor">
        <div class="member-col">
          <div class="member-head">可选模型（{{ availableModels.length }}）</div>
          <ul class="member-list">
            <li v-for="model in availableModels" :key="model.id">
              <span class="member-id mono">{{ model.id }}</span>
              <button class="btn btn-sm" type="button" @click="addMember(model.id)">添加</button>
            </li>
            <li v-if="!availableModels.length" class="hint">
              没有可添加的模型（都已在右侧，或还没登记模型）
            </li>
          </ul>
        </div>

        <div class="member-col">
          <div class="member-head">降级顺序（{{ form.members.length }}）</div>
          <ol class="member-list">
            <li v-for="(modelId, index) in form.members" :key="modelId">
              <span class="chain-index">{{ index + 1 }}</span>
              <span class="member-id mono">{{ modelId }}</span>
              <span class="row member-actions">
                <button
                  class="btn btn-sm"
                  type="button"
                  :disabled="index === 0"
                  aria-label="上移"
                  @click="moveMember(index, -1)"
                >
                  ↑
                </button>
                <button
                  class="btn btn-sm"
                  type="button"
                  :disabled="index === form.members.length - 1"
                  aria-label="下移"
                  @click="moveMember(index, 1)"
                >
                  ↓
                </button>
                <button
                  class="btn btn-sm btn-danger-ghost"
                  type="button"
                  @click="removeMember(index)"
                >
                  移除
                </button>
              </span>
            </li>
            <li v-if="!form.members.length" class="hint">
              从左边添加模型，列表顺序就是降级顺序
            </li>
          </ol>
        </div>
      </div>

      <div class="guard-grid">
        <label class="switch-row">
          <ToggleSwitch v-model="form.requireTools" />
          <span>要求成员支持工具调用</span>
        </label>
        <label class="field">
          <span class="field-label">最小上下文（token）</span>
          <input v-model="form.minContext" class="input" type="number" min="0" step="1" placeholder="不限制" />
        </label>
        <label class="field">
          <span class="field-label">最高输出价倍率</span>
          <input
            v-model="form.maxPriceRatio"
            class="input"
            type="number"
            min="0"
            step="0.1"
            placeholder="不限制"
          />
        </label>
      </div>

      <p class="hint">
        首选坏了才降级，闸门拦住能力不满足的成员。编辑时把数字留空 = 不修改（后端 PUT 对 null 保留原值）。
      </p>

      <template #footer>
        <button class="btn" type="button" @click="modal = false">取消</button>
        <button class="btn btn-primary" type="button" :disabled="saving" @click="saveGroup">
          {{ saving ? '保存中…' : '保存' }}
        </button>
      </template>
    </AppModal>
  </div>
</template>

<style scoped>
.group-name {
  font-size: 15px;
  font-weight: 600;
}

.guards {
  margin-bottom: 12px;
}

.chain {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 6px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.chain li {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.chain li + li::before {
  content: '→';
  color: var(--cp-text-3);
}

.chain-index {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: var(--cp-primary-soft);
  color: var(--cp-primary);
  font-size: 11px;
  font-weight: 600;
}

.member-editor {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

@media (max-width: 620px) {
  .member-editor {
    grid-template-columns: 1fr;
  }
}

.member-col {
  border: 1px solid var(--cp-border);
  border-radius: var(--cp-radius-sm);
  padding: 10px 12px;
}

.member-head {
  font-size: 12px;
  color: var(--cp-text-2);
  margin-bottom: 8px;
}

.member-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 0;
  padding: 0;
  list-style: none;
  max-height: 220px;
  overflow-y: auto;
}

.member-list li {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 28px;
  font-size: 12px;
}

.member-id {
  flex: 1 1 auto;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.member-actions {
  flex: none;
}

.guard-grid {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 14px;
}

.guard-grid .field {
  flex: 1 1 180px;
}
</style>
