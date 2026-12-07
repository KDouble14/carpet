import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';

// 后端固定在本机 8787（application.yml 里的 server.port）
const BACKEND = 'http://127.0.0.1:8787';

// 开发 / 预览共用同一套代理。
// 注意：刻意不改写 Host（changeOrigin: false，也是默认值）。
// 管理接口会校验 Origin === scheme://Host（防跨站调用），代理一旦把 Host 改成
// 127.0.0.1:8787，浏览器带来的 Origin（http://localhost:5173）就对不上，全部 403。
const proxy = {
  '/api': { target: BACKEND, changeOrigin: false },
  '/v1': { target: BACKEND, changeOrigin: false },

  // 概览页要读 GET / 的服务信息，但开发服务器自己占着 /，
  // 所以只在开发 / 预览时多开一个别名指向后端根路径；生产构建里 api.js 直接请求 /。
  '/__carpet/status': {
    target: BACKEND,
    changeOrigin: false,
    rewrite: (path) => path.replace(/^\/__carpet\/status/, '/'),
  },
};

export default defineConfig({
  plugins: [vue()],

  // 管理台挂在 /admin/ 下，构建产物由 Spring Boot 当静态资源提供（同源，不需要 CORS）
  base: '/admin/',

  build: {
    // 直接落到 Java 侧的静态资源目录，打包时跟着 jar 一起走
    outDir: '../src/main/resources/static/admin',
    emptyOutDir: true,
  },

  server: {
    port: 5173,
    proxy,
  },

  preview: {
    port: 4173,
    proxy,
  },
});
