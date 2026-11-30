param(
    [ValidateSet('start','stop','env')] [string] $Action = 'start',
    [string] $RedisExecutable = '',
    [string] $MinioExecutable = ''
)
. "$PSScriptRoot/common.ps1"
$settingsFile = Join-Path $RunDirectory 'storage-local.json'
if (-not (Test-Path -LiteralPath $settingsFile)) {
    if ($Action -ne 'start' -or -not $RedisExecutable -or -not $MinioExecutable) {
        throw '首次启动需提供 -RedisExecutable 和 -MinioExecutable，均使用本机可信可执行文件的绝对路径。'
    }
    foreach ($executable in @($RedisExecutable, $MinioExecutable)) {
        if (-not [System.IO.Path]::IsPathRooted($executable) -or -not (Test-Path -LiteralPath $executable -PathType Leaf)) { throw '存储可执行文件路径无效。' }
    }
    @{
        redisExecutable=[System.IO.Path]::GetFullPath($RedisExecutable)
        minioExecutable=[System.IO.Path]::GetFullPath($MinioExecutable)
        redisPassword=[guid]::NewGuid().ToString('N')
        accessKey='travel'+[guid]::NewGuid().ToString('N').Substring(0,16)
        secretKey=[guid]::NewGuid().ToString('N')+[guid]::NewGuid().ToString('N')
    } | ConvertTo-Json | Set-Content -LiteralPath $settingsFile -Encoding UTF8
}
$settings = Get-Content -Raw -LiteralPath $settingsFile | ConvertFrom-Json
if ($Action -eq 'env') {
    $env:CONTEXT_REDIS_ENABLED='true'
    $env:REDIS_HOST='127.0.0.1'
    $env:REDIS_PORT='16379'
    $env:REDIS_PASSWORD=$settings.redisPassword
    $env:TOOL_RESULT_STORE='S3'
    $env:TOOL_RESULT_S3_ENDPOINT='http://127.0.0.1:19000'
    $env:TOOL_RESULT_S3_ACCESS_KEY=$settings.accessKey
    $env:TOOL_RESULT_S3_SECRET_KEY=$settings.secretKey
    $env:TOOL_RESULT_S3_BUCKET='travel-tool-results'
    $env:TOOL_RESULT_S3_CREATE_BUCKET='true'
    return
}
if ($Action -eq 'stop') {
    foreach ($name in @('context-redis','tool-minio')) {
        $owned = Get-OwnedProcess $name
        if ($owned) {
            Stop-Process -Id $owned.Id
            if (-not $owned.WaitForExit(10000)) { throw "$name 未按时停止。" }
        }
        $record = Join-Path $RunDirectory "$name.json"
        if (Test-Path -LiteralPath $record) { Remove-Item -LiteralPath $record }
    }
    return
}
function Assert-StoragePortFree([int] $Port) {
    $client = [System.Net.Sockets.TcpClient]::new()
    try {
        try { $connect=$client.ConnectAsync('127.0.0.1',$Port); $occupied=$connect.Wait(500) -and $client.Connected } catch { $occupied=$false }
        if ($occupied) { throw "端口 $Port 已被占用，不操作未知存储实例。" }
    } finally { $client.Dispose() }
}
if (-not (Get-OwnedProcess 'context-redis')) {
    Assert-StoragePortFree 16379
    $redisDirectory = Join-Path $ProjectRoot '.tools/context-redis'
    New-Item -ItemType Directory -Force -Path $redisDirectory | Out-Null
    $redisConfig = Join-Path $RunDirectory 'context-redis.conf'
    # 缓存实例只监听本机且启用随机口令；64MiB上限，Redis停机丢缓存不影响业务事实。
    @('bind 127.0.0.1','port 16379','protected-mode yes',"requirepass $($settings.redisPassword)",
      'maxmemory 64mb','maxmemory-policy allkeys-lru','save ""','appendonly no') |
        Set-Content -LiteralPath $redisConfig -Encoding ascii
    # Windows MSYS2 发行版把盘符路径当作相对路径；从固定工作目录传入相对路径，两类发行版均可读取。
    $process = Start-Process -FilePath $settings.redisExecutable -ArgumentList '../../.run/context-redis.conf' -WorkingDirectory $redisDirectory -WindowStyle Hidden -RedirectStandardOutput (Join-Path $RunDirectory 'context-redis.log') -RedirectStandardError (Join-Path $RunDirectory 'context-redis-error.log') -PassThru
    Save-ProcessRecord 'context-redis' $process $settings.redisExecutable
}
if (-not (Get-OwnedProcess 'tool-minio')) {
    Assert-StoragePortFree 19000
    Assert-StoragePortFree 19001
    $objectDirectory = Join-Path $ProjectRoot '.tools/minio-data'
    New-Item -ItemType Directory -Force -Path $objectDirectory | Out-Null
    $previousUser=$env:MINIO_ROOT_USER
    $previousPassword=$env:MINIO_ROOT_PASSWORD
    try {
        $env:MINIO_ROOT_USER=$settings.accessKey
        $env:MINIO_ROOT_PASSWORD=$settings.secretKey
        $process = Start-Process -FilePath $settings.minioExecutable -ArgumentList 'server',"`"$objectDirectory`"",'--address','127.0.0.1:19000','--console-address','127.0.0.1:19001' -WorkingDirectory $ProjectRoot -WindowStyle Hidden -RedirectStandardOutput (Join-Path $RunDirectory 'tool-minio.log') -RedirectStandardError (Join-Path $RunDirectory 'tool-minio-error.log') -PassThru
        Save-ProcessRecord 'tool-minio' $process $settings.minioExecutable
    } finally {
        $env:MINIO_ROOT_USER=$previousUser
        $env:MINIO_ROOT_PASSWORD=$previousPassword
    }
}
$ready=$false
for ($attempt=0; $attempt -lt 40; $attempt++) {
    try {
        $health=Invoke-WebRequest 'http://127.0.0.1:19000/minio/health/live' -UseBasicParsing -TimeoutSec 2
        $client=[System.Net.Sockets.TcpClient]::new()
        try { $connect=$client.ConnectAsync('127.0.0.1',16379); $redisReady=$connect.Wait(500) -and $client.Connected } finally { $client.Dispose() }
        if ($health.StatusCode -eq 200 -and $redisReady) { $ready=$true; break }
    } catch { $ready=$false }
    if (-not $ready) { Start-Sleep -Milliseconds 300 }
}
if (-not $ready) { throw '存储未就绪，请检查.run/context-redis和tool-minio日志。' }
Write-Host '项目Redis(16379)与私有MinIO(19000)已启动；凭据仅保存在.run，不输出到终端。'
