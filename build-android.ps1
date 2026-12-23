param([switch]$Offline)
$ErrorActionPreference='Stop'
if (!$env:ANDROID_HOME) { $env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
$buildTools = Join-Path $env:ANDROID_HOME 'build-tools/36.0.0'
if (!(Test-Path -LiteralPath "$buildTools/apksigner.bat")) {
    throw 'Install Android SDK Build-Tools 36.0.0 and set ANDROID_HOME to the Android SDK directory.'
}
$work=Join-Path $env:TEMP ('hc-build-'+[guid]::NewGuid().ToString('N'))
New-Item -Type Directory -Force $work,"$work/app","$PSScriptRoot/out"|Out-Null
Copy-Item "$PSScriptRoot/android/gradle*","$PSScriptRoot/android/settings.gradle" $work -Recurse
Copy-Item "$PSScriptRoot/android/app/src","$PSScriptRoot/android/app/build.gradle" "$work/app" -Recurse
Push-Location $work
try {
 $flags=@('--console=plain'); if($Offline){ $flags+='--offline' }
 ./gradlew.bat testDebugUnitTest assembleDebug @flags
 if($LASTEXITCODE){throw 'Android build failed'}
 $apk='app/build/outputs/apk/debug/app-debug.apk'
 & "$buildTools/apksigner.bat" verify --verbose $apk
 if($LASTEXITCODE){throw 'Signature check failed'}
 Copy-Item $apk "$PSScriptRoot/out/互传.apk" -Force
} finally {Pop-Location}
