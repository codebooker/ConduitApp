#requires -Version 7.4
# Release engineering only. The signing key stays in the caller's key provider.
. "$PSScriptRoot/ReleaseVersion.ps1"
function New-ConduitManifest {
    param(
        [Parameter(Mandatory)][Security.Cryptography.RSA]$SigningKey,
        [Parameter(Mandatory)][string]$Notes,
        [Parameter(Mandatory)][string]$OutputDirectory
    )
    $ErrorActionPreference='Stop'
    if($SigningKey.KeySize -lt 2048){throw 'Release signing requires at least RSA-2048'}
    if(!$Notes.Trim() -or $Notes.Length -gt 4096){throw 'Expected 1 to 4096 characters of release notes'}
    $version=Get-ConduitVersion
    $out=New-Item -ItemType Directory -Path $OutputDirectory -ErrorAction Stop
    $files=@()
    try{
        $packages=[ordered]@{}
        foreach($type in 'zip','msi'){
            $name="Conduit-Windows-x64.$type"
            $stream=[IO.File]::OpenRead("$PSScriptRoot/dist/$name")
            $files+=$stream
            if(!$stream.Length -or $stream.Length -gt [int]::MaxValue){throw "Invalid file size · $name"}
            $packages[$type]=[ordered]@{
                name=$name
                bytes=$stream.Length
                sha256=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($stream))
            }
        }
        # Hold both read handles through verification and signing to prevent
        # another build from substituting an unchecked file under the same name.
        & "$PSScriptRoot/tests/MsiPayload.ps1" | Out-Host
        $unpacked=New-Item -ItemType Directory "$PSScriptRoot/build/release-$([guid]::NewGuid())"
        [IO.Compression.ZipFile]::ExtractToDirectory("$PSScriptRoot/dist/Conduit-Windows-x64.zip",$unpacked.FullName)
        Test-ConduitVersion "$unpacked/Conduit"
        if((Get-ConduitVersion) -cne $version){throw 'VERSION changed during packaging'}
        $record=[ordered]@{
            schema=1
            product='Conduit'
            platform='windows-x64'
            version=$version
            notes=$Notes
            packages=$packages
        }
        $data=[Text.Encoding]::UTF8.GetBytes(($record|ConvertTo-Json -Depth 5 -Compress))
        $signature=$SigningKey.SignData($data,[Security.Cryptography.HashAlgorithmName]::SHA256,
            [Security.Cryptography.RSASignaturePadding]::Pkcs1)
        [IO.File]::WriteAllBytes("$out/release.sig",$signature)
        [IO.File]::WriteAllBytes("$out/release.json",$data)
    }finally{foreach($stream in $files){$stream.Dispose()}}
}
