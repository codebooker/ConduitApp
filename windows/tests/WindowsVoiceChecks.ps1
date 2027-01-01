# After build.ps1. Exercise the packaged DLL and Java classes with synthetic audio only.
param([string]$App)
$ErrorActionPreference='Stop'
Push-Location "$PSScriptRoot/.."
try {
    if(!$App){$App="$PWD/dist/Conduit"}
    $jdk=$env:JAVA_HOME
    $cpp="$env:LLVM_MINGW/bin/clang++.exe"
    $d=New-Item -ItemType Directory "build/interop-$([guid]::NewGuid())"
    $cp="$d;$App/app/*;$PWD/build/tests"
    $imbe=Get-ChildItem ../android/Voice/imbe/*.cc -Exclude ImbeJNI.cc
    & $cpp -std=c++17 -O2 -static -fwrapv -I../android/Voice/imbe tests/ImbeReference.cpp @imbe -o "$d/reference.exe"
    if($LASTEXITCODE){throw 'Reference build'}
    & $cpp -std=c++17 -O2 -static ../android/tests/VoiceEQTest.cpp -o "$d/equalizer.exe"
    if($LASTEXITCODE){throw 'Equalizer build'}
    & "$d/equalizer.exe"
    if($LASTEXITCODE){throw 'Native EQ'}
    & "$jdk/bin/javac" -encoding UTF-8 -cp $cp -d $d tests/WindowsP25Interop.java tests/WindowsFilterTest.java ../android/tests/P25SpeakerTest.java ../android/tests/SpeechEQTest.java
    if($LASTEXITCODE){throw 'Compile Windows voice tests'}
    foreach($t in 'SpeechEQTest','WindowsP25Interop','WindowsFilterTest'){
        & "$jdk/bin/java" -ea '-Dconduit.layoutTest=true' "-Djava.library.path=$App" -cp $cp "local.relay.voice.$t" $d.FullName
        if($LASTEXITCODE){throw $t}
    }
}finally{Pop-Location}
