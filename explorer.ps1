# 仅当 Windows 候选完成验收并交付时，由交付方用该轮最终 EXE 的绝对路径更新右键，
# 对照验收 SHA-256，复核 command 和 Icon。安卓单独迭代、测试和普通构建不触发。
# 无参数仅查询。更新前记录原目标及摘要；需要回退时用原 EXE 和原摘要重新注册。
[CmdletBinding(SupportsShouldProcess=$true, PositionalBinding=$false)]
param(
    [ValidateNotNullOrEmpty()][string]$Executable,
    [ValidatePattern('^[0-9a-fA-F]{64}$')][string]$ExpectedSha256,
    [switch]$Remove
)
$ErrorActionPreference='Stop'
$path='Software\Classes\*\shell\HuChuan.Send'
$root=[Microsoft.Win32.Registry]::CurrentUser
$label='发送到手机（互传）'

function Get-Menu {
    $key=$root.OpenSubKey($path,$false)
    if (!$key) { return }
    try {
        $command=$key.OpenSubKey('command',$false)
        try {
            $raw=[Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames
            [pscustomobject]@{
                Label=$key.GetValue('',$null,$raw)
                Icon=$key.GetValue('Icon',$null,$raw)
                MultiSelectModel=$key.GetValue('MultiSelectModel',$null,$raw)
                Command=if ($command) { $command.GetValue('',$null,$raw) }
            }
        } finally { if ($command) { $command.Close() } }
    } finally { $key.Close() }
}

if ($Remove) {
    if ($Executable -or $ExpectedSha256) { throw '-Remove 不能与 -Executable 或 -ExpectedSha256 同用。' }
    if ($PSCmdlet.ShouldProcess("HKCU\$path",'移除互传右键入口')) { $root.DeleteSubKeyTree($path,$false) }
    return
}
if (!$Executable) {
    if ($ExpectedSha256) { throw '请同时指定 -Executable。' }
    $current=Get-Menu
    if (!$current) { '尚未注册。请用 -Executable 指定已验收的互传程序绝对路径。' }
    else { $current }
    return
}

# 只使用一个本地文件，不展开通配符、环境变量或资源管理器的参数占位符。
if ($Executable -notmatch '^[a-zA-Z]:[\\/][^:"%\x00-\x1f]+$') {
    throw '请用 -Executable 指定本地磁盘上互传 EXE 的绝对路径。'
}
$file=Get-Item -LiteralPath $Executable
if ($file -isnot [System.IO.FileInfo] -or $file.Length -le 0 -or
    $file.Name -notmatch '^HuChuan(?:-[0-9]+\.[0-9]+\.[0-9]+(?:-Windows-x64)?)?\.exe$' -or
    $file.VersionInfo.OriginalFilename -ne 'HuChuan.dll' -or $file.VersionInfo.ProductName -ne '互传') {
    throw '目标不是互传发布程序。'
}
$exe=$file.FullName
if ($exe -match '["%\x00-\x1f]') { throw '目标路径包含不支持的字符。' }
if ($ExpectedSha256 -and (Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash -ne $ExpectedSha256) {
    throw '目标 SHA-256 与验收结果不同，未更改右键入口。'
}
$icon='"'+$exe+'",0'
$line='"'+$exe+'" "%1"'
if (!$PSCmdlet.ShouldProcess("HKCU\$path","注册 $line")) { return }

$key=$root.CreateSubKey($path)
try {
    $command=$key.CreateSubKey('command')
    try {
        $key.SetValue('',$label)
        $key.SetValue('MultiSelectModel','Document')
        $key.SetValue('Icon',$icon)
        $command.SetValue('',$line)
    } finally { $command.Close() }
} finally { $key.Close() }

$actual=Get-Menu
if ($actual.Label -cne $label -or $actual.MultiSelectModel -cne 'Document' -or
    $actual.Icon -cne $icon -or $actual.Command -cne $line) {
    throw '右键入口回读不一致，请核对当前注册项并按原目标回退。'
}
$actual
