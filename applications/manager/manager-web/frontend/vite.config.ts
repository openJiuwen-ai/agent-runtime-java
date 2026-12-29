import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import path from 'path'

export default defineConfig(() => {
  const envDir = path.resolve(__dirname, '..')
  const managerTarget = process.env.MANAGER_WEB_PROXY_TARGET || 'http://127.0.0.1:8765'
  const gatewayHttpTarget =
    process.env.MANAGER_WEB_GATEWAY_HTTP_TARGET || 'http://127.0.0.1:19002'
  const gatewayWsTarget =
    process.env.MANAGER_WEB_GATEWAY_WS_TARGET || 'http://127.0.0.1:19000'

  const eeDocsRoot = path.resolve(__dirname, '../../../docs/jiuwenswarm-ee')

  return {
    envDir,
    // SSR tests create configFile:false servers using Vite's default cache.
    // Keep the live app's optimized dependencies separate from those servers.
    cacheDir: path.resolve(__dirname, 'node_modules/.vite-manager-dev'),
    plugins: [react()],
    resolve: {
      alias: {
        '@': path.resolve(__dirname, './src'),
      },
    },
    server: {
      port: 5273,
      strictPort: true,
      // 允许开发态读取仓库根 docs/jiuwenswarm-ee（位于 manager_web 之外）
      fs: {
        allow: [path.resolve(__dirname), eeDocsRoot],
      },
      // Both management and identity requests go through Manager Server.
      // /chat、/ws、/gateway-api 等用户面路由由独立 User Web 提供，管理面开发代理不再转发。
      // proxy target 统一读 MANAGER_WEB_*（与生产 manager-web 入口同一套 env）
      proxy: {
        '/gateway-api': {
          target: gatewayHttpTarget,
          changeOrigin: true,
          timeout: 0,
          proxyTimeout: 0,
          rewrite: (requestPath) => requestPath.replace(/^\/gateway-api/, '/api'),
        },
        '/file-api': { target: gatewayHttpTarget, changeOrigin: true },
        '/share-api': { target: gatewayHttpTarget, changeOrigin: true },
        '/ws': { target: gatewayWsTarget, ws: true, changeOrigin: true },
        '/manager-api': {
          target: managerTarget,
          changeOrigin: true,
          rewrite: (requestPath) => requestPath.replace(/^\/manager-api/, '/api'),
        },
        '/api': { target: managerTarget, changeOrigin: true },
        '/idp': { target: managerTarget, changeOrigin: true },
      },
    },
  }
})
