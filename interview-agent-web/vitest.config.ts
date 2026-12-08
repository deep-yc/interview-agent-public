import { defineConfig } from 'vitest/config'

// 前端单元测试配置（与 vite.config.ts 分开，避免把 test 字段混进构建配置）。
// 目前只测纯逻辑：zustand store 的状态迁移、WSClient 的心跳/重连决策。
// 组件渲染测试等引入 @testing-library/react 后再加。
export default defineConfig({
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.{ts,tsx}'],
    restoreMocks: true,
  },
})
