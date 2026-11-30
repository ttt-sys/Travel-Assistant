param([switch] $Build, [ValidateSet('Demo','MySQL','')] [string] $Database = '', [switch] $WithStorage, [switch] $WithMcp, [switch] $WithA2a)
. "$PSScriptRoot/common.ps1"
if ($WithMcp) {
    & "$PSScriptRoot/mcp-local.ps1" -Action start
    & "$PSScriptRoot/mcp-local.ps1" -Action env
}
if ($WithStorage) {
    & "$PSScriptRoot/storage-local.ps1" -Action start
    & "$PSScriptRoot/storage-local.ps1" -Action env
}
$modeFile = Join-Path $RunDirectory 'database-mode.txt'
if (-not $Database) {
    $Database = if (Test-Path -LiteralPath $modeFile) { (Get-Content -Raw -LiteralPath $modeFile).Trim() } else { 'Demo' }
}
if ($Database -notin @('Demo','MySQL')) { throw '数据库模式记录无效，请显式指定 -Database Demo 或 MySQL。' }
if ((Get-OwnedProcess 'backend') -and (Test-Path -LiteralPath $modeFile) -and (Get-Content -Raw -LiteralPath $modeFile).Trim() -ne $Database) {
    throw '切换数据库前请先运行 scripts/stop.ps1。'
}
if ($Database -eq 'MySQL') {
    $env:SPRING_PROFILES_ACTIVE='mysql'
    if (-not $env:DB_PASSWORD) {
        & "$PSScriptRoot/mysql-local.ps1" -Action start
        & "$PSScriptRoot/mysql-local.ps1" -Action env
    }
} else {
    $env:SPRING_PROFILES_ACTIVE='demo'
    Remove-Item Env:DB_URL,Env:DB_USERNAME,Env:DB_PASSWORD -ErrorAction SilentlyContinue
}
if ($Build -or -not (Test-Path (Join-Path $ProjectRoot 'backend/target/travel-copilot-0.1.0.jar')) -or -not (Test-Path (Join-Path $ProjectRoot 'frontend/dist/index.html'))) {
    & "$PSScriptRoot/build.ps1"
}
$java = Join-Path (Get-JavaHome) 'bin/java.exe'
if ($WithA2a) {
    if(Get-OwnedProcess 'backend') { throw '启用A2A前请先运行scripts/stop.ps1，使主服务重新加载配置。' }
    & "$PSScriptRoot/a2a-local.ps1" -Action start
    & "$PSScriptRoot/a2a-local.ps1" -Action env
}
$node = Get-NodeCommand
foreach ($service in @('supplier','backend','frontend')) {
    $existing = Get-OwnedProcess $service
    if ($existing) { Write-Host "$service 已启动，PID $($existing.Id)"; continue }
    $port = if ($service -eq 'supplier') { 8097 } elseif ($service -eq 'backend') { 8096 } else { 5176 }
    $client = [System.Net.Sockets.TcpClient]::new()
    try {
        $connectTask = $client.ConnectAsync('127.0.0.1',$port)
        try { $connected = $connectTask.Wait(500) -and $client.Connected } catch { $connected = $false }
    } finally { $client.Dispose() }
    if ($connected) { throw "端口 $port 已被占用，请先停止占用程序。本脚本不会终止其他项目。" }
    if ($service -eq 'supplier') {
        $process = Start-Process -FilePath $node -ArgumentList 'server.mjs' -WorkingDirectory (Join-Path $ProjectRoot 'supplier') -WindowStyle Hidden -RedirectStandardOutput (Join-Path $RunDirectory 'supplier.log') -RedirectStandardError (Join-Path $RunDirectory 'supplier-error.log') -PassThru
    } elseif ($service -eq 'backend') {
        $process = Start-Process -FilePath $java -ArgumentList '-jar','target/travel-copilot-0.1.0.jar' -WorkingDirectory (Join-Path $ProjectRoot 'backend') -WindowStyle Hidden -RedirectStandardOutput (Join-Path $RunDirectory 'backend.log') -RedirectStandardError (Join-Path $RunDirectory 'backend-error.log') -PassThru
    } else {
        $process = Start-Process -FilePath $node -ArgumentList 'vite-runner.mjs','preview' -WorkingDirectory (Join-Path $ProjectRoot 'frontend') -WindowStyle Hidden -RedirectStandardOutput (Join-Path $RunDirectory 'frontend.log') -RedirectStandardError (Join-Path $RunDirectory 'frontend-error.log') -PassThru
    }
    $executable = if ($service -eq 'backend') { $java } else { $node }
    Save-ProcessRecord $service $process $executable
}
$ready = $false
for ($attempt=0; $attempt -lt 40; $attempt++) {
    try {
        $health = Invoke-RestMethod 'http://127.0.0.1:8096/api/health' -TimeoutSec 2
        $supplierHealth = Invoke-RestMethod 'http://127.0.0.1:8097/health' -TimeoutSec 2
        $ui = Invoke-WebRequest 'http://127.0.0.1:5176' -UseBasicParsing -TimeoutSec 2
        if ($health.status -eq 'UP' -and $supplierHealth.status -eq 'UP' -and $ui.StatusCode -eq 200) { $ready = $true; break }
    } catch { Start-Sleep -Milliseconds 500 }
}
if (-not $ready) { throw '服务未就绪，请查看 .run 中的日志。' }
Set-Content -LiteralPath $modeFile -Value $Database -Encoding UTF8
Write-Host "数据库模式：$Database"
Write-Host '行知差旅已启动：http://127.0.0.1:5176'
Write-Host '停止服务：powershell -File scripts/stop.ps1'
