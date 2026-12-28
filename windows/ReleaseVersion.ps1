function Get-ConduitVersion {
    $text=(Get-Content -LiteralPath "$PSScriptRoot/VERSION" -Raw).Trim()
    if($text -cnotmatch '^[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,5}$'){throw 'Invalid Windows VERSION'}
    $v=[version]$text
    if($v.ToString() -cne $text -or $v.Major -gt 255 -or $v.Minor -gt 255 -or
       $v.Build -gt 65535 -or $v -le [version]'1.0.0'){
        throw 'Expected a canonical MSI version above the legacy launcher version 1.0.0'
    }
    $text
}

function Test-ConduitVersion([string]$Root){
    $Root=(Resolve-Path -LiteralPath $Root).Path
    $expected=Get-ConduitVersion
    $info=(Get-Item -LiteralPath "$Root/Conduit.exe").VersionInfo
    $numeric="$($info.FileMajorPart).$($info.FileMinorPart).$($info.FileBuildPart)"
    if($info.ProductVersion -cne $expected -or $info.FileVersion -cne $expected -or $numeric -cne $expected){
        throw "Unexpected Conduit.exe version · expected $expected, found $numeric"
    }
    $options=@(Get-Content -LiteralPath "$Root/app/Conduit.cfg" | Where-Object { $_.StartsWith('java-options=-Djpackage.app-version=') })
    if($options.Count -ne 1 -or $options[0] -cne "java-options=-Djpackage.app-version=$expected"){
        throw 'Launcher configuration does not match VERSION'
    }
    $jar=[IO.Compression.ZipFile]::OpenRead("$Root/app/Conduit.jar")
    try{
        $entry=$jar.GetEntry('version.txt')
        if(!$entry){throw 'Missing application version'}
        $reader=[IO.StreamReader]::new($entry.Open())
        try{if($reader.ReadToEnd().Trim() -cne $expected){throw 'Application version does not match VERSION'}}
        finally{$reader.Dispose()}
    }finally{$jar.Dispose()}
}
