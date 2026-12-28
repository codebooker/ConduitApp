#requires -Version 7.4
# Run after build.ps1 on a Windows desktop with a playback device.
# Uses local test profiles, silent playback and private loopback radio fixtures.
param()
$ErrorActionPreference='Stop'
Push-Location "$PSScriptRoot/.."
. "$PSScriptRoot/../ReleaseVersion.ps1"
try {
    $jdk=$env:JAVA_HOME
    if(!$jdk){$jdk=(Get-Item ../.git/build/jdk*/bin/javac.exe | Select-Object -First 1).Directory.Parent.FullName}
    $folder=New-Item -ItemType Directory "build/portable-$([guid]::NewGuid())"
    $root=Join-Path $folder.FullName 'Conduit'
    $classes=New-Item -ItemType Directory "$folder/tests"
    [System.IO.Compression.ZipFile]::ExtractToDirectory((Resolve-Path 'dist/Conduit-Windows-x64.zip').Path,$folder.FullName)
    $built=(Resolve-Path 'dist/Conduit').Path
    Test-ConduitVersion $root
    . "$PSScriptRoot/../PackageNotices.ps1"
    Test-ConduitNotices $root
    $files=@(Get-ChildItem -LiteralPath $root -Recurse -File -Force)
    $expected=@(Get-ChildItem -LiteralPath $built -Recurse -File -Force |
        ForEach-Object {[IO.Path]::GetRelativePath($built,$_.FullName)})
    $actual=@($files | ForEach-Object {[IO.Path]::GetRelativePath($root,$_.FullName)})
    $difference=Compare-Object -ReferenceObject $expected -DifferenceObject $actual -CaseSensitive
    if($difference){throw "Portable file list differs from build · $($difference.InputObject -join ', ')"}
    foreach($file in $files){
        $name=[IO.Path]::GetRelativePath($root,$file.FullName)
        $original=Join-Path 'dist/Conduit' $name
        if((Get-FileHash -LiteralPath $file.FullName).Hash -ne (Get-FileHash -LiteralPath $original).Hash){
            throw "Portable file differs from the Windows build · $name"
        }
    }
    foreach($name in 'README.md','GEONAMES.txt','licenses/DEPENDENCIES.md','licenses/RustNotices.html','licenses/Additional-notices.txt','licenses/Codec2-notices.txt','tiny.en.bin','runtime/bin/server/jvm.dll','runtime/bin/javaaccessbridge.dll','runtime/bin/windowsaccessbridge-64.dll','app/Conduit.jar','relay.dll','ConduitSpeechAVX2.dll'){
        if(!(Test-Path -LiteralPath "$root/$name" -PathType Leaf)){throw "Missing portable file · $name"}
    }
    Write-Output "PASS $($files.Count) portable files match the full build by name and hash"
    & "$PSScriptRoot/HotkeyQueue.ps1" -Library "$root/relay.dll"
    foreach($testName in 'startup','relocated','accessibility'){
        if($testName -eq 'relocated'){
            $moved=Join-Path $folder.FullName 'Conduit portable copy'
            if((Get-Item -LiteralPath $root).Parent.FullName -ne $folder.FullName -or
               [IO.Path]::GetDirectoryName($moved) -ne $folder.FullName){throw 'Unexpected portable test path'}
            Move-Item -LiteralPath $root -Destination $moved -ErrorAction Stop
            $root=$moved
        }
        $report="$folder/$testName.txt"
        $options='-Dconduit.layoutTest=true'
        if($testName -eq 'accessibility'){
            # Enable the bridge for this child only. Leave the user's global
            # Java accessibility preferences and assistive tools untouched.
            $options+=' -Djavax.accessibility.assistive_technologies=com.sun.java.accessibility.AccessBridge'
        }
        $process=Start-Process -FilePath "$root/Conduit.exe" -WindowStyle Hidden -PassThru -WorkingDirectory $folder.FullName `
            -ArgumentList '--smoke-test',('"'+$report+'"'),'--check-playback' -Environment @{JAVA_TOOL_OPTIONS=$options}
        if($testName -eq 'accessibility'){
            $deadline=[DateTime]::UtcNow.AddSeconds(15)
            $loaded=$false
            while(!$process.WaitForExit(40) -and [DateTime]::UtcNow -lt $deadline){
                # jpackage may start a second Conduit.exe for the JVM.
                $instances=Get-Process -Name Conduit -ErrorAction SilentlyContinue |
                    Where-Object Path -eq "$root\Conduit.exe"
                if($instances.Modules.FileName -contains "$root\runtime\bin\javaaccessbridge.dll"){
                    $loaded=$true
                    break
                }
            }
        }
        if(!$process.WaitForExit(20000)){throw "Portable $testName timed out (PID $($process.Id))"}
        if($process.ExitCode -ne 0 -or !(Test-Path $report)){throw "Portable $testName failed"}
        if($testName -eq 'accessibility'){
            if(!$loaded){throw 'Bundled Java Access Bridge did not load'}
            Write-Output 'PASS relocated Conduit loaded its bundled Java Access Bridge'
        }
        if(!(Get-Content $report -Raw).Contains("Windows $(Get-ConduitVersion) ·")){throw 'Running app version mismatch'}
        Get-Content $report
    }
    foreach($helper in 'ConduitController.exe','Bluetooth/ConduitBluetooth.exe'){
        & "$root/$helper" --self-test
        if($LASTEXITCODE){throw "Helper failed · $helper"}
    }
    $provider=(Select-String -Path "$root/app/Conduit.cfg" -Pattern '^java-options=-Djava.nio.channels.spi.SelectorProvider=').Line.Replace('java-options=','')
    $tests='SpeechEngineTest','WindowsRecoveryTest','PitchTest','WindowsSpeechTest','WindowsCallerLevelTest','WindowsAndroidLevelTest','WindowsReplyTest','WindowsM17WireTest',
        'WindowsMicTest','WindowsMuteTest','WindowsJitterTest','WindowsRoutesTest','WindowsIaxHandoffTest',
        'WindowsEchoTest','WindowsEchoRetryTest','WindowsDmrTest','WindowsReflectorTest','WindowsBackgroundTest','WindowsPttTest','WindowsReconnectTest','WindowsRouteReturnTest',
        'WindowsAslHttpTest','WindowsAslPathTest','WindowsPreferencesTest','WindowsTrayTest','PlaybackCheck','LayoutCheck'
    # Put the extracted application ahead of build-time fixture dependencies.
    $cp="$root/app/*;$classes;build/tests"
    $shared='ReceiveLevelTest','EchoPeerTest','ReflectorIdleTest','DPlusReceiveTest','EchoRenewalTest','P25StreamTest','P25ReceiverTest','ReflectorOrderTest','RewindReceiveTest','DmrHandoffTest',
        'IaxCallTest','IaxJitterTest','IaxGsmTest','IaxLoopbackTest','M17TransmitTest','M17SessionTest'
    $sources=@($tests | ForEach-Object {"tests/$_.java"})
    $sources+=@('tests/ParityAuditTest.java','tests/BackgroundReply.java','tests/WindowsSpeakerPathTest.java')
    $sources+=@($shared | ForEach-Object {"../android/tests/$_.java"})
    $tests=$shared+$tests
    & "$jdk/bin/javac.exe" -encoding UTF-8 -cp $cp -d $classes @sources
    if($LASTEXITCODE){throw 'Portable test compilation failed'}
    # Independent synthetic Android exports generated with mobile and Windows JNI.
    & "$jdk/bin/javac.exe" -encoding UTF-8 -cp $cp -d $classes tests/WindowsM17Rows.java
    if($LASTEXITCODE){throw 'M17 comparison compilation failed'}
    $fixtures=@{
        mobile='2cc2484395d607650d6b992529d8348ad5e6bbd774170a239cb446b0dfca0dc8'
        windows='1f262efdacdf6da437273fcc5bc60cda413cd387147e9e7ab12ff8aced214258'
    }
    foreach($source in $fixtures.Keys){
        $rows="$folder/rows-$source"
        Expand-Archive -LiteralPath "../android/tests/fixtures/m17-$source-125dde66.zip" -DestinationPath $rows
        if((Get-FileHash -LiteralPath "$rows/replies.bin" -Algorithm SHA256).Hash -ne $fixtures[$source]){
            throw "Unexpected M17 reference samples from $source"
        }
        & "$jdk/bin/java.exe" -ea "-Djava.library.path=$root" -cp $cp local.relay.voice.WindowsM17Rows "$rows/replies.bin"
        if($LASTEXITCODE){throw "M17 playback mismatch against $source"}
    }
    $fixture="$folder/speech.raw"
    & "$PSScriptRoot/SpeechFixture.ps1" $fixture
    if(!(Test-Path $fixture)){throw 'Could not synthesize speech fixture'}
    $baseline=New-Item -ItemType Directory "$folder/baseline"
    Copy-Item "$root/relay.dll" $baseline
    & "$jdk/bin/java.exe" -ea "-Djava.library.path=$baseline" -cp $cp local.relay.voice.SpeechEngineTest "$root/tiny.en.bin" $fixture --baseline *> "$folder/baseline.log"
    if($LASTEXITCODE){Get-Content "$folder/baseline.log" -Tail 10;throw "Baseline transcription failed"}
    Get-Content "$folder/baseline.log" -Tail 1
    foreach($test in $tests){
        $mode=@()
        if($test -eq 'SpeechEngineTest'){$mode=@("$root/tiny.en.bin",$fixture)}
        if($test -eq 'ReflectorIdleTest'){$mode=@('setup',"$root/licenses/m17.tsv")}
        if($test -eq 'IaxLoopbackTest'){$mode=@('deadline')}
        if($test -in 'M17TransmitTest','M17SessionTest'){$mode=@("$root/licenses/m17.tsv")}
        if($test -eq 'WindowsBackgroundTest'){$mode=@('--external-foreground')}
        if($test -in 'WindowsDmrTest','WindowsReflectorTest'){$mode=@('--wake')}
        if($test -in 'WindowsDmrTest','WindowsReflectorTest','WindowsEchoTest','WindowsIaxHandoffTest'){$mode+='--background'}
        $dnsOptions=@()
        if($test -eq 'WindowsEchoRetryTest'){$dnsOptions=@("-Djdk.net.hosts.file=$PSScriptRoot/echo.hosts")}
        $log="$folder/$test.log"
        & "$jdk/bin/java.exe" -ea $provider @dnsOptions "-Djava.library.path=$root" '-Dconduit.layoutTest=true' '-Dconduit.denseM17=true' `
            '-Dconduit.echoSilentPeer=true' '-Dconduit.longOutage=false' '-Dconduit.routeTest=true' `
            '-Dconduit.silentOutputCheck=true' '-Dconduit.reviewTest=true' -cp $cp "local.relay.voice.$test" @mode *> $log
        if($LASTEXITCODE -or (Select-String -Quiet -Path $log -Pattern 'Exception in thread')){
            Get-Content $log -Tail 15
            throw "Failed $test · $log"
        }
        Get-Content $log -Tail 1
    }
    Write-Output "Portable checks passed · $folder"
} finally {
    if($fixture -and (Test-Path -LiteralPath $fixture)){Remove-Item -LiteralPath $fixture}
    Pop-Location
}
