/// <reference types="vitest/config" />
import { fileURLToPath, URL } from 'node:url'
import { defineConfig, searchForWorkspaceRoot } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) },
  },
  server: {
    port: 5173,
    // 设备的 HTTP 上报由 transport 接收，其余接口由 server 处理（与部署时的 nginx 一致）
    proxy: {
      '/api/v1/device-data': process.env.VITE_INGEST_TARGET ?? 'http://localhost:8081',
      '/api': process.env.VITE_API_TARGET ?? 'http://localhost:8080',
    },
    // 接入中心在构建时导入仓库 docs/ 下的两份接入文档与示意图（?raw / ?url），它们在前端工程目录之外；
    // 在缺省可访问范围之外只放开 docs/ 目录（开发服务器与 Vitest 都按此限制读取文件）
    fs: { allow: [searchForWorkspaceRoot(process.cwd()), fileURLToPath(new URL('../docs', import.meta.url))] },
  },
  test: {
    environment: 'jsdom',
    setupFiles: ['src/test/setup.ts'],
  },
})
