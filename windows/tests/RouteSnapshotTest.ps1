# Run with the same JAVA_HOME and LLVM_MINGW used by build.ps1.
$ErrorActionPreference='Stop'
$folder=New-Item -ItemType Directory "$PSScriptRoot/../build/route-test-$([guid]::NewGuid())"
$exe=Join-Path $folder 'RouteSnapshotTest.exe'
& "$env:LLVM_MINGW/bin/clang++.exe" -std=c++17 -static "-I$env:JAVA_HOME/include" "-I$env:JAVA_HOME/include/win32" "$PSScriptRoot/RouteSnapshotTest.cpp" -liphlpapi -lws2_32 -o $exe
if($LASTEXITCODE){throw 'Route snapshot test compile failed'}
& $exe
if($LASTEXITCODE){throw 'Route snapshot test failed'}
