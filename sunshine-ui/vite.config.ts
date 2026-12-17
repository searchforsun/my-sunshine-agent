import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'
import basicSsl from '@vitejs/plugin-basic-ssl'

export default defineConfig(({ mode }) => {
  // GitHub Pages 项目站须设 VITE_BASE_PATH=/repo-name/；本地 dev 默认 /
  const base = process.env.VITE_BASE_PATH?.replace(/\/?$/, '/') || '/'
  // CI mock E2E 走 mock-server :8001；日常 dev 仍代理 Gateway :8000
  const apiProxyTarget = mode === 'e2e-mock' ? 'http://127.0.0.1:8001' : 'http://127.0.0.1:8000'

  // biz Admin CRUD 直连 biz-simulator :8700（聚合 OA / Finance / HR）
  const bizTarget = process.env.VITE_BIZ_TARGET || 'http://ecs4c16g:8700'
  const minioTarget = process.env.VITE_MINIO_TARGET || 'http://ecs4c16g:9000'
  const mockBizProxy = {
    '/api/biz/finance': {
      target: bizTarget,
      changeOrigin: true,
    },
    '/api/biz/oa': {
      target: bizTarget,
      changeOrigin: true,
    },
    '/api/biz/hr': {
      target: bizTarget,
      changeOrigin: true,
    },
  }

  const gatewayProxy = {
    ...mockBizProxy,
    // MinIO 图片同源代理：https 页面（basicSsl）加载 http 图片会被 mixed-content 拦截，
    // 回显统一转成 /minio-images/<bucket>/<key> 相对路径经此代理取图
    '/minio-images': {
      target: minioTarget,
      changeOrigin: true,
      rewrite: (path: string) => path.replace(/^\/minio-images/, ''),
    },
    '/api': {
      target: apiProxyTarget,
      changeOrigin: true,
      configure: (proxy) => {
        proxy.on('proxyRes', (proxyRes) => {
          const ct = proxyRes.headers['content-type']
          if (typeof ct === 'string' && ct.includes('text/event-stream')) {
            proxyRes.headers['cache-control'] = 'no-cache, no-transform'
            proxyRes.headers['x-accel-buffering'] = 'no'
          }
        })
      },
    },
    '/health': {
      target: 'http://127.0.0.1:8000',
      changeOrigin: true,
    },
    '/v1': {
      target: 'http://127.0.0.1:8000',
      changeOrigin: true,
    },
  }

  return {
    base,
    plugins: [vue(), basicSsl()],
    server: {
      host: '0.0.0.0',
      port: 5173,
      // 允许通过 ecs4c16g 主机名访问（Vite 6 默认拦截非 localhost Host）
      allowedHosts: ['ecs4c16g', 'localhost'],
      proxy: gatewayProxy,
    },
    preview: {
      host: '0.0.0.0',
      port: 5173,
      allowedHosts: ['ecs4c16g', 'localhost'],
      proxy: gatewayProxy,
    },
    optimizeDeps: {
      include: ['markdown-it', 'highlight.js', 'markdown-it-highlightjs', 'markdown-it-task-lists', '@mdit/plugin-katex', 'katex', 'mermaid'],
    },
    // 单测仅收 src；e2e 由 playwright 负责（test:e2e），避免 vitest 误收集 e2e/*.spec.ts
    test: {
      include: ['src/**/*.{test,spec}.ts'],
      exclude: ['e2e/**', 'node_modules/**'],
    },
  }
})
