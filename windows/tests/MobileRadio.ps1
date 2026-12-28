# Run after build.ps1 -TestOnly. Uses synthetic audio, simulated clocks and loopback servers.
$ErrorActionPreference='Stop'
Set-Location "$PSScriptRoot/.."
$jdk=$env:JAVA_HOME
if(!$jdk){$jdk=(Get-Item ../.git/build/jdk*/bin/javac.exe | Select-Object -First 1).Directory.Parent.FullName}
$classes=(Get-ChildItem build/classes-* -Directory | Where-Object {Test-Path "$($_.FullName)/earth.dat"} | Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName
if(!$classes){throw 'Build Windows first'}
$cp="$classes;build/jars/zxing.jar;build/jars/jsvg.jar;build/jars/flatlaf.jar;build/jars/json.jar;build/jars/gson.jar;build/tests"
$tests='AslRouteTest','AslResolverTest','EchoDirectoryTest','EchoPlayoutTest','EchoLinkTest','EchoPeerTest','EchoMobileStallTest','EchoProxyTest','EchoRenewalTest','EchoSessionTest','IaxCallTest','IaxLivenessTest','IaxPeerTest','IaxJitterTest','IaxLinkTest','IaxFamilyTest','IaxLoopbackTest','ReceiveLevelTest','SessionDnsTest','DPlusReceiveTest';
# Compile only the portable tests. Android Incoming.Call and the AudioTrack playback
# cursor have no Windows implementation. WindowsRecoveryTest exercises Session instead.
$speech=Get-Content -Encoding utf8 ../android/tests/LevelSpeechTest.java -Raw
$speech=$speech.Remove($speech.IndexOf('    static void m17Loss()'),$speech.IndexOf('    static double pitchHz(')-$speech.IndexOf('    static void m17Loss()'))
$speech=$speech.Remove($speech.IndexOf('    static void fadedReplies()'),$speech.IndexOf('    public static void main(')-$speech.IndexOf('    static void fadedReplies()'))
$speech.Replace('fadedReplies();','').Replace('m17PacketReturn();','').Replace('m17Loss();','') | ForEach-Object {[IO.File]::WriteAllText("$PSScriptRoot/../build/LevelSpeechTest.java",$_)}

$signal=Get-Content -Encoding utf8 ../android/tests/RadioSignalTest.java -Raw
function Get-PortableMethods([string]$start,[string]$end){
    $a=$signal.IndexOf($start)
    $b=$signal.IndexOf($end)
    if($a -lt 0 -or $b -le $a){throw 'Recheck the Android audio test boundaries'}
    return $signal.Substring($a,$b-$a)
}
$subset="package local.relay.voice; class RadioSignalTest {" +
    (Get-PortableMethods 'static void voicedGap()' 'static void transientLoss()') +
    (Get-PortableMethods 'static void continuous()' 'public static void main(') +
    'public static void main(String[] args){voicedGap();fractionalGap();continuous();averages();finalBlock();}}'
[IO.File]::WriteAllText("$PSScriptRoot/../build/RadioSignalTest.java",$subset)
$files=$tests |ForEach-Object {"../android/tests/$_.java"}
& "$jdk/bin/javac" -encoding UTF-8 -cp $cp -d build/tests $files build/RadioSignalTest.java build/LevelSpeechTest.java tests/WindowsSpeechTest.java tests/EchoStallTest.java ../android/src/Speaker.java radio/MicReader.java ../android/tests/Loop.java ../android/tests/TgifTest.java
if($LASTEXITCODE){throw 'Mobile radio test compilation failed'}
& "$jdk/bin/javac" -encoding UTF-8 -cp $cp -d build/tests tests/WindowsPttTest.java tests/WindowsReconnectTest.java tests/WindowsEchoTest.java tests/WindowsAslPathTest.java
if($LASTEXITCODE){throw 'Windows PTT test compilation failed'}
& "$jdk/bin/java" -ea '-Dconduit.layoutTest=true' '-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider' '-Djava.library.path=build' -cp $cp local.relay.voice.WindowsPttTest
if($LASTEXITCODE){throw 'Windows PTT checks failed'}
& "$jdk/bin/java" -ea '-Dconduit.layoutTest=true' '-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider' '-Djava.library.path=build' -cp $cp local.relay.voice.WindowsReconnectTest
if($LASTEXITCODE){throw 'Windows recovery checks failed'}
& "$jdk/bin/java" -ea '-Dconduit.echoSilentPeer=true' '-Dconduit.layoutTest=true' '-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider' '-Djava.library.path=build' -cp $cp local.relay.voice.WindowsEchoTest
if($LASTEXITCODE){throw 'Windows EchoLink route checks failed'}
foreach($case in $tests+@('WindowsAslPathTest','EchoStallTest','RadioSignalTest','WindowsSpeechTest','LevelSpeechTest')){
    Write-Output "Run $case"
    & "$jdk/bin/java" -ea '-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider' '-Djava.library.path=build' -cp $cp "local.relay.voice.$case"
    if($LASTEXITCODE){throw "Failed $case"}
}
