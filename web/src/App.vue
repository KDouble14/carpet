<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import Overview from './pages/Overview.vue';
import Providers from './pages/Providers.vue';
import Models from './pages/Models.vue';
import Groups from './pages/Groups.vue';
import GatewayKeys from './pages/GatewayKeys.vue';
import Usage from './pages/Usage.vue';
import Magpie from './pages/Magpie.vue';
import Chat from './pages/Chat.vue';
import ToastHost from './components/ToastHost.vue';
import ConfirmHost from './components/ConfirmHost.vue';
import { getStatus } from './api.js';

/**
 * 手写 hash 路由：页面数量少，不值得引入 vue-router。
 * 用 hash 还有一个好处——管理台只是 Spring Boot 的静态资源、没有 SPA 的 catch-all 控制器，
 * hash 路由不需要后端配合（刷新任意页面都不会 404）。
 */
const ROUTES = [
  { key: 'overview', label: '概览', title: '概览', component: Overview },
  { key: 'providers', label: '上游 Provider', title: '上游 Provider', component: Providers },
  { key: 'models', label: '模型', title: '模型', component: Models },
  { key: 'groups', label: '路由组', title: '路由组', component: Groups },
  { key: 'gateway-keys', label: '网关 Key', title: '网关 Key', component: GatewayKeys },
  { key: 'usage', label: '用量与成本', title: '用量与成本', component: Usage },
  { key: 'magpie', label: 'Magpie 流向', title: 'Magpie 流向', component: Magpie },
  { key: 'chat', label: '自测对话', title: '自测对话', component: Chat },
];

function normalizeHash(hash) {
  const key = hash.replace(/^#\/?/, '').trim();
  return ROUTES.some((route) => route.key === key) ? key : 'overview';
}

const activeKey = ref(normalizeHash(window.location.hash));
const version = ref('dev');

const activeRoute = computed(
  () => ROUTES.find((route) => route.key === activeKey.value) || ROUTES[0],
);
const activeComponent = computed(() => activeRoute.value.component);
const versionLabel = computed(() => (version.value === 'dev' ? 'dev' : `v${version.value}`));

function onHashChange() {
  activeKey.value = normalizeHash(window.location.hash);
}

watch(activeRoute, (route) => {
  document.title = `carpet · ${route.title}`;
});

onMounted(async () => {
  window.addEventListener('hashchange', onHashChange);
  // 没带 hash 时补一个，刷新后回到同一个页面
  if (!window.location.hash) {
    window.history.replaceState(null, '', '#/overview');
  }
  document.title = `carpet · ${activeRoute.value.title}`;

  try {
    const status = await getStatus();
    version.value = status?.version || 'dev';
  } catch {
    // 侧栏版本号只是展示，后端没起来也不该挡住页面
    version.value = 'dev';
  }
});

onBeforeUnmount(() => window.removeEventListener('hashchange', onHashChange));

function goto(key) {
  if (key === activeKey.value) return;
  window.location.hash = `#/${key}`;
}
</script>

<template>
  <div class="layout">
    <aside class="sidebar">
      <div class="brand">
        <div class="brand-name">carpet</div>
        <div class="brand-version">{{ versionLabel }}</div>
      </div>

      <nav class="nav">
        <button
          v-for="route in ROUTES"
          :key="route.key"
          type="button"
          :class="{ active: activeKey === route.key }"
          @click="goto(route.key)"
        >
          {{ route.label }}
        </button>
      </nav>

      <div class="sidebar-foot">本地 LLM 网关<br />管理接口仅本机可访问</div>
    </aside>

    <main class="content">
      <component :is="activeComponent" :key="activeKey" />
    </main>

    <ToastHost />
    <ConfirmHost />
  </div>
</template>
