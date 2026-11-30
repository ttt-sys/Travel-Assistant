. "$PSScriptRoot/common.ps1"
& "$PSScriptRoot/mysql-local.ps1" -Action start
$credentials=Get-Content -Raw -LiteralPath (Join-Path $RunDirectory 'mysql-credentials.json') | ConvertFrom-Json
$env:JAVA_HOME=Get-JavaHome
$maven=Get-MavenCommand
$previous=@{}
foreach($name in @('TEST_DB_URL','TEST_DB_USERNAME','TEST_DB_PASSWORD')) { $previous[$name]=[Environment]::GetEnvironmentVariable($name,'Process') }
try {
    $env:TEST_DB_URL='jdbc:mysql://127.0.0.1:13306/travel_copilot_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&characterEncoding=UTF-8'
    $env:TEST_DB_USERNAME='travel_test'
    $env:TEST_DB_PASSWORD=$credentials.testPassword
    Push-Location (Join-Path $ProjectRoot 'backend')
    try {
        # 多个Spring测试上下文各自持有连接池；限制缓存，避免与本地应用并行验收时耗尽MySQL连接。
        & $maven "-Dmaven.repo.local=$ProjectRoot/.tools/m2" '-DforkCount=0' '-Dspring.profiles.active=mysql' '-Dspring.test.context.cache.maxSize=4' '-Dtravel.agent.worker-enabled=false' '-Dtravel.fulfillment.worker-enabled=false' '-Dtravel.coordination.worker-enabled=false' '-Dtravel.a2a.worker-enabled=false' '-Dtravel.a2a.token=' '-Dtravel.a2a.signing-key=' test
        Assert-NativeSuccess 'MySQL 流程与组织隔离测试'
    } finally { Pop-Location }
} finally {
    foreach($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name,$previous[$name],'Process') }
}
