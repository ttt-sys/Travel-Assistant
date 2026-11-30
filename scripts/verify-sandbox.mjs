import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomUUID } from 'node:crypto'

// 只能在已配置 Docker 的机器上显式运行。所有故障探针都在受限容器内执行，绝不回退宿主机。
const image = process.env.ANALYSIS_SANDBOX_IMAGE || 'travel-report-worker:1'
assert.match(image, /^[a-z0-9][a-z0-9./:@_-]{0,200}$/)
const run = (args, input = '', limit = 65536, timeoutMs = 30000) =>
  new Promise((resolve, reject) => {
    const child = spawn('docker', args, { stdio: ['pipe', 'pipe', 'ignore'], windowsHide: true })
    let output = '',
      exceeded = false,
      timedOut = false
    const timer = setTimeout(() => {
      timedOut = true
      child.kill()
    }, timeoutMs)
    child.stdout.on('data', (chunk) => {
      if (Buffer.byteLength(output) + chunk.length > limit) {
        exceeded = true
        child.kill()
      } else output += chunk.toString('utf8')
    })
    child.stdin.on('error', () => {
      /* 子进程拒绝输入时以退出状态判定，不伪造成功。 */
    })
    child.once('error', (error) => {
      clearTimeout(timer)
      reject(error)
    })
    child.once('close', (code) => {
      clearTimeout(timer)
      resolve({ code, output, exceeded, timedOut })
    })
    child.stdin.end(input)
  })
const info = await run(['info', '--format', '{{.OSType}}'], '', 1024, 5000)
assert.equal(info.code, 0, 'Docker 不可用；未执行容器隔离验收')
assert.equal(info.output.trim(), 'linux', '需要 Linux 容器环境')
async function container(code, input = '', limit = 65536) {
  const name = `travel-analysis-${randomUUID()}`
  const flags = [
    'run',
    '--rm',
    '--pull=never',
    '--name',
    name,
    '--network=none',
    '--read-only',
    '--user=65532:65532',
    '--cap-drop=ALL',
    '--security-opt=no-new-privileges',
    '--pids-limit=32',
    '--cpus=0.5',
    '--memory=128m',
    '--memory-swap=128m',
    '--ulimit',
    'fsize=131072:131072',
    '--ulimit',
    'cpu=10:10',
    '--tmpfs',
    '/work:rw,noexec,nosuid,nodev,size=1m,uid=65532,gid=65532,mode=700',
    '--workdir=/work',
    '-i',
  ]
  try {
    return await run(
      code ? [...flags, '--entrypoint=node', image, '-e', code] : [...flags, image],
      input,
      limit,
    )
  } finally {
    await run(['rm', '-f', name], '', 1024, 5000)
  }
}
const executionId = randomUUID()
const result = await container(
  null,
  JSON.stringify({
    executionId,
    snapshot: {
      kind: 'BUDGET_COMPARISON',
      budgetCents: 10000,
      entries: [{ label: '方案A', amountCents: 8000 }],
    },
  }),
)
assert.equal(result.code, 0)
assert.deepEqual(JSON.parse(result.output), {
  executionId,
  rows: [{ label: '方案A', amountCents: 8000, remainingCents: 2000 }],
})
console.log('PASS: 固定模板正常输出')
const boundary = await container(`
  const fs=require('node:fs'), assert=require('node:assert/strict');
  assert.equal(process.getuid(),65532);
  for(const path of ['/work/../escape','/app/injected']) assert.throws(()=>fs.writeFileSync(path,'x'));
  assert.equal(fs.existsSync('/var/run/docker.sock'),false);
  fs.writeFileSync('/work/allowed','ok');assert.equal(fs.readFileSync('/work/allowed','utf8'),'ok');
  fetch('http://1.1.1.1',{signal:AbortSignal.timeout(1500)}).then(()=>process.exit(2)).catch(()=>console.log('isolated'));
`)
assert.equal(boundary.code, 0)
assert.match(boundary.output, /isolated/)
console.log('PASS: 非 root、只读根目录、路径越界写入、无 Docker socket、外网连接阻断')
const fileLimit = await container(
  "require('node:fs').writeFileSync('/work/large',Buffer.alloc(262144))",
)
assert.notEqual(fileLimit.code, 0)
console.log('PASS: 文件大小限制')
const outputLimit = await container("process.stdout.write('x'.repeat(131072))")
assert.equal(outputLimit.exceeded, true)
console.log('PASS: 接收端输出大小限制（此项验证脚本接收边界，Java 边界另有契约测试）')
const loop = await container('while(true) {}')
assert.ok(loop.code !== 0 || loop.timedOut)
console.log('PASS: 死循环受 CPU/墙钟限制终止')
const memory = await container(
  'const bytes=Buffer.alloc(256*1024*1024,1); console.log(bytes.length)',
)
assert.notEqual(memory.code, 0)
console.log('PASS: 超额内存请求失败')
console.log(
  'PASS: 容器探针完成；仍需运行 verify-analysis.mjs --container 验证 Java → 容器 → 下载闭环',
)
