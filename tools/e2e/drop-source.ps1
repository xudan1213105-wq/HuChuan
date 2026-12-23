# A temporary native drag source. The test passes only its own generated sample.
param([string]$Sample,[int]$X,[int]$Y)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Windows.Forms
$form = [Windows.Forms.Form]::new()
$form.Text = 'HuChuan drop source'
$form.StartPosition = 'Manual'
$form.SetBounds($X, $Y, 150, 100)
$form.TopMost = $true
$files = [Collections.Specialized.StringCollection]::new()
[void]$files.Add($Sample)
$data = [Windows.Forms.DataObject]::new()
$data.SetFileDropList($files)
$form.add_MouseDown({
    [void]$form.DoDragDrop($data, [Windows.Forms.DragDropEffects]::Copy)
    $form.Close()
})
$timer = [Windows.Forms.Timer]::new()
$timer.Interval = 15000
$timer.add_Tick({$form.Close()})
$timer.Start()
[Windows.Forms.Application]::Run($form)
