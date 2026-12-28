$ErrorActionPreference='Stop'
Set-Location $PSScriptRoot
$cmake='C:/Program Files/Microsoft Visual Studio/2022/Community/Common7/IDE/CommonExtensions/Microsoft/CMake'
$env:PATH="$env:LLVM_MINGW/bin;$cmake/CMake/bin;$cmake/Ninja;$env:PATH"
$target='x86_64-pc-windows-gnu'
$voice=@('--locked','--offline','--release','--manifest-path','../rust/mobile/Cargo.toml','--target',$target,'--target-dir','build/rust')
$root=(Resolve-Path ..).Path
$oldFlags=$env:CARGO_ENCODED_RUSTFLAGS
try {
$mapFlags=@("--remap-path-prefix=$root=.","--remap-path-prefix=$($root.Replace('\','/'))=.")
$env:CARGO_ENCODED_RUSTFLAGS=($mapFlags+@('-C','link-self-contained=yes')) -join [char]31
cargo test @voice --lib
if($LASTEXITCODE){throw 'Rust voice tests failed'}
$env:CARGO_ENCODED_RUSTFLAGS=$mapFlags -join [char]31
cargo build @voice
if($LASTEXITCODE){throw 'Rust voice archive failed'}
} finally { $env:CARGO_ENCODED_RUSTFLAGS=$oldFlags }
$archive=(Resolve-Path "build/rust/$target/release/libconduit_mobile_voice.a").Path.Replace('\','/')
cmake -G Ninja -S . -B build/native-rust "-DCONDUIT_VOICE_ARCHIVE=$archive" -DCONDUIT_FAST_SPEECH_ONLY=OFF -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_COMPILER=clang -DCMAKE_CXX_COMPILER=clang++
if($LASTEXITCODE){throw "Configure failed"}
cmake --build build/native-rust --target relay ConduitController -j 10
if($LASTEXITCODE){throw "Native build failed"}
cmake -G Ninja -S . -B build/speech-fast-196 -DCONDUIT_FAST_SPEECH_ONLY=ON -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_COMPILER=clang -DCMAKE_CXX_COMPILER=clang++
if($LASTEXITCODE){throw "Accelerated speech configure failed"}
cmake --build build/speech-fast-196 --target ConduitSpeechAVX2 -j 10
if($LASTEXITCODE){throw "Accelerated speech build failed"}
$map=Get-Content build/native-rust/voice.map -Raw
foreach($name in 'conduit_encode49','conduit_pack49','conduit_r2_star_word','conduit_r2_rx_frame','conduit_r2_rx_init'){
    if($map -notmatch "\b$name\b"){throw "Missing Rust voice symbol $name"}
}
if($map -match '(?i)[\\/]ambe2?[\\/]|(?:ambe2?|mbe)_encode|(?:ambe2?|mbe)_decode|basicop2\.'){throw 'Retired voice object in link map'}
Write-Output 'PASS Rust encoder, channel packing, Star and receive symbols in Windows link map'
# Check the linked code, including static libraries, for accidental AVX use.
foreach($file in 'build/native-rust/radio/librelay.dll','build/speech-fast-196/ConduitSpeechAVX2.dll'){
    $listing="$file.disasm"
    & "$env:LLVM_MINGW/bin/llvm-objdump.exe" -d --no-show-raw-insn $file > $listing
    if($LASTEXITCODE){throw "Cannot inspect $file"}
    # Rust's standard library carries two CPU-dispatched memchr routines.
    # Only those exact functions may contain AVX in the baseline image.
    if(!$file.Contains('AVX2')){
        $special=$false
        foreach($line in [IO.File]::ReadLines((Resolve-Path $listing).Path)){
            if($line -match '^[0-9a-f]+ <(.+)>:$'){
                $special=$Matches[1] -cmatch '^_R\w+_6memchr4arch6x86_644avx210packedpairNt\w+_6Finder(9find_impl|19find_prefilter_impl)$'
            }elseif(!$special -and $line -match '^\s*[0-9a-f]+:\s+v[a-z0-9]+\b'){
                throw "Unexpected vector instruction in baseline DLL: $line"
            }
        }
        continue
    }
    $vector=Select-String -Quiet -Path $listing -Pattern '^\s*[0-9a-f]+:\s+v[a-z0-9]+\s'
    if([bool]$vector -ne $file.Contains('AVX2')){throw "Unexpected CPU instructions in $file"}
}
