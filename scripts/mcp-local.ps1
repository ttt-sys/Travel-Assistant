param([ValidateSet('start','stop','env')] [string] $Action='start')
. "$PSScriptRoot/common.ps1"
$settingsPath=Join-Path $RunDirectory 'mcp-local.json'
if (-not (Test-Path -LiteralPath $settingsPath)) {
    if ($Action -eq 'stop') { return }
    if ($Action -ne 'start') { throw '请先运行mcp-local.ps1 -Action start。' }
    @{weatherToken=[guid]::NewGuid().ToString('N'); policyToken=[guid]::NewGuid().ToString('N')} |
        ConvertTo-Json | Set-Content -LiteralPath $settingsPath -Encoding UTF8
}
$settings=Get-Content -LiteralPath $settingsPath -Raw | ConvertFrom-Json
if ($Action -eq 'env') {
    $env:MCP_WEATHER_TOKEN=$settings.weatherToken
    $env:MCP_POLICY_TOKEN=$settings.policyToken
    return
}
foreach ($kind in @('weather','policy')) {
    $name="mcp-$kind"
    $owned=Get-OwnedProcess $name
    if ($Action -eq 'stop') {
        if ($owned) { Stop-Process -Id $owned.Id; if(-not $owned.WaitForExit(10000)) { throw "$name 未按时停止。" } }
        $record=Join-Path $RunDirectory "$name.json"
        if(Test-Path -LiteralPath $record) { Remove-Item -LiteralPath $record }
        continue
    }
    if($owned) { continue }
    if(-not (Test-Path -LiteralPath (Join-Path $ProjectRoot 'mcp/node_modules/@modelcontextprotocol/server/package.json'))) {
        throw '缺少MCP依赖，请在mcp目录执行npm ci。'
    }
    $port=if($kind -eq 'weather') {8098} else {8099}
    $client=[System.Net.Sockets.TcpClient]::new()
    try {
        try { $connected=$client.ConnectAsync('127.0.0.1',$port).Wait(500) -and $client.Connected } catch { $connected=$false }
        if($connected) { throw "端口$port已占用，不操作未知进程。" }
    } finally { $client.Dispose() }
    $previousKind=$env:MCP_SERVICE; $previousToken=$env:MCP_SERVICE_TOKEN
    try {
        $env:MCP_SERVICE=$kind
        $env:MCP_SERVICE_TOKEN=if($kind -eq 'weather') {$settings.weatherToken} else {$settings.policyToken}
        $node=Get-NodeCommand
        $process=Start-Process -FilePath $node -ArgumentList 'server.mjs' -WorkingDirectory (Join-Path $ProjectRoot 'mcp') -WindowStyle Hidden -RedirectStandardOutput (Join-Path $RunDirectory "$name.log") -RedirectStandardError (Join-Path $RunDirectory "$name-error.log") -PassThru
        Save-ProcessRecord $name $process $node
    } finally { $env:MCP_SERVICE=$previousKind; $env:MCP_SERVICE_TOKEN=$previousToken }
}
if($Action -eq 'stop') { return }
$ready=$false
for($attempt=0;$attempt -lt 30;$attempt++) {
    try {
        $weather=Invoke-RestMethod 'http://127.0.0.1:8098/health' -TimeoutSec 2
        $policy=Invoke-RestMethod 'http://127.0.0.1:8099/health' -TimeoutSec 2
        if($weather.service -eq 'weather' -and $policy.service -eq 'policy') { $ready=$true; break }
    } catch { $ready=$false }
    Start-Sleep -Milliseconds 300
}
if(-not $ready) { throw '独立MCP服务未就绪，请检查.run/mcp-*日志。' }
Write-Host '项目天气/制度MCP服务已启动（8098/8099）；模拟数据，本机认证。'
