$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    dotnet test HuChuan.sln -c Release --nologo
    if ($LASTEXITCODE -ne 0) { throw 'Tests failed' }
    dotnet publish src/HuChuan.csproj -c Release -r win-x64 --self-contained true -p:RuntimeFrameworkVersion=8.0.34 -p:EnableCompressionInSingleFile=true --nologo -o out/v1.7
    if ($LASTEXITCODE -ne 0) { throw 'Publish failed' }
    Copy-Item -LiteralPath 'QRCoder-LICENSE.txt' -Destination 'out/v1.7'
    Copy-Item -LiteralPath "$HOME/.nuget/packages/microsoft.netcore.app.runtime.win-x64/8.0.34/LICENSE.TXT" -Destination 'out/v1.7/Dotnet-LICENSE.txt'
    foreach($framework in 'netcore','aspnetcore','windowsdesktop') {
        $notices = "$HOME/.nuget/packages/microsoft.$framework.app.runtime.win-x64/8.0.34/THIRD-PARTY-NOTICES.TXT"
        if(Test-Path -LiteralPath $notices) { Copy-Item -LiteralPath $notices -Destination "out/v1.7/$framework-NOTICES.txt" }
    }
    Write-Host "Ready: $PSScriptRoot\out\v1.7\HuChuan.exe"
} finally { Pop-Location }

