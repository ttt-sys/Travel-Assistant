param([ValidateSet('start','stop','env')] [string] $Action = 'start')
. "$PSScriptRoot/common.ps1"
$mysqlCommand = Get-Command mysql.exe -ErrorAction Stop
$mysqlBin = Split-Path $mysqlCommand.Source
$mysqld = Join-Path $mysqlBin 'mysqld.exe'
$mysqladmin = Join-Path $mysqlBin 'mysqladmin.exe'
$mysqlData = Join-Path $ProjectRoot '.tools/mysql-data'
$credentialsPath = Join-Path $RunDirectory 'mysql-credentials.json'
$clientConfig = Join-Path $RunDirectory 'mysql-client.cnf'
if ($Action -eq 'env') {
    if (-not (Test-Path -LiteralPath $credentialsPath)) { throw '请先运行 mysql-local.ps1 -Action start' }
    $credentials = Get-Content -Raw -LiteralPath $credentialsPath | ConvertFrom-Json
    $env:DB_USERNAME='travel_dev'
    $env:DB_PASSWORD=$credentials.applicationPassword
    $env:DB_URL='jdbc:mysql://127.0.0.1:13306/travel_copilot?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&characterEncoding=UTF-8'
    return
}
if ($Action -eq 'stop') {
    $ownedProcess = Get-OwnedProcess 'mysql'
    if ($ownedProcess) {
        & $mysqladmin "--defaults-file=$clientConfig" shutdown
        Assert-NativeSuccess '关闭项目独立 MySQL'
        if (-not $ownedProcess.WaitForExit(10000)) { throw 'MySQL 未按时关闭，请检查日志。' }
        Remove-Item -LiteralPath (Join-Path $RunDirectory 'mysql.json')
    }
    return
}
if (Get-OwnedProcess 'mysql') { Write-Host '项目独立 MySQL 已启动，端口 13306。'; return }
$client = [System.Net.Sockets.TcpClient]::new()
try {
    try { $task=$client.ConnectAsync('127.0.0.1',13306); $occupied=$task.Wait(300) -and $client.Connected } catch { $occupied=$false }
} finally { $client.Dispose() }
if ($occupied) { throw '端口13306已占用，本脚本不会操作未知 MySQL 实例。' }
New-Item -ItemType Directory -Path $mysqlData -Force | Out-Null
if (-not (Test-Path -LiteralPath (Join-Path $mysqlData 'mysql'))) {
    & $mysqld --no-defaults --initialize-insecure "--basedir=$(Split-Path $mysqlBin)" "--datadir=$mysqlData" --console
    Assert-NativeSuccess '初始化独立 MySQL'
}
if (-not (Test-Path -LiteralPath $credentialsPath)) {
    @{ rootPassword=[guid]::NewGuid().ToString('N'); applicationPassword=[guid]::NewGuid().ToString('N'); testPassword=[guid]::NewGuid().ToString('N') } |
        ConvertTo-Json | Set-Content -LiteralPath $credentialsPath -Encoding UTF8
}
$credentials=Get-Content -Raw -LiteralPath $credentialsPath | ConvertFrom-Json
$initFile=Join-Path $RunDirectory 'mysql-bootstrap.sql'
$bootstrap=@"
ALTER USER 'root'@'localhost' IDENTIFIED BY '$($credentials.rootPassword)';
CREATE DATABASE IF NOT EXISTS travel_copilot CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs;
CREATE DATABASE IF NOT EXISTS travel_copilot_test CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs;
CREATE USER IF NOT EXISTS 'travel_dev'@'localhost' IDENTIFIED BY '$($credentials.applicationPassword)';
CREATE USER IF NOT EXISTS 'travel_test'@'localhost' IDENTIFIED BY '$($credentials.testPassword)';
GRANT ALL ON travel_copilot.* TO 'travel_dev'@'localhost';
GRANT ALL ON travel_copilot_test.* TO 'travel_test'@'localhost';
"@
[System.IO.File]::WriteAllText($initFile,$bootstrap,[System.Text.UTF8Encoding]::new($false))
[System.IO.File]::WriteAllText($clientConfig,"[client]`nhost=127.0.0.1`nport=13306`nuser=root`npassword=$($credentials.rootPassword)`n",[System.Text.UTF8Encoding]::new($false))
$mysqlArguments=@('--no-defaults',"`"--basedir=$(Split-Path $mysqlBin)`"","`"--datadir=$mysqlData`"",'--bind-address=127.0.0.1','--port=13306','--mysqlx=0',"`"--init-file=$initFile`"",'--console')
$process=Start-Process -FilePath $mysqld -ArgumentList $mysqlArguments -WindowStyle Hidden -RedirectStandardOutput (Join-Path $RunDirectory 'mysql.log') -RedirectStandardError (Join-Path $RunDirectory 'mysql-error.log') -PassThru
Save-ProcessRecord 'mysql' $process $mysqld
$ready=$false
for($attempt=0;$attempt -lt 40;$attempt++) {
    # Windows PowerShell 5.1将尚未就绪时的原生stderr提升为RemoteException；只在就绪轮询内处理。
    try {
        & $mysqladmin "--defaults-file=$clientConfig" ping 2>$null | Out-Null
        $pingReady = $LASTEXITCODE -eq 0
    } catch [System.Management.Automation.RemoteException] { $pingReady = $false }
    if($pingReady) { $ready=$true;break }
    if($process.HasExited) { break }
    Start-Sleep -Milliseconds 500
}
if(-not $ready) { throw '独立MySQL未就绪，请检查.run/mysql-error.log。' }
Remove-Item -LiteralPath $initFile
Write-Host '项目独立 MySQL 已启动：127.0.0.1:13306；数据和随机开发凭据仅存本项目。'
