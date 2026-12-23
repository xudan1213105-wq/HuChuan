$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    $version = ([xml](Get-Content -LiteralPath 'src/HuChuan.csproj' -Raw)).Project.PropertyGroup.Version
    $output = "out/v$version"
    dotnet test HuChuan.sln -c Release --nologo
    if ($LASTEXITCODE -ne 0) { throw 'Tests failed' }
    dotnet publish src/HuChuan.csproj -c Release -r win-x64 --self-contained true -p:RuntimeFrameworkVersion=8.0.34 -p:EnableCompressionInSingleFile=true --nologo -o $output
    if ($LASTEXITCODE -ne 0) { throw 'Publish failed' }
    Copy-Item -LiteralPath 'LICENSE','QRCoder-LICENSE.txt' -Destination $output
    Copy-Item -LiteralPath "$HOME/.nuget/packages/microsoft.netcore.app.runtime.win-x64/8.0.34/LICENSE.TXT" -Destination "$output/Dotnet-LICENSE.txt"
    foreach($framework in 'netcore','aspnetcore','windowsdesktop') {
        $notices = "$HOME/.nuget/packages/microsoft.$framework.app.runtime.win-x64/8.0.34/THIRD-PARTY-NOTICES.TXT"
        if(Test-Path -LiteralPath $notices) { Copy-Item -LiteralPath $notices -Destination "$output/$framework-NOTICES.txt" }
    }
    Write-Host "Ready: $(Join-Path $PSScriptRoot "$output/HuChuan.exe")"
} finally { Pop-Location }

