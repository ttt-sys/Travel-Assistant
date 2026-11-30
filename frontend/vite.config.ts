import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { cpSync, mkdirSync } from 'node:fs'
import { resolve } from 'node:path'
export default defineConfig({
  plugins: [
    vue(),
    {
      name: 'local-pdf-assets',
      // 开发与生产均从本机依赖生成字体/CMap/解码资源，不向第三方CDN传递凭证内容。
      configResolved(config) {
        const source = resolve(config.root, 'node_modules/pdfjs-dist')
        const target = resolve(config.root, 'public/pdf-assets')
        mkdirSync(target, { recursive: true })
        for (const directory of ['cmaps', 'standard_fonts', 'wasm', 'iccs'])
          cpSync(resolve(source, directory), resolve(target, directory), { recursive: true })
        cpSync(resolve(source, 'LICENSE'), resolve(target, 'LICENSE'))
      },
    },
  ],
  server: { proxy: { '/api': 'http://127.0.0.1:8096' } },
  preview: { proxy: { '/api': 'http://127.0.0.1:8096' } },
})
