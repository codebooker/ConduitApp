param([Parameter(Mandatory)][string]$App)
$ErrorActionPreference='Stop'
$paths='(?i)(?:[A-Z]:[\\/]Users[\\/]|github\.com[\\/][^\\/]+[\\/][^\\/\s]+-backup)'
foreach($file in Get-ChildItem -LiteralPath $App -Recurse -File){
    if($file.Extension -eq '.pdb'){throw "Unexpected debug symbols in package: $($file.Name)"}
    if($file.Extension -notin '.dll','.exe','.json','.cfg','.xml','.txt','.md','.html'){continue}
    $raw=[Text.Encoding]::Latin1.GetString([IO.File]::ReadAllBytes($file.FullName))
    if($raw -match $paths -or $raw.Replace("`0",'') -match $paths){
        throw "Build path or private repository reference in $($file.Name)"
    }
}
Write-Output 'PASS no PDBs, Windows user paths or private repository links in packaged binaries and documents'
