param([Parameter(Mandatory)][string]$Python,[Parameter(Mandatory)][string]$BaseImage,
      [Parameter(Mandatory)][string]$Destination,[string]$BoardProgram)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
if ((Get-FileHash -LiteralPath $BaseImage).Hash -ne 'A9CB9BEE041F77E7932BE1D75594E1A0378BC545EE41E96E552C296289874B5C') {
    throw 'Expected ESP32_GENERIC_C3-KeyraRSSI-1.29.0.bin'
}
$stage = [IO.Directory]::CreateTempSubdirectory('kc3-pack-').FullName
$runtime = [IO.Directory]::CreateDirectory((Join-Path $Destination 'runtime')).FullName
Copy-Item -LiteralPath $BaseImage -Destination "$stage\base.bin"
if(!$BoardProgram){throw "Supply the verified vehicle-main.py via -BoardProgram"}
Copy-Item -LiteralPath $BoardProgram -Destination "$stage\main.py"
Push-Location $stage
try {
    $options = @('--noconfirm','--onefile','--noupx','--log-level','WARN','--name','KeyraFlash',
        '--distpath',$runtime,'--workpath',"$stage\work",'--specpath',$stage,
        '--add-data','base.bin:.','--add-data','main.py:.','--collect-data','esptool',
        '--copy-metadata','esptool','--copy-metadata','mpremote',"$PSScriptRoot\flash.py")
    & $Python -m PyInstaller @options
    if ($LASTEXITCODE) {throw 'Flash tool build failed'}
    Get-FileHash "$runtime\KeyraFlash.exe" | Format-List
} finally {Pop-Location}
