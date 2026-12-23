# Windows PowerShell. Local debug candidate only; never changes the default launchers.
param(
    [Parameter(Mandatory=$true,ParameterSetName='Package')][string]$DesktopExe,
    [Parameter(Mandatory=$true,ParameterSetName='Prepare')][switch]$PrepareAndroid,
    [Parameter(ParameterSetName='Package')][ValidatePattern('^[a-f0-9]{32}$')][string]$PreparedId,
    [Parameter(Mandatory=$true)][string]$PreviousApk,
    [ValidateRange(0,1000000)][int]$PassedDesktopTests = 0,
    [switch]$WebE2EPassed
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$source = Join-Path $root 'android'
$previous = Get-Item -LiteralPath $PreviousApk
if (!$env:ANDROID_HOME) { $env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
$bt = Join-Path $env:ANDROID_HOME 'build-tools/36.0.0'
if (!(Test-Path -LiteralPath "$bt/apksigner.bat")) {
    throw 'Install Android SDK Build-Tools 36.0.0 and set ANDROID_HOME to the Android SDK directory.'
}
$id = if ($PreparedId) { $PreparedId } else { [guid]::NewGuid().ToString('N') }
$work = Join-Path $env:TEMP ('hc-candidate-' + $id)
if ($work -match '[^\x00-\x7F]') { throw 'Use an ASCII TEMP folder' }

# Fingerprint only the Gradle inputs copied below (including the test sources).
function Get-InputsHash([string]$dir) {
    # TEMP may contain an 8.3 user alias, while Get-ChildItem expands it.
    $dir = (Get-Item -LiteralPath $dir).FullName
    $items = foreach ($item in @('gradle','gradlew','gradlew.bat','gradle.properties','settings.gradle','app/build.gradle','app/src')) {
        Get-ChildItem -LiteralPath (Join-Path $dir $item) -File -Recurse -Force
    }
    $lines = foreach ($file in ($items | Sort-Object FullName)) {
        $file.FullName.Substring($dir.Length + 1) + ':' + (Get-FileHash -LiteralPath $file.FullName).Hash
    }
    $sha = [Security.Cryptography.SHA256]::Create()
    try { [BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($lines -join "|"))).Replace('-','') }
    finally { $sha.Dispose() }
}
function Read-Apk([string]$path) {
    $cert = & "$bt/apksigner.bat" verify --print-certs $path
    if ($LASTEXITCODE) { throw "Invalid APK signature: $path" }
    $signers = @($cert | Where-Object { $_ -match 'certificate SHA-256 digest:' })
    if ($signers.Count -ne 1 -or $signers[0] -notmatch 'digest: ([0-9a-f]{64})$') { throw 'Expected one APK signer' }
    $fingerprint = $Matches[1]
    $meta = & "$bt/aapt.exe" dump badging $path
    if ($LASTEXITCODE -or $meta -notcontains 'application-debuggable' -or
        $meta[0] -notmatch "^package: name='cn\.lan\.huchuan' versionCode='(\d+)' versionName='(\d+\.\d+\.\d+)'") {
        throw "Unexpected package identity or type: $path"
    }
    [pscustomobject]@{ Code = [int]$Matches[1]; Name = $Matches[2]; Signer = $fingerprint }
}

$hash = Get-InputsHash $source
if (!$PreparedId) {
    New-Item -ItemType Directory -Path "$work/app" | Out-Null
    # aapt also requires an ASCII path for the previously published APK.
    Copy-Item -LiteralPath $previous.FullName -Destination "$work/previous.apk"
    Copy-Item -LiteralPath "$source/gradle","$source/gradlew","$source/gradlew.bat","$source/gradle.properties","$source/settings.gradle" -Destination $work -Recurse
    Copy-Item -LiteralPath "$source/app/src","$source/app/build.gradle" -Destination "$work/app" -Recurse
    if ((Get-InputsHash $work) -ne $hash) { throw 'Staging differs from source' }
    Push-Location $work
    try {
        & .\gradlew.bat --offline --console=plain testDebugUnitTest assembleDebug
        if ($LASTEXITCODE) { throw "Build failed; inspect $work/app/build/reports" }
    } finally { Pop-Location }
}
if ((Get-FileHash "$work/previous.apk").Hash -ne (Get-FileHash $previous.FullName).Hash) { throw 'Baseline changed' }
$prior = Read-Apk "$work/previous.apk"

$passed = 0
foreach ($file in (Get-ChildItem "$work/app/build/test-results/testDebugUnitTest/TEST-*.xml")) {
    $suite = ([xml](Get-Content -Raw -Encoding UTF8 -LiteralPath $file.FullName)).testsuite
    if ([int]$suite.failures + [int]$suite.errors + [int]$suite.skipped -ne 0) { throw "Check test result: $file" }
    $passed += [int]$suite.tests
}
if (!$passed) { throw 'No Android test results' }
$apk = "$work/app/build/outputs/apk/debug/app-debug.apk"
$next = Read-Apk $apk
if ($next.Signer -ne $prior.Signer -or $next.Code -le $prior.Code) { throw 'Signer mismatch or versionCode did not increase' }
if ((Get-InputsHash $work) -ne $hash -or (Get-InputsHash $source) -ne $hash) { throw 'Inputs changed during build; rerun' }
$apkHash = (Get-FileHash -LiteralPath $apk).Hash
$receipt = "$hash $apkHash $passed"
if ($PrepareAndroid) {
    Set-Content -LiteralPath "$work/android-ready.txt" -Value $receipt -Encoding ASCII
    Write-Host "PreparedId=$id Android=$($next.Name) Code=$($next.Code) Tests=$passed"
    Write-Host "SHA256=$apkHash Signer=$($next.Signer) Inputs=$hash"
    return
}
if ($PreparedId -and (Get-Content -LiteralPath "$work/android-ready.txt") -ne $receipt) { throw 'Prepared output changed' }
$exe = Get-Item -LiteralPath $DesktopExe
$exeHash = (Get-FileHash -LiteralPath $exe.FullName).Hash
$desktopVersion = $exe.VersionInfo.ProductVersion
if (!$desktopVersion) { throw 'Missing desktop version' }

$name = "HuChuan-$($next.Name)-debug.apk"
$dest = Join-Path $root "out/hu-chuan-candidate-$($next.Name)"
if (Test-Path -LiteralPath $dest) { throw "Refusing to replace $dest" }
$stage = Join-Path $root ('out/.hc-stage-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $stage | Out-Null
Copy-Item -LiteralPath $apk -Destination "$stage/$name"
Copy-Item -LiteralPath $exe.FullName -Destination $stage
foreach ($license in @('QRCoder-LICENSE.txt','Dotnet-LICENSE.txt','aspnetcore-NOTICES.txt','netcore-NOTICES.txt')) {
    Copy-Item -LiteralPath (Join-Path $exe.DirectoryName $license) -Destination $stage
}
$desktopNotice = Join-Path $exe.DirectoryName 'windowsdesktop-NOTICES.txt'
if (Test-Path -LiteralPath $desktopNotice) { Copy-Item -LiteralPath $desktopNotice -Destination $stage }
foreach ($doc in @('phone-smoke.md','coloros-check.md')) {
    $path = Join-Path $root "docs/$doc"
    if (Test-Path -LiteralPath $path -PathType Leaf) {
        Copy-Item -LiteralPath $path -Destination $stage
        if ((Get-FileHash -LiteralPath $path).Hash -ne (Get-FileHash -LiteralPath "$stage/$doc").Hash) {
            throw "Documentation copy mismatch: $doc"
        }
    }
}
if ((Get-FileHash -LiteralPath "$stage/$name").Hash -ne $apkHash -or
    (Get-FileHash -LiteralPath "$stage/$($exe.Name)").Hash -ne $exeHash) { throw 'Copy verification failed' }
$info = @(
    '互传 | 本地测试候选版（未做手机实测）',
    "电脑：退出旧版后运行本目录的 $($exe.Name)（版本 $desktopVersion），不要用旧快捷方式。",
    "安卓：覆盖安装 $name（版本 $($next.Name)，内部编号 $($next.Code)）。已与 $($prior.Name) 核对签名，不要卸载旧版或清除数据。",
    '手机自测：退到后台并锁屏，尝试接收文件；断开 Wi-Fi 后重新接回原网络，检查重连、重复文件和历史记录。',
    '',
    "安卓本地自动化测试：$passed 项全部通过（电脑上运行，非手机实测）。",
    '未做 ColorOS 真机测试：安装、锁屏收件、系统省电限制、通知和实际 Wi-Fi 重连表现仍需在手机上确认。'
)
if (Test-Path -LiteralPath "$stage/coloros-check.md") {
    $info += 'ColorOS 用户可先看同目录的 coloros-check.md，按手机实际显示的选项检查。'
}
if ($PassedDesktopTests) { $info += "Windows 项目自动化测试：$PassedDesktopTests 项通过。" }
if ($WebE2EPassed) { $info += '已用本目录同一份 EXE 在本机回环地址完成 Edge 网页互传测试，不代表安卓真机或真实 Wi-Fi 环境。' }
$info += @('', 'SHA-256', "$name  $apkHash", "$($exe.Name)  $exeHash", "APK 签名证书  $($next.Signer)", "Android 构建输入  $hash")
$info | Set-Content -LiteralPath "$stage/交付说明.txt" -Encoding UTF8
if ((Get-InputsHash $source) -ne $hash) { throw 'Source changed before packaging' }
[IO.Directory]::Move($stage, $dest)
try { Remove-Item -LiteralPath $work -Recurse -Force }
catch { Write-Warning "Temporary build retained at $work" }
Write-Host "Ready: $dest"
$info
