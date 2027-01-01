param([string]$Destination=(Join-Path $PSScriptRoot 'dist\0.6.38-test'), [switch]$Test)
$ErrorActionPreference='Stop'
$net=Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319'
$compiler=Join-Path $net 'csc.exe'
$references=@('/nologo','/codepage:65001','/optimize+','/r:System.Web.Extensions.dll','/r:System.IO.Compression.dll','/r:System.IO.Compression.FileSystem.dll','/r:System.Management.dll','/r:System.Xml.Linq.dll',
    "/r:$net\WPF\PresentationFramework.dll","/r:$net\WPF\PresentationCore.dll","/r:$net\WPF\WindowsBase.dll",'/r:System.Xaml.dll')
$dir=[IO.Directory]::CreateDirectory($Destination).FullName
$source=[IO.File]::ReadAllText((Join-Path $PSScriptRoot 'standalone/board/runtime.py'))
$version=[regex]::Match($source,"(?m)^FIRMWARE_VERSION = '([0-9]+\.[0-9]+\.[0-9]+(?:-[a-z0-9]+)?)'").Groups[1].Value
if(!$version){throw 'Firmware version missing'}
$versionFile=Join-Path $dir 'firmware-version.txt'
[IO.File]::WriteAllText($versionFile,$version,[Text.UTF8Encoding]::new($false))
$references+="/resource:$versionFile,FirmwareVersion"
Push-Location (Join-Path $PSScriptRoot 'desktop')
try {
    if ($Test) {
        & $compiler @references /target:exe /main:FlashUi /resource:FlashWindow.xaml,FlashWindow.xaml "/out:$dir\FlashUi.exe" FlasherApp.cs Bridge.cs Flash.cs Firmware.cs ..\tests\FlashUi.cs
        if ($LASTEXITCODE) {throw 'Flasher UI test compilation failed'}
        & "$dir\FlashUi.exe" "$dir"
        if ($LASTEXITCODE) {throw 'Flasher UI test failed'}
    } else {
        $flash = Join-Path $dir 'runtime\KeyraFlash.exe'
        if (!(Test-Path -LiteralPath $flash)) {throw 'Build the embedded helper with flasher/build.ps1 first'}
        & $compiler @references /target:winexe /main:KeyraPair.FlasherApp /win32manifest:app.manifest /resource:FlashWindow.xaml,FlashWindow.xaml "/resource:$flash,Flash.exe" "/out:$dir\KeyraPair.exe" FlasherApp.cs Bridge.cs Flash.cs Firmware.cs
        if ($LASTEXITCODE) {throw 'App compilation failed'}
        Get-FileHash "$dir\KeyraPair.exe" | Format-List
    }
} finally {Pop-Location}
