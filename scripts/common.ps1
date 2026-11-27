$ErrorActionPreference = 'Stop'
$ProjectRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$RunDirectory = Join-Path $ProjectRoot '.run'
New-Item -ItemType Directory -Path $RunDirectory -Force | Out-Null

function Get-JavaHome {
    # 本项目内的可移植 JDK 优先；其他机器可通过 JAVA_HOME 指定 Java 21。
    $portable = Join-Path $ProjectRoot '.tools/jdk21'
    if (Test-Path -LiteralPath (Join-Path $portable 'bin/java.exe')) { return $portable }
    if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/java.exe'))) { return $env:JAVA_HOME }
    throw '请安装 Java 21 并设置 JAVA_HOME，或将 JDK 放入 .tools/jdk21。'
}

function Get-MavenCommand {
    $command = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($command) { return $command.Source }
    throw '未找到 Maven。请安装 Maven 3.6.3 或更高版本并加入 PATH。'
}

function Get-NodeCommand {
    $command = Get-Command node.exe -ErrorAction SilentlyContinue
    if ($command) { return $command.Source }
    throw '未找到 Node.js。请安装 Node.js 22.12+ 或 24.x。'
}

function Assert-NativeSuccess([string] $Description) {
    if ($LASTEXITCODE -ne 0) { throw "$Description 失败，退出码 $LASTEXITCODE" }
}

function Save-ProcessRecord([string] $Name, [System.Diagnostics.Process] $Process, [string] $Executable) {
    $Process.Refresh()
    # 刚创建的进程模块信息可能尚不可读，因此保存启动时已解析的可执行路径。
    @{ pid=$Process.Id; startedAt=$Process.StartTime.ToUniversalTime().ToString('o'); executable=[System.IO.Path]::GetFullPath($Executable); project=$ProjectRoot } |
        ConvertTo-Json | Set-Content -LiteralPath (Join-Path $RunDirectory "$Name.json") -Encoding UTF8
}

function Get-OwnedProcess([string] $Name) {
    $recordPath = Join-Path $RunDirectory "$Name.json"
    if (-not (Test-Path -LiteralPath $recordPath)) { return $null }
    $record = Get-Content -Raw -LiteralPath $recordPath | ConvertFrom-Json
    if ($record.project -ne $ProjectRoot) { throw '进程记录不属于当前项目，拒绝操作。' }
    $ownedProcess = Get-Process -Id $record.pid -ErrorAction SilentlyContinue
    # 受限环境可能返回进程但隐藏 Path。不能把“无法核验”当作“已退出”，否则 stop 会丢失管理记录。
    if ($ownedProcess -and -not $ownedProcess.Path) { throw "无法读取 $Name 进程路径，请在有进程查询权限的终端重试；已保留进程记录。" }
    # PowerShell 7 会把 JSON ISO 日期自动解析为 DateTime，5.1 保留字符串，统一按 UTC ticks 比较。
    # Windows 接受混合斜杠；规范化后仍同时核对 PID、创建时间和完整可执行路径。
    $recordStartedAt = ([datetime]$record.startedAt).ToUniversalTime()
    if ($ownedProcess -and $ownedProcess.StartTime.ToUniversalTime().Ticks -eq $recordStartedAt.Ticks -and [System.IO.Path]::GetFullPath($ownedProcess.Path) -eq [System.IO.Path]::GetFullPath($record.executable)) { return $ownedProcess }
    return $null
}
