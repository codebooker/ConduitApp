# From a local Windows checkout after build.ps1 -TestOnly. No live credentials or radio connections.
param([switch]$InteractiveDesktop)
$ErrorActionPreference='Stop'
Set-Location "$PSScriptRoot/.."
$jdk=$env:JAVA_HOME
if(!$jdk){$jdk=(Get-Item ../.git/build/jdk*/bin/javac.exe | Select-Object -First 1).Directory.Parent.FullName}
$classes=(Get-ChildItem build/classes-* -Directory | Where-Object {Test-Path "$($_.FullName)/earth.dat"} | Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
if(!$classes){throw 'Build the Windows app first'}
$cp="$classes;build/jars/zxing.jar;build/jars/jsvg.jar;build/jars/flatlaf.jar;build/jars/json.jar;build/jars/gson.jar;build/tests"
& "$jdk/bin/javac" -encoding UTF-8 -cp $cp -d build/tests tests/DigiQslTest.java tests/WindowsDigiTest.java tests/ParityAuditTest.java tests/GridLookupTest.java tests/LayoutCheck.java tests/PlaybackCheck.java tests/PresetSyncTest.java ../android/tests/DPlusReceiveTest.java ../android/tests/Loop.java ../android/tests/TgifTest.java ../android/tests/ReflectorIdleTest.java ../android/tests/DmrHeartbeatTest.java ../android/tests/NxdnDirectoryTest.java
if($LASTEXITCODE){throw 'Review test compilation failed'}
foreach($test in 'DigiQslTest','WindowsDigiTest'){
    & "$jdk/bin/java" -ea '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp "local.relay.voice.$test"
    if($LASTEXITCODE){throw "Offline DigiQSL check failed at $test"}
}
if($InteractiveDesktop){
    # Requires a normal, unlocked Windows session that can give the two test windows focus.
    & "$jdk/bin/javac" -encoding UTF-8 -cp $cp -d build/tests tests/BackgroundReply.java tests/WindowsSpeakerPathTest.java tests/WindowsBackgroundTest.java tests/WindowsSettingsSearchTest.java tests/WindowsDigiDesktopTest.java tests/WindowsRecordFocusTest.java tests/WindowsPingStatsTest.java
    if($LASTEXITCODE){throw 'Interactive test compilation failed'}
    & "$jdk/bin/java" -ea '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp local.relay.voice.WindowsDigiDesktopTest
    if($LASTEXITCODE){throw 'DigiQSL desktop layout failed'}
    & "$jdk/bin/java" -ea '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp local.relay.voice.WindowsRecordFocusTest
    if($LASTEXITCODE){throw 'Offline audio recording focus failed'}
    & "$jdk/bin/java" -ea '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp local.relay.voice.WindowsPingStatsTest
    if($LASTEXITCODE){throw 'Home Stats ping check failed'}
    & "$jdk/bin/java" -ea '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp local.relay.voice.WindowsSettingsSearchTest
    if($LASTEXITCODE){throw 'Settings navigation test failed'}
    & "$jdk/bin/java" -ea '-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider' '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp local.relay.voice.WindowsBackgroundTest
    if($LASTEXITCODE){throw 'Background call test failed'}
}
# The portable reflector fixtures open assets/m17.tsv from the Android tree.
$reflectorCp="$classes;$PWD/build/jars/*;$PWD/build/tests"
Push-Location ../android
try{
    & "$jdk/bin/java" -ea '-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider' -cp $reflectorCp local.relay.voice.ReflectorIdleTest
    if($LASTEXITCODE){throw 'Reflector recovery and handoff checks failed'}
}finally{Pop-Location}
foreach($test in 'NxdnDirectoryTest','ParityAuditTest'){
    & "$jdk/bin/java" -ea '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp "local.relay.voice.$test"
    if($LASTEXITCODE){throw "Failed $test"}
}
& "$jdk/bin/java" -ea '-Djava.library.path=build' '-Dconduit.layoutTest=true' '-Dconduit.routeTest=true' -cp $cp local.relay.voice.PresetSyncTest
if($LASTEXITCODE){throw 'Connected presets or globe sync failed'}
& "$jdk/bin/java" -ea '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp local.relay.voice.GridLookupTest
if($LASTEXITCODE){throw 'Caller grid lookup failed'}
foreach($scale in '1.25','1.5','1'){
    Write-Output "Java UI scale $scale"
    & "$jdk/bin/java" -ea "-Dsun.java2d.uiScale=$scale" '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp local.relay.voice.LayoutCheck
    if($LASTEXITCODE){throw "Layout check failed at $scale"}
}
foreach($scenario in 'stalled','queued','hello','duplicate','confirm','boundary','subscribe','expiry','handoff'){
    & "$jdk/bin/java" -ea '-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider' '-Djava.library.path=build' -cp $cp local.relay.voice.DmrHeartbeatTest $scenario
    if($LASTEXITCODE){throw "DMR loopback failed at $scenario"}
}
& "$jdk/bin/java" -ea '-Djava.library.path=build' '-Dconduit.layoutTest=true' -cp $cp local.relay.voice.PlaybackCheck
if($LASTEXITCODE){throw 'Silent playback check failed'}
