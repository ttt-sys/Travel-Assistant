param([ValidateSet('start','stop','env')] [string] $Action='start', [switch] $PauseWorker)
. "$PSScriptRoot/common.ps1"
$settingsPath=Join-Path $RunDirectory 'a2a-local.json'
if (-not (Test-Path -LiteralPath $settingsPath)) {
    if ($Action -eq 'stop') { return }
    if ($Action -ne 'start') { throw '请先运行 a2a-local.ps1 -Action start。' }
    $random=[Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $secrets=@{}
        foreach($name in @('serviceToken','signingKey','storePassword')) {
            $bytes=New-Object byte[] 32
            $random.GetBytes($bytes)
            $secrets[$name]=[Convert]::ToBase64String($bytes)
        }
        $secrets | ConvertTo-Json | Set-Content -LiteralPath $settingsPath -Encoding UTF8
    } finally { $random.Dispose() }
}
$settings=Get-Content -LiteralPath $settingsPath -Raw | ConvertFrom-Json
if ($Action -eq 'env') {
    $env:A2A_SERVICE_TOKEN=$settings.serviceToken
    $env:A2A_SIGNING_KEY=$settings.signingKey
    $env:A2A_EXPENSE_URL='http://127.0.0.1:8101'
    return
}
$owned=Get-OwnedProcess 'expense-agent'
if ($Action -eq 'stop') {
    if ($owned) {
        Stop-Process -Id $owned.Id
        if(-not $owned.WaitForExit(10000)) { throw '独立报销服务未按时停止。' }
    }
    $record=Join-Path $RunDirectory 'expense-agent.json'
    if(Test-Path -LiteralPath $record) { Remove-Item -LiteralPath $record }
    return
}
if ($owned) { Write-Host '独立报销服务已启动。'; return }
$jar=Join-Path $ProjectRoot 'expense-agent/target/expense-agent-0.1.0.jar'
if(-not (Test-Path -LiteralPath $jar)) { throw '请先运行 scripts/build.ps1 构建独立报销服务。' }
$client=[System.Net.Sockets.TcpClient]::new()
try {
    try { $connected=$client.ConnectAsync('127.0.0.1',8101).Wait(500) -and $client.Connected } catch { $connected=$false }
    if($connected) { throw '端口8101已占用，不操作未知进程。' }
} finally { $client.Dispose() }
$java=Join-Path (Get-JavaHome) 'bin/java.exe'
# 仅继承Java运行环境及自己的凭据，避免带入主服务数据库、模型和存储密钥。
$saved=@{}
$allowed=@('SystemRoot','windir','SystemDrive','ComSpec','PATH','PATHEXT','TEMP','TMP','USERPROFILE','APPDATA','LOCALAPPDATA','PROGRAMDATA','OS','PROCESSOR_ARCHITECTURE','NUMBER_OF_PROCESSORS')
foreach($entry in Get-ChildItem Env:) {
    if($entry.Name -notin $allowed) {
        $saved[$entry.Name]=$entry.Value
        [Environment]::SetEnvironmentVariable($entry.Name,$null,'Process')
    }
}
try {
    $env:A2A_SERVICE_TOKEN=$settings.serviceToken
    $env:A2A_SIGNING_KEY=$settings.signingKey
    $env:A2A_STORE_PASSWORD=$settings.storePassword
    $env:A2A_REMOTE_WORKER_ENABLED=if($PauseWorker){'false'}else{'true'}
    $process=Start-Process -FilePath $java -ArgumentList '-jar','target/expense-agent-0.1.0.jar' -WorkingDirectory (Join-Path $ProjectRoot 'expense-agent') -WindowStyle Hidden -RedirectStandardOutput (Join-Path $RunDirectory 'expense-agent.log') -RedirectStandardError (Join-Path $RunDirectory 'expense-agent-error.log') -PassThru
    Save-ProcessRecord 'expense-agent' $process $java
} finally {
    foreach($name in @('A2A_SERVICE_TOKEN','A2A_SIGNING_KEY','A2A_STORE_PASSWORD','A2A_REMOTE_WORKER_ENABLED')) { [Environment]::SetEnvironmentVariable($name,$null,'Process') }
    foreach($name in $saved.Keys) { [Environment]::SetEnvironmentVariable($name,$saved[$name],'Process') }
}
$ready=$false
for($attempt=0;$attempt -lt 40;$attempt++) {
    try {
        $health=Invoke-RestMethod 'http://127.0.0.1:8101/health' -TimeoutSec 2
        if($health.service -eq 'expense-agent') { $ready=$true; break }
    } catch { $ready=$false }
    Start-Sleep -Milliseconds 300
}
if(-not $ready) { throw '独立报销服务未就绪，请检查.run/expense-agent日志。' }
Write-Host '独立Java报销服务已启动（8101），DEMO规则核对。'
