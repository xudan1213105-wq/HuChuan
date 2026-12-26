# Run with PowerShell 7 after build.ps1. Only the isolated test instance listens on loopback.
param([string]$Executable = 'out/v1.7.6/HuChuan.exe')
$ErrorActionPreference='Stop'
Push-Location (Resolve-Path "$PSScriptRoot\..\..")
$p=$null
$qaLock=$null
$held=$false
try {
    # Shared with tools/perf, distinct from the test application's own instance mutex.
    $qaLock=[Threading.Mutex]::new($false, 'Local\HuChuan.LocalTest.QA')
    try { $held=$qaLock.WaitOne(0) } catch [Threading.AbandonedMutexException] { $held=$true }
    if (!$held) { throw 'Local test channel busy: wait for loopback or E2E to finish.' }
    if (!(Test-Path 'tools/e2e/node_modules/playwright-core')) {
        npm.cmd ci --prefix tools/e2e --no-audit --no-fund
        if ($LASTEXITCODE -ne 0) { throw 'Install playwright-core failed' }
    }
    $dir = '.qa/run-' + [Guid]::NewGuid().ToString('N')
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
    Copy-Item -LiteralPath $Executable -Destination (Join-Path $dir 'HuChuan.exe')
    $exe=(Resolve-Path "$dir\HuChuan.exe").Path
    $p=Start-Process -FilePath $exe -ArgumentList '--local-test' -WindowStyle Hidden -PassThru
    $p.Id | Set-Content .qa\pid
    Start-Sleep -Seconds 3
    python tools/e2e/screen.py $p.Id
    if($LASTEXITCODE -ne 0) { throw 'Window failed' }
    node tools/e2e/run.cjs $dir
    if($LASTEXITCODE -ne 0) { throw 'Browser failed' }
    python tools/e2e/screen.py $p.Id ExitButton
    if(!$p.WaitForExit(5000) -or $p.ExitCode -ne 0) { throw 'Exit failed' }
    Remove-Item -LiteralPath $exe
    Write-Host 'Published app end-to-end test passed.'
} finally {
    try {
        # Closing the window now keeps the receiver alive. Use the test-only
        # exit action and never force a shutdown on a UI automation failure.
        if($p -and !$p.HasExited -and $p.Path -eq $exe){
            python tools/e2e/screen.py $p.Id ExitButton
            if(!$p.WaitForExit(5000)){ Write-Warning "测试实例仍在运行，请检查 PID $($p.Id)" }
        }
    } finally {
        if ($held) { $qaLock.ReleaseMutex() }
        if ($qaLock) { $qaLock.Dispose() }
        Pop-Location
    }
}
