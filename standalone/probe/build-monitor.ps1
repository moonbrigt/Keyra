param([Parameter(Mandatory)][string]$Destination)
$ErrorActionPreference='Stop'
$root=Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
$net=Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319'
$dir=[IO.Directory]::CreateDirectory($Destination).FullName
$references=@('/nologo','/codepage:65001','/optimize+','/r:System.Management.dll','/r:System.Xml.Linq.dll',
    "/r:$net\WPF\PresentationFramework.dll","/r:$net\WPF\PresentationCore.dll","/r:$net\WPF\WindowsBase.dll",'/r:System.Xaml.dll')
& "$net\csc.exe" @references /target:winexe /main:KeyraPair.PresenceApp "/win32manifest:$root\desktop\app.manifest" "/resource:$PSScriptRoot\Monitor.xaml,Monitor.xaml" "/out:$dir\KeyraPresence.exe" "$PSScriptRoot\Monitor.cs" "$root\desktop\Bridge.cs" "$root\desktop\Flash.cs"
if($LASTEXITCODE){throw 'Monitor compilation failed'}
Get-FileHash -LiteralPath "$dir\KeyraPresence.exe"
