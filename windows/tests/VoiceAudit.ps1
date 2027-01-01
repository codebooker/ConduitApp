# Run from a full checkout after build.ps1, with LLVM_MINGW configured.
$ErrorActionPreference='Stop'
Push-Location "$PSScriptRoot/../.."
try {
    # Compare object IDs so a renamed copy also fails. No historical source is extracted.
    $retired=@{}
    Get-Content "$PSScriptRoot/retired-blobs.txt" | ForEach-Object {
        if($_ -notmatch '^[a-f0-9]{40}$'){throw 'Invalid retired object ID'}
        $retired[$_]=$true
    }
    if($retired.Count -ne 647){throw 'Incomplete retired object list'}
    git ls-files -s | ForEach-Object {
        $entry=$_ -split '\s+',4
        if($retired.ContainsKey($entry[1]) -or $entry[3] -match '(^|/)ambe2?/'){
            throw "Retired file in index: $($entry[3])"
        }
    }
    if($LASTEXITCODE){throw 'Git index scan failed'}
    Write-Output "PASS no matches for $($retired.Count) distinct retired Git blobs"
    Set-Location windows
    $dll='dist/Conduit/relay.dll'
    $hash=(Get-FileHash build/native-rust/radio/librelay.dll).Hash
    if((Get-FileHash $dll).Hash -ne $hash){throw 'App DLL differs from native build'}
    $zip=[IO.Compression.ZipFile]::OpenRead((Resolve-Path dist/Conduit-Windows-x64.zip))
    try {
        foreach($name in 'relay.dll','licenses/RustNotices.html','licenses/Additional-notices.txt','licenses/P25.md','licenses/Codec2-LGPL.txt'){
            $entry=$zip.GetEntry("Conduit/$name")
            if(!$entry.Length){throw "Missing $name"}
            $stream=$entry.Open()
            try {
                if((Get-FileHash -InputStream $stream).Hash -ne (Get-FileHash "dist/Conduit/$name").Hash){throw "ZIP mismatch: $name"}
            } finally { $stream.Dispose() }
        }
        if($zip.Entries.FullName -match '(?i)(ambe2?|mbelib|basicop2)'){throw 'Unexpected ZIP entry'}
    } finally { $zip.Dispose() }
    $symbols=& "$env:LLVM_MINGW/bin/llvm-nm.exe" $dll
    if($LASTEXITCODE){throw 'DLL symbol inspection failed'}
    $imports=& "$env:LLVM_MINGW/bin/llvm-objdump.exe" -p $dll
    if($LASTEXITCODE){throw 'DLL import inspection failed'}
    foreach($name in 'conduit_encode49','conduit_pack49','conduit_r2_star_word','conduit_r2_rx_frame','conduit_r2_rx_init',
                     'Java_local_relay_voice_Imbe_listen','Java_local_relay_voice_PcmFilter_swapProfile','Java_local_relay_voice_PcmFilter_peak'){
        if(!($symbols -match " T $name$")){throw "Missing $name"}
    }
    if(($symbols+$imports) -match '(?i)ambe|\bmbe_|mbelib|basicop2'){throw 'Retired symbol or import'}
    Write-Output "PASS Rust symbols, imports, packaged notices and DLL SHA-256 $hash"
} finally { Pop-Location }
