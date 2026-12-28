#requires -Version 7.4
# Exercises real per-user install actions only for a uniquely named throwaway product.
param([guid]$TestFamily=[guid]::NewGuid())
$ErrorActionPreference='Stop'
if($TestFamily -in @([guid]::Empty,[guid]'08dacc94-8f48-4afb-8cd2-484456b2f618')){throw 'Use a test family'}
$base=(Resolve-Path "$PSScriptRoot/..").Path
$name="Conduit Test $($TestFamily.ToString('N').Substring(0,12))"
$root=Join-Path $env:LOCALAPPDATA "Programs/$name"
$links=@('DesktopDirectory','Programs') | ForEach-Object {Join-Path ([Environment]::GetFolderPath($_)) "$name.lnk"}
$logs=New-Item -ItemType Directory "$base/build/installer-check-$([guid]::NewGuid())"
foreach($path in @($root)+$links){if(Test-Path -LiteralPath $path){throw "Test path in use · $path"}}
$installer=New-Object -ComObject WindowsInstaller.Installer
$shell=New-Object -ComObject WScript.Shell
function Read-ConduitPackage([string]$path){
    $db=$installer.OpenDatabase($path,0)
    $view=$db.OpenView('SELECT * FROM Property')
    [void]$view.Execute()
    $props=@{}
    while($row=$view.Fetch()){$props[$row.StringData(1)]=$row.StringData(2)}
    [void]$view.Close()
    if($props.ProductName -ne $name -or [guid]$props.UpgradeCode -ne $TestFamily){throw 'Wrong MSI family'}
    $props.Path=$path
    $props
}
function Invoke-ConduitMsi([string]$action,[string]$target,[string]$step,[int]$expected=0){
    $log="$logs/$step.log"
    $process=Start-Process msiexec.exe -WindowStyle Hidden -PassThru -Wait -ArgumentList (
        '{0} "{1}" /qn /norestart /L*v "{2}"' -f $action,$target,$log)
    if($process.ExitCode -ne $expected){throw "$step returned $($process.ExitCode) · $log"}
    Write-Host "PASS $step · $($process.ExitCode)"
}
function Get-ConduitRegistration($package){
    foreach($hive in 'HKCU','HKLM'){
        $key="${hive}:\Software\Microsoft\Windows\CurrentVersion\Uninstall\$($package.ProductCode)"
        if(Test-Path -LiteralPath $key){Get-ItemProperty -LiteralPath $key}
    }
}
function Test-ConduitInstallation($package){
    if($installer.ProductInfo($package.ProductCode,'AssignmentType') -ne '0'){throw 'Expected per-user installation'}
    $entry=Get-ConduitRegistration $package
    if($entry.DisplayName -ne $name -or $entry.DisplayVersion -ne $package.ProductVersion -or
       $entry.UninstallString -notlike "*$($package.ProductCode)*" -or $entry.SystemComponent -eq 1){
        throw 'Missing Programs and Features entry'
    }
    $programs=(New-Object -ComObject Shell.Application).Namespace('shell:::{7b81be6a-ce2b-4676-a29e-eb907a5126c5}')
    if(@($programs.Items() | Where-Object Name -eq $name).Count -ne 1){throw 'Expected one Control Panel entry'}
    $source=Join-Path (Split-Path $package.Path) Conduit
    $files=@(Get-ChildItem -LiteralPath $source -File -Force -Recurse)
    foreach($file in $files){
        $relative=[IO.Path]::GetRelativePath($source,$file.FullName)
        $installed=Join-Path $root $relative
        if((Get-FileHash -LiteralPath $file.FullName).Hash -ne (Get-FileHash -LiteralPath $installed).Hash){
            throw "Wrong installed file · $relative"
        }
    }
    Write-Host "PASS $($package.ProductVersion) registered and $($files.Count) files verified"
    foreach($link in $links){
        if(!(Test-Path -LiteralPath $link)){throw "Missing shortcut · $link"}
        $shortcut=$shell.CreateShortcut($link)
        if($shortcut.TargetPath -ne "$root\Conduit.exe" -or $shortcut.WorkingDirectory.TrimEnd('\') -ne $root){
            throw "Unexpected shortcut target · $($shortcut.TargetPath)"
        }
        $report="$logs/$([guid]::NewGuid()).txt"
        $exit=$shell.Run(('"{0}" --smoke-test "{1}" --check-playback' -f $link,$report),0,$true)
        if($exit -ne 0 -or !(Test-Path $report) -or (Get-Content $report -Raw) -notlike 'Loaded * modes and * reflectors*'){
            throw "Shortcut smoke test failed · $link"
        }
        Write-Host "PASS $link"
    }
}
$packages=foreach($version in '0.1.0','0.1.1'){
    $built=Get-ChildItem "$base/build/msi-*/$name.msi" -File |
        ForEach-Object {Read-ConduitPackage $_.FullName} |
        Where-Object ProductVersion -eq $version | Select-Object -First 1
    if($built){$built}
    else{
        $file=& "$base/installer.ps1" -Version $version -TestFamily $TestFamily
        Read-ConduitPackage $file.FullName | Where-Object ProductVersion -eq $version
    }
}
if($packages.Count -ne 2 -or !$packages[0].Path -or !$packages[1].Path){throw 'Expected two installer fixtures'}
$oldOptions=$env:JAVA_TOOL_OPTIONS
if(!('CancelUpgrade' -as [type])){Add-Type -Path "$PSScriptRoot/CancelUpgrade.cs"}
$jdk=$env:JAVA_HOME
if(!$jdk){$jdk=(Get-Item "$base/../.git/build/jdk*/bin/javac.exe" | Select-Object -First 1).Directory.Parent.FullName}
$portable=Join-Path $logs.FullName 'portable'
[IO.Compression.ZipFile]::ExtractToDirectory("$base/dist/Conduit-Windows-x64.zip",$portable)
$portable=Join-Path $portable Conduit
& "$jdk/bin/javac.exe" -encoding UTF-8 -cp "$portable/app/*" -d $logs.FullName "$PSScriptRoot/InstallerProfileTest.java"
if($LASTEXITCODE){throw 'Installer profile test compilation failed'}
function Invoke-ConduitProfile([string]$phase,[string]$app){
    & "$jdk/bin/java.exe" -ea '-Dconduit.layoutTest=true' "-Djava.library.path=$app" -cp "$app/app/*;$logs" `
        local.relay.voice.InstallerProfileTest $phase $logs.FullName $TestFamily
    if($LASTEXITCODE){throw "Installer profile check failed · $phase"}
}
$preserved=@{}
function Test-ConduitProfile([string]$app){
    Invoke-ConduitProfile check $app
    foreach($file in $preserved.Keys){
        if((Get-FileHash -LiteralPath $file).Hash -ne $preserved[$file]){throw "Changed user or portable file · $file"}
    }
    Write-Host 'PASS test contact, log, recording, model and separate portable payload'
}
try{
    $env:JAVA_TOOL_OPTIONS='-Dconduit.layoutTest=true "-Duser.dir='+$logs.FullName+'"'
    Invoke-ConduitProfile seed $portable
    $data=Join-Path "$logs/build" (Get-Content "$logs/profile.txt" -Raw)
    foreach($file in 'Contacts/contact.json','Log/call.json','Log/call.pcm','Models/base.en.bin'){
        $path=Join-Path $data $file
        New-Item -ItemType Directory -Force (Split-Path $path) | Out-Null
        Set-Content -LiteralPath $path -Value "test fixture $TestFamily $file"
    }
    foreach($file in Get-ChildItem -LiteralPath $data,$portable -Recurse -File -Force){
        $preserved[$file.FullName]=(Get-FileHash -LiteralPath $file.FullName).Hash
    }
    Invoke-ConduitMsi /i $packages[0].Path install
    Test-ConduitInstallation $packages[0]
    Test-ConduitProfile $root
    $missing=Join-Path $root README.md
    if((Resolve-Path -LiteralPath $missing).Path -ne "$root\README.md"){throw 'Unexpected repair target'}
    Remove-Item -LiteralPath $missing
    Invoke-ConduitMsi /fa $packages[0].ProductCode repair
    if(!(Test-Path -LiteralPath $missing)){throw 'Repair did not restore README'}
    $replacement=Join-Path (Split-Path $packages[1].Path) 'Conduit/app/Conduit.jar'
    [CancelUpgrade]::Run($packages[1].Path,"$root/app/Conduit.jar",$replacement,"$logs/cancel.log")
    if($installer.ProductState($packages[1].ProductCode) -eq 5){throw 'Cancelled upgrade retained its registration'}
    Test-ConduitInstallation $packages[0]
    Test-ConduitProfile $root
    Write-Host 'PASS cancelled after JAR replacement, restored original app and shortcuts'
    Invoke-ConduitMsi /i $packages[1].Path upgrade
    if($installer.ProductState($packages[0].ProductCode) -eq 5){throw 'Old registration retained'}
    Invoke-ConduitMsi /i $packages[0].Path downgrade 1603
    if(!(Select-String -Quiet -Path "$logs/downgrade.log" -SimpleMatch "A newer version of $name is already installed.")){
        throw 'Unexpected downgrade error'
    }
    Test-ConduitInstallation $packages[1]
    Test-ConduitProfile $root
}finally{
    $env:JAVA_TOOL_OPTIONS=$oldOptions
    try{
        foreach($package in $packages){
            if($installer.ProductState($package.ProductCode) -eq 5){
                Invoke-ConduitMsi /x $package.ProductCode "uninstall-$($package.ProductVersion)"
            }
        }
        if(Test-Path "$logs/profile.txt"){Test-ConduitProfile $portable}
    }finally{
        if(Test-Path "$logs/profile.txt"){Invoke-ConduitProfile cleanup $portable}
    }
}
foreach($path in @($root)+$links){if(Test-Path -LiteralPath $path){throw "Left behind · $path"}}
foreach($package in $packages){
    if(Get-ConduitRegistration $package){
        throw 'Left behind a Programs and Features entry'
    }
}
Write-Host "PASS isolated upgrade and removal · $logs"
