import { Worker, isMainThread, parentPort, workerData } from 'node:worker_threads'
import { writeFile, readFile } from 'node:fs/promises'
import { generateReport } from './report.mjs'

// 父进程守卫在业务线程死循环时仍可退出；Java 调度器失联也不会无限保留计算容器。
if (isMainThread) {
  const deadline = setTimeout(() => process.exit(124), 20000)
  let bytes = 0
  const chunks = []
  for await (const chunk of process.stdin) {
    bytes += chunk.length
    if (bytes > 16384) process.exit(65)
    chunks.push(chunk)
  }
  const worker = new Worker(new URL(import.meta.url), {
    workerData: Buffer.concat(chunks).toString('utf8'),
    resourceLimits: { maxOldGenerationSizeMb: 32 },
  })
  worker.once('message', (result) => {
    process.stdout.write(result, () => {
      clearTimeout(deadline)
      process.exit(0)
    })
  })
  worker.once('error', () => process.exit(70))
  worker.once('exit', (code) => {
    if (code !== 0) process.exit(70)
  })
} else {
  const result = JSON.stringify(generateReport(JSON.parse(workerData)))
  if (Buffer.byteLength(result) > 65536) throw new Error('OUTPUT_LIMIT')
  // 唯一允许的路径为只在本次容器生命周期内存在的 tmpfs，不接收用户文件路径。
  await writeFile('/work/report.json', result, { flag: 'wx', mode: 0o600 })
  parentPort.postMessage(await readFile('/work/report.json', 'utf8'))
}
