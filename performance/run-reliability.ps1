param(
    [ValidateSet('measure', 'regression')]
    [string]$Suite = 'measure'
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location $projectRoot
$names = @('SPRING_PROFILES_ACTIVE', 'SPRING_CONFIG_IMPORT', 'SPRING_APPLICATION_JSON', 'MATCHING_RELIABILITY_TEST')
$previous = @{}
foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
try {
    if (!(Test-Path -LiteralPath 'performance/.env.loadtest')) {
        throw 'performance/.env.loadtest 테스트 전용 설정이 필요합니다. performance/.env.loadtest.sample을 참고하세요.'
    }
    docker compose --env-file performance/.env.loadtest -f performance/compose.reliability.yml up -d --wait
    if ($LASTEXITCODE -ne 0) { throw '테스트 컨테이너 기동에 실패했습니다.' }
    docker compose --env-file performance/.env.loadtest -f performance/compose.reliability.yml exec -T postgres psql -v ON_ERROR_STOP=1 -U loadtest_admin -d project2_loadtest -c 'CREATE SCHEMA IF NOT EXISTS reliability AUTHORIZATION loadtest_app;'
    if ($LASTEXITCODE -ne 0) { throw '테스트 전용 스키마 준비에 실패했습니다.' }

    $env:SPRING_PROFILES_ACTIVE = 'loadtest'
    $env:SPRING_CONFIG_IMPORT = 'file:./performance/.env.loadtest[.properties]'
    $env:MATCHING_RELIABILITY_TEST = if ($Suite -eq 'measure') { 'true' } else { 'false' }
    $commandTimeout = if ($Suite -eq 'measure') { '200ms' } else { '3s' }
    $schemaMode = if ($Suite -eq 'measure') { 'update' } else { 'validate' }
    $env:SPRING_APPLICATION_JSON = @{
        spring = @{
            datasource = @{ url = 'jdbc:postgresql://127.0.0.1:5434/project2_loadtest?currentSchema=reliability,public' }
            data = @{ redis = @{ port = 6381; database = 0; timeout = $commandTimeout } }
            jpa = @{ hibernate = @{ 'ddl-auto' = $schemaMode }; properties = @{ hibernate = @{ default_schema = 'reliability'; hbm2ddl = @{ halt_on_error = $true } } } }
        }
        app = @{ matching = @{
            'waiting-reconcile-initial-delay' = '1h'
            'proposal-search-initial-delay' = '1h'
            'proposal-reconcile-initial-delay' = '1h'
        } }
    } | ConvertTo-Json -Depth 10 -Compress
    $gradleArgs = @('compileJava', 'test', '--rerun-tasks')
    if ($Suite -eq 'measure') {
        $gradleArgs += @('--tests', '*MatchProposalConcurrencyIntegrationTest', '--tests', '*RealtimeMatchWaitingRecoveryIntegrationTest')
    }
    $logPath = "performance/results/reliability-$Suite.log"
    # Windows PowerShell의 NativeCommandError가 컴파일 경고에서 실행을 끊지 않도록 종료 코드로 판정합니다.
    $testStartedAt = Get-Date
    $ErrorActionPreference = 'Continue'
    & .\gradlew.bat @gradleArgs 2>&1 | ForEach-Object { "$_" } | Tee-Object -FilePath $logPath
    $testExitCode = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
    $resultPath = "performance/results/reliability-$Suite"
    New-Item -ItemType Directory -Path $resultPath -Force | Out-Null
    $resultFiles = @(Get-ChildItem -Path 'build/test-results/test/TEST-*.xml' |
        Where-Object { $_.LastWriteTime -ge $testStartedAt })
    $resultFiles | Copy-Item -Destination $resultPath
    $xmlText = ($resultFiles | ForEach-Object {
        Get-Content -Raw -Encoding UTF8 -LiteralPath $_.FullName
    }) -join "`n"
    $concurrencyRows = @([regex]::Matches($xmlText,
        'CONCURRENCY_RESULT scenario=(\w+) duplicateMatches=(\d+) stateMismatches=(\d+) deadlocks=(\d+) timeouts=(\d+) unexpectedErrors=(\d+) passed=(true|false)') | ForEach-Object {
        [pscustomobject]@{
            scenario = $_.Groups[1].Value
            duplicateMatches = [int]$_.Groups[2].Value
            stateMismatches = [int]$_.Groups[3].Value
            deadlocks = [int]$_.Groups[4].Value
            timeouts = [int]$_.Groups[5].Value
            unexpectedErrors = [int]$_.Groups[6].Value
            passed = $_.Groups[7].Value
        }
    })
    $concurrencyRows | Export-Csv -NoTypeInformation -Encoding UTF8 -Path "$resultPath/concurrency.csv"
    $recoveryRows = @([regex]::Matches($xmlText,
        'RECOVERY_RESULT scenario=(\w+) requests=(\d+) restored=(\d+) expired=(\d+) unprocessed=(\d+) wrongStateChanges=(\d+) repaired=(\d+) elapsedMs=(\d+)') | ForEach-Object {
        [pscustomobject]@{
            scenario = $_.Groups[1].Value
            requests = [int]$_.Groups[2].Value
            restored = [int]$_.Groups[3].Value
            expired = [int]$_.Groups[4].Value
            unprocessed = [int]$_.Groups[5].Value
            wrongStateChanges = [int]$_.Groups[6].Value
            repaired = [int]$_.Groups[7].Value
            elapsedMs = [long]$_.Groups[8].Value
        }
    })
    $recoveryRows | Export-Csv -NoTypeInformation -Encoding UTF8 -Path "$resultPath/recovery.csv"
    $ddlErrors = Select-String -Path $logPath, 'build/test-results/test/TEST-*.xml' -Pattern 'CommandAcceptanceException|SchemaManagementException|Error executing DDL|GenerationTarget encountered exception'
    if ($ddlErrors) { throw 'Hibernate DDL 오류가 기록되었습니다. 테스트 로그를 확인하세요.' }
    if ($testExitCode -ne 0) { throw '테스트가 실패했습니다. build/reports/tests/test/index.html을 확인하세요.' }
    if ($Suite -eq 'measure' -and ($concurrencyRows.Count -ne 600 -or $recoveryRows.Count -ne 6)) {
        throw '요청한 반복 횟수 또는 복구 시나리오의 측정 기록이 누락되었습니다.'
    }
    Write-Output "검증 완료: $logPath / build/reports/tests/test/index.html"
} finally {
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
    Pop-Location
}
