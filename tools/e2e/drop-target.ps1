# A separate native Windows drop target, no access to the user's chat or clipboard.
param([string]$ResultFile,[int]$X,[int]$Y)
Add-Type -AssemblyName System.Windows.Forms
$form=[Windows.Forms.Form]::new()
$form.Text='HuChuan drag test'
$form.StartPosition='Manual'
$form.SetBounds($X,$Y,200,190)
$form.AllowDrop=$true
$form.TopMost=$true
$form.add_DragEnter({param($s,$e) if($e.Data.GetDataPresent('FileDrop')) { $e.Effect='Copy' }})
$form.add_DragDrop({param($s,$e) $e.Effect='Copy'; $paths=$e.Data.GetData('FileDrop'); [IO.File]::AppendAllText($ResultFile,(ConvertTo-Json -Compress -InputObject @($paths))+"`n")})
$timer=[Windows.Forms.Timer]::new();$timer.Interval=15000;$timer.add_Tick({$form.Close()});$timer.Start()
[Windows.Forms.Application]::Run($form)
