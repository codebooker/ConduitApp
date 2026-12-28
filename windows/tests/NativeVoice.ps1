param([string]$App)
$ErrorActionPreference='Stop'
Push-Location "$PSScriptRoot/.."
try {
    $dir=New-Item -ItemType Directory "build/voice-$([guid]::NewGuid())"
    $cpp="$env:LLVM_MINGW/bin/clang++.exe"
    $imbe=Get-ChildItem ../android/Voice/imbe/*.cc -Exclude ImbeJNI.cc
    & $cpp -std=c++17 -O2 -static -fwrapv -DCONDUIT_PITCH_TEST -I../android/Voice/imbe ../android/tests/P25Pitch.cpp @imbe -o "$dir/pitch.exe"
    if($LASTEXITCODE){throw 'P25 pitch compile failed'}
    & "$dir/pitch.exe"
    if($LASTEXITCODE){throw 'P25 pitch or wire test failed'}
    Write-Output 'PASS P25 pitch, quiet vowels and all 88 wire bits'
    & $cpp -std=gnu++20 -static -O2 -I../android/Voice tests/MobileVoicePeer.cpp build/rust/x86_64-pc-windows-gnu/release/libconduit_mobile_voice.a -lkernel32 -lntdll -luserenv -lws2_32 -ldbghelp -lsynchronization -o "$dir/peer.exe"
    if($LASTEXITCODE){throw 'Mobile API peer compile failed'}
    & "$PSScriptRoot/SpeechFixture.ps1" "$dir/input.raw"
    & "$dir/peer.exe" "$dir/input.raw" "$dir/reference.raw"
    if($LASTEXITCODE){throw 'Peer encoding failed'}
    $cp="$dir;$App/app/*"
    & "$env:JAVA_HOME/bin/javac" -encoding UTF-8 -cp $cp -d $dir tests/MobileVoicePeerTest.java
    if($LASTEXITCODE){throw 'Peer test compile failed'}
    & "$env:JAVA_HOME/bin/java" -ea "-Djava.library.path=$App" -cp $cp local.relay.voice.MobileVoicePeerTest "$dir/input.raw" "$dir/reference.raw"
    if($LASTEXITCODE){throw 'Peer comparison failed'}
} finally {
    if($dir){foreach($name in 'input.raw','reference.raw'){
        if(Test-Path -LiteralPath "$dir/$name"){Remove-Item -LiteralPath "$dir/$name"}
    }}
    Pop-Location
}
