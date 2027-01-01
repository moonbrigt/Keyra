#requires -Version 7.3
param([string]$Destination=(Join-Path $PSScriptRoot 'build'),
      [string]$Sdk=$env:ANDROID_HOME,[string]$Jdk=$env:JAVA_HOME,
      [string]$QrProviderDirectory,[string]$ZxingJar)
$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$true
if(!$Sdk){$Sdk=$env:ANDROID_SDK_ROOT}
if(!$Sdk -or !$Jdk){throw 'Set ANDROID_HOME and JAVA_HOME'}
$tools=Join-Path $Sdk 'build-tools/34.0.0'
$android=Join-Path $Sdk 'platforms/android-33/android.jar'
$bin=Join-Path $Jdk 'bin'
$dest=[IO.Directory]::CreateDirectory($Destination).FullName
if([bool]$QrProviderDirectory -ne [bool]$ZxingJar){throw 'Supply both -QrProviderDirectory and -ZxingJar'}
$qrVariant='offline'
$qrLibraries=@()
$qrNative=@()
if($QrProviderDirectory){
    $provider=(Resolve-Path -LiteralPath $QrProviderDirectory).Path
    $qrCore=(Resolve-Path -LiteralPath $ZxingJar).Path
    if([IO.Path]::GetRelativePath($PSScriptRoot,$provider) -notmatch '^\.\.[\\/]' -and
        [IO.Path]::GetPathRoot($PSScriptRoot) -eq [IO.Path]::GetPathRoot($provider)){
        throw 'Keep the licensed provider outside the source tree'
    }
    if((Get-FileHash -LiteralPath $qrCore).Hash -ne '8D8064C1636FDAEF7189DD9055C7D59950A8940A12F2293956446EC3C109FD82'){
        throw 'Expected ZXing core 3.5.3'
    }
    if(!(Test-Path -LiteralPath "$provider/OwnerApproval.java" -PathType Leaf)){
        throw 'Missing licensed OwnerApproval.java adapter'
    }
    $qrLibraries+=@($qrCore)
    if(Test-Path -LiteralPath "$provider/provider.jar" -PathType Leaf){$qrLibraries+="$provider/provider.jar"}
    foreach($abi in @('arm64-v8a','armeabi-v7a')){
        $relative="lib/$abi/libwbsk_crypto_tool.so"
        if(Test-Path -LiteralPath "$provider/$relative" -PathType Leaf){$qrNative+=$relative}
    }
    $qrVariant='linked'
}
$work=[IO.Directory]::CreateTempSubdirectory('keyra-android-').FullName
Copy-Item -LiteralPath $android -Destination "$work/android.jar"
$android="$work/android.jar"
$flags=@('--release','8','-parameters','-encoding','UTF-8','-Xlint:-options','-proc:none')
$stubs=(Get-ChildItem "$PSScriptRoot/compileOnly" -File -Recurse -Filter '*.java').FullName
& "$bin/javac.exe" @flags -cp $android -d "$work/stubs" @stubs
function Build-KeyraPackage([string]$Project,[string]$Name,[bool]$HeadUnit){
    $build=[IO.Directory]::CreateDirectory("$work/$Name").FullName
    $dex=[IO.Directory]::CreateDirectory("$build/dex").FullName
    $source=(Get-ChildItem "$Project/src" -File -Recurse -Filter '*.java').FullName
    $cp=$android
    $extra=@()
    $libraries=@()
    $api='31'
    if($HeadUnit){
        $cp+=";$work/stubs"
        $source=@($source)+@("$Project/qr/$qrVariant/QrBinding.java")
        if($qrVariant -eq 'linked'){
            $source+="$provider/OwnerApproval.java"
            $libraries=$qrLibraries
            $cp+=';'+($libraries -join ';')
        }
        $extra=@('--classpath',"$work/stubs")
        $api='26'
    }
    & "$bin/javac.exe" @flags -cp $cp -d "$build/classes" @source
    if($HeadUnit){
        & "$bin/javac.exe" @flags -cp "$cp;$build/classes" -d "$build/tests" "$Project/tests/DepartureTest.java"
        & "$bin/java.exe" -cp "$cp;$build/classes;$build/tests" cn.keyra.community.DepartureTest
    }
    & "$bin/jar.exe" --create --file "$build/classes.jar" -C "$build/classes" .
    & "$bin/java.exe" -cp "$tools/lib/d8.jar" com.android.tools.r8.D8 --release --min-api $api --lib $android @extra --output $dex "$build/classes.jar" @libraries
    if((Get-ChildItem "$dex/*.dex" -File).Count -ne 1){throw 'Unexpected dex layout'}
    Copy-Item -LiteralPath "$Project/res" -Recurse -Destination "$build/res"
    Copy-Item -LiteralPath "$Project/AndroidManifest.xml" -Destination "$build/AndroidManifest.xml"
    & "$tools/aapt2.exe" compile --dir "$build/res" -o "$build/res.zip"
    & "$tools/aapt2.exe" link -I $android --manifest "$build/AndroidManifest.xml" -o "$build/raw.apk" "$build/res.zip"
    & "$bin/jar.exe" --update --file "$build/raw.apk" -C $dex classes.dex
    if($HeadUnit -and $qrVariant -eq 'linked'){
        foreach($relative in $qrNative){
            & "$bin/jar.exe" --update --file "$build/raw.apk" -C $provider $relative
        }
    }
    $apk="$dest/$Name-unsigned.apk"
    & "$tools/zipalign.exe" -f 4 "$build/raw.apk" "$build/aligned.apk"
    & "$tools/zipalign.exe" -c 4 "$build/aligned.apk"
    Copy-Item -LiteralPath "$build/aligned.apk" -Destination $apk
    Get-FileHash -LiteralPath $apk
}
$headName=if($qrVariant -eq 'linked'){'Keyra-community-qr'}else{'Keyra-community'}
Build-KeyraPackage $PSScriptRoot $headName $true
Build-KeyraPackage "$PSScriptRoot/pair-diagnostics" 'Keyra-paircheck' $false
