import path from 'node:path'
import { readFileSync } from 'node:fs'
import { configDefaults, defineConfig } from 'vitest/config'
import react from '@vitejs/plugin-react'
import { recoverEmptySrcModules } from './vite.recover-empty-plugin'

const studioVersion = JSON.parse(readFileSync(new URL('./package.json', import.meta.url), 'utf8')).version as string

export default defineConfig({
  plugins: [react(), recoverEmptySrcModules()],
  define: { __STUDIO_VERSION__: JSON.stringify(studioVersion) },
  resolve: {
    alias: {
      '@': path.resolve(__dirname, './src'),
    },
  },
  server: {
    host: '127.0.0.1',
    // 等文件写完再触发 HMR，避免读到半截/空文件
    watch: {
      awaitWriteFinish: {
        stabilityThreshold: 300,
        pollInterval: 100,
      },
    },
    proxy: {
      '/api': {
        target: process.env.API_PROXY_TARGET || 'http://127.0.0.1:8080',
        changeOrigin: false,
      },
      '/ws': {
        target: process.env.API_PROXY_TARGET || 'http://127.0.0.1:8080',
        changeOrigin: false,
        ws: true,
      },
      '/ide': {
        target: process.env.API_PROXY_TARGET || 'http://127.0.0.1:8080',
        // 保留浏览器原始 Host 与 Origin，对齐后端 IdeOriginPolicy 的同源严格校验。
        changeOrigin: false,
        ws: true,
      },
    },
  },
  test: {
    exclude: [...configDefaults.exclude, 'scripts/tests/**'],
    environment: 'jsdom',
    setupFiles: ['./src/test-setup.ts'],
    coverage: {
      reporter: ['text', 'html'],
      include: ['src/**/*.{ts,tsx}'],
      exclude: ['src/main.tsx', 'src/test-setup.ts'],
      thresholds: {
        lines: 80,
        functions: 80,
        branches: 80,
        statements: 80,
      },
    },
  },
})
