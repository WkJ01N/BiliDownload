param([string]$PackageDirectory)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
if (-not $PackageDirectory) {
    $version = ([xml](Get-Content -Raw -LiteralPath (Join-Path $projectRoot 'src/BiliDownload.Windows/BiliDownload.Windows.csproj'))).Project.PropertyGroup.Version
    $PackageDirectory = Join-Path $projectRoot "artifacts/windows-$version"
}
$results = Join-Path $projectRoot ('.build/ui-validation/' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force $results | Out-Null
$smokeData = Join-Path $results 'smoke-data'
New-Item -ItemType Directory -Force $smokeData | Out-Null
@{
    DownloadDirectory = Join-Path $smokeData 'output'
    ClipboardBehaviorVersion = 1
    MonitorClipboard = $false
    DetectOnActivate = $false
} | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $smokeData 'settings.json') -Encoding utf8
$cases = @(@(480,'completed','Completed'),@(600,'completed','Completed'),@(900,'completed','Completed'),@(1180,'completed','Completed'),@(480,'queue','Queued'),@(480,'queue','Downloading'),@(480,'queue','Merging'),@(480,'queue','Paused'),@(480,'queue','Failed'),@(480,'queue','Canceled'),@(360,'completed','Completed'),@(360,'queue','Failed'),@(900,'settings','Completed'),@(480,'home','Completed','Light'),@(900,'settings','Completed','Light'),@(600,'completed','Completed','Light'),@(480,'home','Completed','Dark'),@(480,'results','Completed','Light'),@(360,'results','Completed','Dark'),@(640,'results','Completed','Light'))
foreach ($case in $cases) {
    $report = Join-Path $results ($case -join '-')
    $report += '.txt'
    $arguments = @('--smoke-test', "`"$report`"", $case[0], $case[1], $case[2], $(if($case.Count -gt 3){$case[3]}else{"Default"}))
    $launcher = Start-Process -FilePath (Join-Path $PackageDirectory 'BiliDownload.exe') -ArgumentList $arguments -WorkingDirectory $env:TEMP -WindowStyle Hidden -PassThru
    $deadline = (Get-Date).AddSeconds(30)
    while (-not (Test-Path -LiteralPath $report) -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 200 }
    if (-not (Test-Path -LiteralPath $report)) { throw "UI smoke report missing: $report" }
    $detail = Get-Content -Raw -LiteralPath $report
    if (-not $detail.StartsWith('WinUI window initialized successfully') -or
        ($case[1] -eq 'results' -and -not $detail.Contains('Result cards passed'))) { throw "UI smoke failed: $report`n$detail" }
    Write-Output "PASS $($case -join ' ')"
}
Write-Output "Screenshots and layout checks: $results"
