. "$PSScriptRoot/common.ps1"
$env:JAVA_HOME = Get-JavaHome
$maven = Get-MavenCommand
$node = Get-NodeCommand
Push-Location (Join-Path $ProjectRoot 'expense-agent')
try {
    & $maven "-Dmaven.repo.local=$ProjectRoot/.tools/m2" '-DforkCount=0' clean package
    Assert-NativeSuccess '独立Java报销Agent编译与协议测试'
} finally { Pop-Location }
$testEnvironment=@{}
foreach($name in @('TEST_DB_URL','TEST_DB_USERNAME','TEST_DB_PASSWORD')) {
    $testEnvironment[$name]=[Environment]::GetEnvironmentVariable($name,'Process')
    [Environment]::SetEnvironmentVariable($name,$null,'Process')
}
Push-Location (Join-Path $ProjectRoot 'backend')
try {
    # 单 JVM 测试避免部分 Windows 受限环境的 Surefire 管道问题，不跳过任何测试。
    & $maven "-Dmaven.repo.local=$ProjectRoot/.tools/m2" '-DforkCount=0' '-Dspring.profiles.active=demo' '-Dtravel.agent.worker-enabled=false' '-Dtravel.fulfillment.worker-enabled=false' '-Dtravel.coordination.worker-enabled=false' '-Dtravel.a2a.worker-enabled=false' '-Dtravel.a2a.token=' '-Dtravel.a2a.signing-key=' clean package
    Assert-NativeSuccess 'Java 编译与测试'
} finally {
    Pop-Location
    foreach($name in $testEnvironment.Keys) { [Environment]::SetEnvironmentVariable($name,$testEnvironment[$name],'Process') }
}
Push-Location (Join-Path $ProjectRoot 'frontend')
try {
    if (-not (Test-Path 'node_modules/vue')) {
        & npm.cmd ci --ignore-scripts --no-fund --no-audit --cache "$ProjectRoot/.tools/npm-cache"
        Assert-NativeSuccess '前端依赖安装'
    }
    & $node node_modules/vue-tsc/bin/vue-tsc.js --noEmit
    Assert-NativeSuccess 'TypeScript 检查'
    & $node vite-runner.mjs build
    Assert-NativeSuccess 'Vue 构建'
} finally { Pop-Location }
Write-Host 'Java 测试与前端构建完成。'
