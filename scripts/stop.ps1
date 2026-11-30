param([switch] $IncludeDatabase, [switch] $IncludeStorage, [switch] $IncludeMcp, [switch] $IncludeA2a)
. "$PSScriptRoot/common.ps1"
foreach ($service in @('frontend','backend','supplier')) {
    $ownedProcess = Get-OwnedProcess $service
    if ($ownedProcess) {
        Stop-Process -Id $ownedProcess.Id
        if (-not $ownedProcess.WaitForExit(5000)) { throw "$service 未在 5 秒内退出，请检查进程。" }
        Write-Host "已停止本项目 $service，PID $($ownedProcess.Id)"
    }
    $recordPath = Join-Path $RunDirectory "$service.json"
    if (Test-Path -LiteralPath $recordPath) { Remove-Item -LiteralPath $recordPath }
}

if ($IncludeDatabase) { & "$PSScriptRoot/mysql-local.ps1" -Action stop }

if ($IncludeStorage) { & "$PSScriptRoot/storage-local.ps1" -Action stop }
if ($IncludeMcp) { & "$PSScriptRoot/mcp-local.ps1" -Action stop }
if ($IncludeA2a) { & "$PSScriptRoot/a2a-local.ps1" -Action stop }
