#requires -Version 7.4
# Check the actual distribution package without installing or modifying it.
$ErrorActionPreference='Stop'
$base=(Resolve-Path "$PSScriptRoot/..").Path
. "$base/ReleaseVersion.ps1"
. "$base/PackageNotices.ps1"
# Read the actual sequence numbers. A decompiler may infer a different
# MajorUpgrade schedule from the same MSI action table.
$installer=New-Object -ComObject WindowsInstaller.Installer
$db=$installer.OpenDatabase((Resolve-Path "$base/dist/Conduit-Windows-x64.msi").Path,0)
$view=$db.OpenView('SELECT * FROM InstallExecuteSequence')
[void]$view.Execute()
$sequence=@{}
while($row=$view.Fetch()){$sequence[$row.StringData(1)]=$row.IntegerData(3)}
[void]$view.Close()
if(!(0 -lt $sequence.InstallFiles -and $sequence.InstallFiles -lt $sequence.InstallExecute -and
     $sequence.InstallExecute -lt $sequence.RemoveExistingProducts -and
     $sequence.RemoveExistingProducts -lt $sequence.InstallFinalize)){
    throw 'Upgrade must execute file changes before removing the old registration and before finalizing'
}
Write-Output 'PASS MSI executes replacement files before removing the prior product'
$work=New-Item -ItemType Directory "$base/build/msi-inspect-$([guid]::NewGuid())"
& "$base/build/wix4/wix.exe" msi decompile "$base/dist/Conduit-Windows-x64.msi" -x "$work/files" -o "$work/check.wxs"
if($LASTEXITCODE){throw 'MSI extraction failed'}
[xml]$xml=Get-Content "$work/check.wxs" -Raw
$package=$xml.Wix.Package
if($package.Version -cne (Get-ConduitVersion)){throw 'MSI version does not match VERSION'}
if($package.Name -ne 'Conduit' -or $package.Scope -ne 'perUser' -or
   [guid]$package.UpgradeCode -ne [guid]'08dacc94-8f48-4afb-8cd2-484456b2f618'){throw 'Unexpected MSI registration'}
$zip=[IO.Compression.ZipFile]::OpenRead("$base/dist/Conduit-Windows-x64.zip")
try{
    $files=$xml.GetElementsByTagName('File')
    if($files.Count -ne @($zip.Entries|Where-Object Name).Count){throw 'MSI file count differs from ZIP'}
    $paths=[Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach($file in $files){
        $path=$file.Name
        $dir=$file.ParentNode.ParentNode
        while($dir.Id -ne 'INSTALLFOLDER'){
            if($dir.LocalName -ne 'Directory'){throw "Unexpected MSI directory · $path"}
            $path="$($dir.Name)/$path"
            $dir=$dir.ParentNode
        }
        if(!$paths.Add($path)){throw "Duplicate MSI destination · $path"}
        $entry=$zip.GetEntry("Conduit/$path")
        if(!$entry){throw "Missing ZIP file · $path"}
        $stream=$entry.Open()
        try{$hash=(Get-FileHash -InputStream $stream -Algorithm SHA256).Hash}finally{$stream.Dispose()}
        if((Get-FileHash -LiteralPath "$work/files/File/$($file.Id)").Hash -ne $hash){
            throw "MSI file differs from ZIP · $path"
        }
        if($path -eq 'Conduit.exe'){$target="[#"+$file.Id+"]"}
    }
    foreach($name in $noticeHashes.Keys){
        $path="licenses/$name"
        $entry=$zip.GetEntry("Conduit/$path")
        if(!$paths.Contains($path) -or !$entry){throw "Missing package notice $name"}
        $stream=$entry.Open()
        try{if((Get-FileHash -InputStream $stream).Hash -ne $noticeHashes[$name]){throw "Unexpected package notice $name"}}
        finally{$stream.Dispose()}
    }
    Write-Output 'PASS all three public license documents match the pinned snapshot in ZIP and MSI'
    Write-Output "PASS $($files.Count) MSI destinations and file hashes match the ZIP"
}finally{$zip.Dispose()}
$shortcuts=$xml.GetElementsByTagName('Shortcut')
foreach($where in 'DesktopFolder','ProgramMenuFolder'){
    $links=@($shortcuts|Where-Object Directory -eq $where)
    if($links.Count -ne 1 -or $links[0].Target -ne $target -or $links[0].WorkingDirectory -ne 'INSTALLFOLDER' -or
       $links[0].Name -ne 'Conduit'){throw "Invalid $where shortcut"}
}
Write-Output "PASS Conduit $($package.Version) per-user registration, upgrade code and both shortcut targets"
