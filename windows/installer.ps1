#requires -Version 7.4
param(
    [ValidatePattern('^\d{1,3}\.\d{1,3}\.\d{1,5}$')][string]$Version,
    [guid]$TestFamily=[guid]::Empty
)
$ErrorActionPreference='Stop'
. "$PSScriptRoot/ReleaseVersion.ps1"
$releaseVersion=Get-ConduitVersion
if(!$Version){$Version=$releaseVersion}
if($TestFamily -eq [guid]::Empty -and $Version -cne $releaseVersion){throw 'MSI version does not match VERSION'}
$v=[version]$Version
if($v.Major -gt 255 -or $v.Minor -gt 255 -or $v.Build -gt 65535 -or $v.ToString() -cne $Version){
    throw 'Expected a canonical MSI version from 0.0.0 through 255.255.65535'
}
$family=[guid]'08dacc94-8f48-4afb-8cd2-484456b2f618'
$name='Conduit'
$build=New-Item -ItemType Directory "$PSScriptRoot/build/msi-$([guid]::NewGuid())"
$output="$PSScriptRoot/dist/Conduit-Windows-x64.msi"
if($TestFamily -ne [guid]::Empty){
    if($TestFamily -eq $family){throw 'Tests must use an independent upgrade code'}
    $family=$TestFamily
    $name="Conduit Test $($family.ToString('N').Substring(0,12))"
    $output="$build/$name.msi"
}
$wix="$PSScriptRoot/build/wix4/wix.exe"
if(!(Test-Path -LiteralPath $wix)){
    & dotnet tool install wix --tool-path "$PSScriptRoot/build/wix4" --version 4.0.6 --add-source https://api.nuget.org/v3/index.json | Out-Host
    if($LASTEXITCODE){throw 'WiX tool installation failed'}
}
if((& $wix --version) -notmatch '^4\.0\.6\+'){throw 'Unexpected WiX tool version'}
# Build from the exact ZIP, never a previously installed or overlaid directory.
[IO.Compression.ZipFile]::ExtractToDirectory("$PSScriptRoot/dist/Conduit-Windows-x64.zip",$build.FullName)
$root=Join-Path $build.FullName Conduit
Test-ConduitVersion $root
if($TestFamily -ne [guid]::Empty){
    # Force a real binary replacement so rollback cannot pass by leaving
    # the original JAR untouched. Never modify the distributed payload.
    $jdk=$env:JAVA_HOME
    if(!$jdk){$jdk=(Get-Item "$PSScriptRoot/../.git/build/jdk*/bin/javac.exe" | Select-Object -First 1).Directory.Parent.FullName}
    Set-Content "$build/installer-test.txt" $Version
    & "$jdk/bin/jar.exe" --update --file "$root/app/Conduit.jar" -C $build.FullName installer-test.txt
    if($LASTEXITCODE){throw 'Could not create test JAR'}
    & "$jdk/bin/javap.exe" -classpath "$root/app/Conduit.jar" local.relay.voice.Conduit | Out-Null
    if($LASTEXITCODE){throw 'Invalid test JAR'}
}
foreach($required in 'Conduit.exe','app/Conduit.jar','runtime/bin/server/jvm.dll','runtime/bin/javaaccessbridge.dll',
                     'runtime/bin/windowsaccessbridge-64.dll','relay.dll','tiny.en.bin','Bluetooth/ConduitBluetooth.exe','ConduitController.exe'){
    if(!(Test-Path -LiteralPath "$root/$required" -PathType Leaf)){throw "Incomplete ZIP · $required"}
}
function ConvertTo-WixText([string]$value){[Security.SecurityElement]::Escape($value)}
function Get-ConduitId([string]$path){
    $bytes=[Text.Encoding]::UTF8.GetBytes("$family/$($path.ToLowerInvariant())")
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)).Substring(0,32)
}
$registry="Software\ConduitRadio\Installer\$family"
$xml=[Text.StringBuilder]::new()
$components=[Collections.Generic.List[string]]::new()
[void]$xml.AppendLine(@"
<Wix xmlns="http://wixtoolset.org/schemas/v4/wxs">
  <Package Name="$name" Manufacturer="Conduit Radio" Version="$Version" UpgradeCode="$family" Scope="perUser" InstallerVersion="500">
    <!-- Keep the previous registration until the replacement files are installed.
         Component GUIDs must remain stable across releases for this schedule. -->
    <MajorUpgrade Schedule="afterInstallExecute" DowngradeErrorMessage="A newer version of $name is already installed." />
    <MediaTemplate EmbedCab="yes" CompressionLevel="medium"/>
    <Icon Id="ConduitIcon.exe" SourceFile="$(ConvertTo-WixText "$root/Conduit.exe")"/>
    <Property Id="ARPPRODUCTICON" Value="ConduitIcon.exe"/>
    <Property Id="ARPHELPLINK" Value="https://conduitradio.app/"/>
    <StandardDirectory Id="DesktopFolder"/>
    <StandardDirectory Id="ProgramMenuFolder"/>
    <StandardDirectory Id="LocalAppDataFolder">
      <Directory Id="ProgramsRoot" Name="Programs">
        <Directory Id="INSTALLFOLDER" Name="$name">
"@)
function Write-ConduitDirectory([string]$path){
    $relative=[IO.Path]::GetRelativePath($root,$path)
    $dirId=Get-ConduitId "dir/$relative"
    if($path -ne $root){
        [void]$xml.AppendLine("<Directory Id='D$dirId' Name='$(ConvertTo-WixText ([IO.Path]::GetFileName($path)))'>")
    }
    foreach($file in Get-ChildItem -LiteralPath $path -File -Force | Sort-Object Name){
        $id=Get-ConduitId "file/$relative/$($file.Name)"
        $component=[guid]::ParseExact($id,'N')
        $components.Add("C$id")
        [void]$xml.AppendLine("<Component Id='C$id' Guid='$component'>")
        [void]$xml.AppendLine("<File Id='F$id' Source='$(ConvertTo-WixText $file.FullName)'/>")
        [void]$xml.AppendLine("<RegistryValue Root='HKCU' Key='$registry' Name='$id' Type='integer' Value='1' KeyPath='yes'/>")
        if($file.FullName -eq "$root\Conduit.exe"){
            foreach($location in 'DesktopFolder','ProgramMenuFolder'){
                [void]$xml.AppendLine("<Shortcut Id='Link$location' Directory='$location' Name='$name' Target='[#F$id]' WorkingDirectory='INSTALLFOLDER' Icon='ConduitIcon.exe'/>")
            }
        }
        [void]$xml.AppendLine('</Component>')
    }
    foreach($child in Get-ChildItem -LiteralPath $path -Directory -Force | Sort-Object Name){
        Write-ConduitDirectory $child.FullName
    }
    $components.Add("R$dirId")
    [void]$xml.AppendLine("<Component Id='R$dirId' Guid='$([guid]::ParseExact($dirId,'N'))'><RemoveFolder Id='Clean$dirId' On='uninstall'/><RegistryValue Root='HKCU' Key='$registry' Name='$dirId' Type='integer' Value='1' KeyPath='yes'/></Component>")
    if($path -ne $root){[void]$xml.AppendLine('</Directory>')}
}
Write-ConduitDirectory $root
[void]$xml.AppendLine('</Directory></Directory></StandardDirectory><Feature Id="Complete" Title="Conduit" Level="1">')
foreach($id in $components){
    [void]$xml.AppendLine("<ComponentRef Id='$id'/>")
}
[void]$xml.AppendLine('</Feature></Package></Wix>')
$xml.ToString() | Set-Content -Encoding utf8 "$build/Conduit.wxs"
& $wix build -arch x64 -pdbtype none -o "$build/package.msi" "$build/Conduit.wxs" | Out-Host
if($LASTEXITCODE){throw "MSI build failed · $build"}
Copy-Item -LiteralPath "$build/package.msi" -Destination $output -Force
Get-Item -LiteralPath $output
