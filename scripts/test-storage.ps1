. "$PSScriptRoot/common.ps1"
& "$PSScriptRoot/storage-local.ps1" -Action start
$names = @('CONTEXT_REDIS_ENABLED','REDIS_HOST','REDIS_PORT','REDIS_PASSWORD','TOOL_RESULT_STORE',
    'TOOL_RESULT_S3_ENDPOINT','TOOL_RESULT_S3_ACCESS_KEY','TOOL_RESULT_S3_SECRET_KEY','TOOL_RESULT_S3_BUCKET','TOOL_RESULT_S3_CREATE_BUCKET')
$previous = @{}
foreach ($name in $names) { $previous[$name]=[Environment]::GetEnvironmentVariable($name,'Process') }
try {
    & "$PSScriptRoot/storage-local.ps1" -Action env
    $env:JAVA_HOME=Get-JavaHome
    $maven=Get-MavenCommand
    Push-Location (Join-Path $ProjectRoot 'backend')
    try {
        & $maven "-Dmaven.repo.local=$ProjectRoot/.tools/m2" '-DforkCount=0' '-Dtest=ExternalStorageIT' test
        Assert-NativeSuccess '真实Redis/MinIO契约验收'
    } finally { Pop-Location }
} finally {
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name,$previous[$name],'Process') }
}
