import childProcess from 'node:child_process'
import { syncBuiltinESMExports } from 'node:module'

// Windows 受限执行环境可能同步拒绝 Vite 的可选 `net use` 探测。
// 仅将该探测的同步异常交回原回调；不伪造映射、不抑制构建或业务错误。
const originalExec = childProcess.exec
childProcess.exec = function (command, ...args) {
  try {
    return originalExec.call(this, command, ...args)
  } catch (error) {
    const callback = args.at(-1)
    if (command !== 'net use' || error.code !== 'EPERM' || typeof callback !== 'function')
      throw error
    queueMicrotask(() => callback(error, '', ''))
    return undefined
  }
}
syncBuiltinESMExports()
const { createServer, build, preview } = await import('vite')
const action = process.argv[2] ?? 'dev'
if (action === 'build') await build()
else if (action === 'preview') {
  const server = await preview({ preview: { host: '127.0.0.1', port: 5176, strictPort: true } })
  server.printUrls()
} else {
  const server = await createServer({ server: { host: '127.0.0.1', port: 5176, strictPort: true } })
  await server.listen()
  server.printUrls()
}
