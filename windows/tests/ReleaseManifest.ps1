#requires -Version 7.4
$ErrorActionPreference='Stop'
$base=(Resolve-Path "$PSScriptRoot/..").Path
. "$base/ReleaseManifest.ps1"
$work="$base/build/manifest-test-$([guid]::NewGuid())"
$jdk=$env:JAVA_HOME
if(!$jdk){$jdk=(Get-Item "$base/../.git/build/jdk*/bin/javac.exe" | Select-Object -First 1).Directory.Parent.FullName}
$key=[Security.Cryptography.RSA]::Create(2048)
try{
    New-ConduitManifest -SigningKey $key -Notes 'Test only · 受信' -OutputDirectory $work
    [IO.File]::WriteAllBytes("$work/test.der",$key.ExportSubjectPublicKeyInfo())
}finally{$key.Dispose()}
& "$jdk/bin/javac.exe" -encoding UTF-8 --add-modules jdk.httpserver -cp "$base/build/jars/json.jar" -d $work "$base/WindowsRelease.java" "$base/WindowsReleaseFeed.java" "$PSScriptRoot/WindowsReleaseTest.java" "$PSScriptRoot/WindowsFeedTest.java"
if($LASTEXITCODE){throw 'Manifest test compilation failed'}
& "$jdk/bin/java.exe" -ea -cp "$work;$base/build/jars/json.jar" local.relay.voice.WindowsReleaseTest $work "$base/dist" (Get-ConduitVersion)
if($LASTEXITCODE){throw 'Manifest test failed'}
try{
    & "$jdk/bin/keytool.exe" -genkeypair -alias loopback -keyalg EC -dname CN=fixture.invalid -ext 'SAN=ip:127.0.0.1' -validity 1 -storetype PKCS12 -keystore "$work/loopback.p12" -storepass temporary
    if($LASTEXITCODE){throw 'Local TLS fixture failed'}
    & "$jdk/bin/java.exe" -ea --add-modules jdk.httpserver -cp "$work;$base/build/jars/json.jar" local.relay.voice.WindowsFeedTest $work "$base/dist"
    if($LASTEXITCODE){throw 'HTTPS staging test failed'}
}finally{Remove-Item -LiteralPath "$work/loopback.p12" -ErrorAction SilentlyContinue}
