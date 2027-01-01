param([switch]$TestOnly,[string]$AppOutput='dist')
$ErrorActionPreference='Stop'
Set-Location $PSScriptRoot
. "$PSScriptRoot/ReleaseVersion.ps1"
$releaseVersion=Get-ConduitVersion
$jdk = $env:JAVA_HOME
if (!$jdk) { $jdk = (Get-Item ../.git/build/jdk*/bin/javac.exe | Select-Object -First 1).Directory.Parent.FullName }
function Invoke-JdkTool($name, [string[]]$params) {
    & "$jdk/bin/$name.exe" @params
    if ($LASTEXITCODE) { throw "$name failed" }
}
New-Item -ItemType Directory -Force deps,build,build/input,dist | Out-Null
function Get-Dependency($file,$url,$hash) {
    if (!(Test-Path "deps/$file")) { Invoke-WebRequest $url -OutFile "deps/$file" }
    if ((Get-FileHash "deps/$file").Hash -ne $hash) { throw "Bad checksum for $file" }
    Copy-Item "deps/$file" build/jars
}
New-Item -ItemType Directory -Force build/jars | Out-Null
Get-Dependency zxing.jar https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar 8D8064C1636FDAEF7189DD9055C7D59950A8940A12F2293956446EC3C109FD82
Get-Dependency jsvg.jar https://repo.maven.apache.org/maven2/com/github/weisj/jsvg/1.6.1/jsvg-1.6.1.jar BB7E4A0AFB9CD1EE2CAA2CC7044BEFE4379080093795C6FB95CE1E475265DC82
Get-Dependency flatlaf.jar https://repo.maven.apache.org/maven2/com/formdev/flatlaf/3.6/flatlaf-3.6.jar 2DF1E3183600262A15F76AA4AE5ACC2C154E884F7672BDDAAAC66842A37CF3F0
Get-Dependency gson.jar https://repo.maven.apache.org/maven2/com/google/code/gson/gson/2.12.1/gson-2.12.1.jar EBEE13D5FB7477CD7F1CC010E0C356DF8CA80709715248DA97F79E35CCB4FBEC
Get-Dependency json.jar https://repo.maven.apache.org/maven2/org/json/json/20250107/json-20250107.jar 85D4C1AB192D3117FD02C7FFF1EC0FE63ADE45CF56DEF7FE950EF060CF06E99F
& "$PSScriptRoot/native.ps1"
Copy-Item build/native-rust/radio/librelay.dll build/relay.dll
Copy-Item build/speech-fast-196/ConduitSpeechAVX2.dll build/ConduitSpeechAVX2.dll
Copy-Item build/native-rust/ConduitController.exe build/ConduitController.exe
& ./build/ConduitController.exe --self-test
if($LASTEXITCODE){throw "Controller button check failed"}
$buildId=[guid]::NewGuid().ToString("N")
$classes="build/classes-$buildId"
New-Item -ItemType Directory -Force $classes | Out-Null
$dir="build/src-$buildId/local/relay/voice"
New-Item -ItemType Directory -Force $dir | Out-Null
Get-ChildItem ../android/src/*.java | Where-Object {!(Select-String -Path $_ -Pattern '^import android|android\.os\.' -Quiet)} | Copy-Item -Destination $dir
(Get-Content ../android/src/WrlApi.java -Raw).Replace("android.os.SystemClock.elapsedRealtime()","Master.now()") | Set-Content "$dir/WrlApi.java"
Copy-Item radio/*.java $dir
Copy-Item *.java $dir
# Reuse the mobile directory validation, lookup budget and cache. Windows
# supplies its monotonic clock, numeric IPv4 parser and daemon workers.
$stats=Get-Content ../android/src/AslDirectory.java -Raw -Encoding UTF8
$stats=$stats.Replace('import android.net.InetAddresses;','').Replace('import android.os.SystemClock;','').Replace('AslDirectory','AslStats')
$stats=$stats.Replace('InetAddresses.parseNumericAddress','AslDirectory.numeric').Replace('SystemClock.elapsedRealtime()','Master.now()').Replace('SystemClock::elapsedRealtimeNanos','System::nanoTime').Replace('SystemClock::elapsedRealtime','Master::now')
$stats=$stats.Replace('AslPortal.disconnect(c);','c.disconnect();').Replace('new ThreadPoolExecutor.DiscardOldestPolicy()', 'Thread.ofPlatform().daemon().factory(),new ThreadPoolExecutor.DiscardOldestPolicy()').Replace('new ThreadPoolExecutor.AbortPolicy()', 'Thread.ofPlatform().daemon().factory(),new ThreadPoolExecutor.AbortPolicy()')
Set-Content "$dir/AslStats.java" -Value $stats -Encoding UTF8
$src=(Get-ChildItem *.java -Exclude DesktopTest.java).Name
Invoke-JdkTool javac (@('-encoding','UTF-8','-cp','build/jars/zxing.jar;build/jars/jsvg.jar;build/jars/flatlaf.jar;build/jars/json.jar;build/jars/gson.jar','-sourcepath',"build/src-$buildId",'-d',$classes,"$dir/Master.java","$dir/YsfVoice.java","$dir/Press.java","$dir/PcmFilter.java")+$src)
Copy-Item ../android/assets/earth.dat,../android/artwork/Conduit-logo-dark.svg,../android/assets/coast.dat,../android/assets/m17.tsv,../ios/Source/Art.xcassets/AppIcon.appiconset/icon.png $classes
git rev-parse --short HEAD | Set-Content -Encoding ascii "$classes/build.txt"
Set-Content -Encoding ascii "$classes/version.txt" $releaseVersion
Copy-Item borders.dat,cities.dat,GEONAMES.txt $classes
$testOutput=Join-Path $PSScriptRoot 'build/tests'
if(Test-Path -LiteralPath $testOutput){
    $old=Get-Item -LiteralPath $testOutput -Force
    if(!$old.PSIsContainer -or $old.FullName -ne [IO.Path]::GetFullPath($testOutput) -or
       ($old.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
       ($old.Parent.Attributes -band [IO.FileAttributes]::ReparsePoint)){throw 'Unexpected test output path'}
    Remove-Item -LiteralPath $old.FullName -Recurse -Force
}
New-Item -ItemType Directory -Path $testOutput | Out-Null
$cp="$classes;build/jars/zxing.jar;build/jars/jsvg.jar;build/jars/flatlaf.jar;build/jars/json.jar;build/jars/gson.jar;build/tests"
Invoke-JdkTool javac @('-cp',$cp,'-sourcepath',"build/src-$buildId",'-d','build/tests','DesktopTest.java','tests/WindowsRecoveryTest.java','tests/WindowsMicTest.java','tests/WindowsRoutesTest.java','tests/StationSettingsTest.java','tests/PitchTest.java','tests/RadioParityTest.java','tests/CallerTest.java','../ci/DmrPingTest.java','tests/WindowsPingStatsTest.java','tests/DeviceSyncTest.java','tests/LogbookTest.java','tests/DigiQslTest.java','tests/WindowsDigiTest.java','tests/TransmitGainTest.java','tests/AudioTestsTest.java','tests/WindowsEQTest.java','tests/SpeechModelsTest.java','tests/GlobeSpeakerTest.java','tests/BrandMeisterSyncTest.java','../android/tests/Loop.java','../android/tests/SwitchTest.java','../android/tests/P25OrderTest.java','../android/tests/ReflectorOrderTest.java','../android/tests/BleMaskTest.java','../android/tests/M17Test.java','../android/tests/M17SenderTest.java')
Invoke-JdkTool java @('-ea','-Dconduit.layoutTest=true','-Djava.library.path=build','-cp',$cp,'local.relay.voice.WindowsEQTest')
Invoke-JdkTool java @('-ea','-Dconduit.layoutTest=true','-Djava.library.path=build','-cp',$cp,'local.relay.voice.WindowsDigiTest')
foreach ($test in 'SwitchTest','P25OrderTest','ReflectorOrderTest','BleMaskTest','M17Test','M17SenderTest','DesktopTest','WindowsRecoveryTest','WindowsMicTest','PitchTest','RadioParityTest','CallerTest','DmrPingTest','DeviceSyncTest','LogbookTest','DigiQslTest','TransmitGainTest','AudioTestsTest','SpeechModelsTest'){
    Invoke-JdkTool java @('-ea','-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider','-Djava.library.path=build','-cp',$cp,"local.relay.voice.$test")
}
Invoke-JdkTool javac @('-cp',$cp,'-sourcepath',"build/src-$buildId",'-d','build/tests','tests/WindowsPttTest.java','tests/WindowsAslHttpTest.java','../android/tests/RetunePermitTest.java')
Invoke-JdkTool javac @('-encoding','UTF-8','-cp',$cp,'-sourcepath',"build/src-$buildId",'-d','build/tests','../android/tests/IaxLinkTest.java','../android/tests/IaxLoopbackTest.java','../android/tests/IaxCallTest.java','../android/tests/IaxLivenessTest.java','../android/tests/IaxJitterTest.java','../android/tests/TestPeer.java','../android/src/FavoriteDraft.java')
Invoke-JdkTool java @('-ea','-cp',$cp,'local.relay.voice.IaxLoopbackTest','deadline')
foreach($test in 'IaxLinkTest','IaxLivenessTest'){
    Invoke-JdkTool java @('-ea','-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider','-cp',$cp,"local.relay.voice.$test")
}
Invoke-JdkTool javac @('-encoding','UTF-8','-cp',$cp,'-sourcepath',"build/src-$buildId",'-d','build/tests','tests/BackgroundReply.java','tests/WindowsIaxHandoffTest.java')
Invoke-JdkTool java @('-ea','-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider','-Dconduit.layoutTest=true','-Djava.library.path=build','-cp',$cp,'local.relay.voice.WindowsIaxHandoffTest')
Invoke-JdkTool java @('-ea','-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider','-cp',$cp,'local.relay.voice.RetunePermitTest')
Invoke-JdkTool java @('-ea','-cp',$cp,'local.relay.voice.WindowsAslHttpTest')
Invoke-JdkTool javac @('-encoding','UTF-8','-cp',$cp,'-sourcepath',"build/src-$buildId",'-d','build/tests','tests/WindowsAslTlsTest.java')
$testId=[guid]::NewGuid().ToString()
$keys=@("build/loopback-$testId.p12","build/mismatch-$testId.p12")
try{
    foreach($i in 0,1){
        Invoke-JdkTool keytool @('-genkeypair','-alias','loopback','-keyalg','EC','-dname','CN=fixture.invalid','-ext',"SAN=ip:127.0.0.$($i+1)",'-validity','1','-storetype','PKCS12','-keystore',$keys[$i],'-storepass','temporary')
    }
    Invoke-JdkTool java @('-ea','-cp',$cp,'local.relay.voice.WindowsAslTlsTest',$keys[0],$keys[1])
}finally{
    foreach($file in $keys){if(Test-Path -LiteralPath $file){Remove-Item -LiteralPath $file}}
}
Invoke-JdkTool java @('-ea','-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider','-Dconduit.layoutTest=true','-Djava.library.path=build','-cp',$cp,'local.relay.voice.WindowsPttTest')
Invoke-JdkTool java @('-ea','-Dconduit.layoutTest=true','-Djava.library.path=build','-cp',$cp,'local.relay.voice.WindowsRoutesTest')
Invoke-JdkTool java @('-ea','-Dconduit.layoutTest=true','-Djava.library.path=build','-cp',$cp,'local.relay.voice.StationSettingsTest')
Invoke-JdkTool java @('-ea','-Dconduit.layoutTest=true','-Djava.library.path=build','-cp',$cp,'local.relay.voice.GlobeSpeakerTest')
Invoke-JdkTool java @('-ea','-Dconduit.layoutTest=true','-Djava.library.path=build','-cp',$cp,'local.relay.voice.BrandMeisterSyncTest')
Invoke-JdkTool javac @('-encoding','UTF-8','-cp',$cp,'-sourcepath',"build/src-$buildId",'-d','build/tests','../android/tests/TgifTest.java','../android/tests/HomebrewTest.java','tests/WindowsDmrTest.java','tests/WindowsReflectorTest.java')
Invoke-JdkTool javac @('-encoding','UTF-8','-cp',$cp,'-sourcepath',"build/src-$buildId",'-d','build/tests','../android/tests/EchoSessionTest.java','../android/tests/EchoPeerTest.java','../android/tests/EchoProxyTest.java','../android/tests/EchoProxyFrameTest.java','../android/tests/EchoDirectoryTest.java','tests/WindowsEchoTest.java')
Invoke-JdkTool javac @('-encoding','UTF-8','-cp',$cp,'-sourcepath',"build/src-$buildId",'-d','build/tests','tests/LevelSpeechTest.java','../android/tests/ReceiveLevelTest.java','tests/WindowsCallerLevelTest.java','tests/WindowsAndroidLevelTest.java','tests/WindowsReplyTest.java','tests/WindowsMuteTest.java')
foreach($test in 'HomebrewTest','WindowsDmrTest','WindowsReflectorTest','WindowsEchoTest','WindowsCallerLevelTest','WindowsAndroidLevelTest','WindowsReplyTest','WindowsMuteTest'){
    Invoke-JdkTool java @('-ea','-Dconduit.layoutTest=true','-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider','-Djava.library.path=build','-cp',$cp,"local.relay.voice.$test")
}
Invoke-JdkTool javac @('-encoding','UTF-8','-cp',$cp,'-sourcepath',"build/src-$buildId",'-d','build/tests','tests/M17WireStepTest.java')
foreach($preset in 'normal','lighter'){
    $probe=@('-Djava.library.path=build','-cp',$cp,'local.relay.voice.M17WireStepTest')
    Invoke-JdkTool java ($probe+@('tests/m17-step.hex',$preset))
    Invoke-JdkTool java ($probe+@('tests/m17-mac.hex',$preset,'--mac-wire'))
}
if($TestOnly){return}
Invoke-JdkTool jar @('--create','--file','build/jars/Conduit.jar','-C',$classes,'.')
Add-Type -AssemblyName System.Drawing
$bitmap=[System.Drawing.Bitmap]::new((Resolve-Path "$classes/icon.png").Path)
$small=[System.Drawing.Bitmap]::new($bitmap,64,64)
$stream=[IO.File]::Create("$PSScriptRoot/build/icon.ico")
try { [System.Drawing.Icon]::FromHandle($small.GetHicon()).Save($stream) } finally { $stream.Dispose();$small.Dispose();$bitmap.Dispose() }
$dest="build/package-$buildId"
# JDK 21 WEPoll can retain stale readiness on EchoLink's second selector after sleep.
Invoke-JdkTool jpackage @('--type','app-image','--app-version',$releaseVersion,'--dest',$dest,'--input','build/jars','--name','Conduit','--main-jar','Conduit.jar','--main-class','local.relay.voice.Conduit','--icon','build/icon.ico','--add-modules','java.desktop,jdk.accessibility,jdk.management,java.prefs,jdk.unsupported,java.logging,java.naming,jdk.crypto.ec,jdk.naming.dns,java.net.http','--java-options','-Djava.library.path=$ROOTDIR','--java-options','-Djava.nio.channels.spi.SelectorProvider=sun.nio.ch.WindowsSelectorProvider')
Test-ConduitVersion "$dest/Conduit"
if (!(Test-Path deps/tiny.en.bin)) { Invoke-WebRequest "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en.bin?download=true" -OutFile deps/tiny.en.bin }
if ((Get-FileHash deps/tiny.en.bin).Hash -ne "921E4CF8686FDD993DCD081A5DA5B6C365BFDE1162E72B08D75AC75289920B1F"){throw "Model checksum mismatch"}
dotnet publish Bluetooth/ConduitBluetooth.csproj -c Release -p:CopyOutputSymbolsToPublishDirectory=false -p:PublishRepositoryUrl=false -p:IncludeSourceRevisionInInformationalVersion=false -o "$dest/Conduit/Bluetooth"
if($LASTEXITCODE){throw "Bluetooth build failed"}
& "$dest/Conduit/Bluetooth/ConduitBluetooth.exe" --self-test
if($LASTEXITCODE){throw "Bluetooth report check failed"}
Copy-Item build/relay.dll,build/ConduitSpeechAVX2.dll,build/ConduitController.exe,README.md,GEONAMES.txt,deps/tiny.en.bin "$dest/Conduit"
New-Item -ItemType Directory -Force "$dest/Conduit/licenses" | Out-Null
Copy-Item ../android/libs/NOTICE.txt "$dest/Conduit/licenses/zxing-NOTICE.txt"
Copy-Item ../android/libs/Apache-2.0.txt,../android/COPYING,../android/Voice/gsm/COPYRIGHT,../android/assets/Codec2-notices.txt,../android/assets/Additional-notices.txt,../android/assets/RustNotices.html,../shared/whisper/LICENSE "$dest/Conduit/licenses"
. "$PSScriptRoot/PackageNotices.ps1"
foreach($name in $noticeHashes.Keys){
    Copy-Item -LiteralPath "licenses/$name" -Destination "$dest/Conduit/licenses"
}
Test-ConduitNotices "$dest/Conduit"
Copy-Item ../android/assets/m17.tsv "$dest/Conduit/licenses"
Copy-Item ../android/Voice/codec2/COPYING "$dest/Conduit/licenses/Codec2-LGPL.txt"
Copy-Item ../android/Voice/imbe/README.md "$dest/Conduit/licenses/P25.md"
& "$PSScriptRoot/tests/PackagePaths.ps1" "$dest/Conduit"
New-Item -ItemType Directory -Force $AppOutput | Out-Null
Copy-Item "$dest/Conduit" $AppOutput -Recurse -Force
tar.exe -a -cf dist/Conduit-Windows-x64.zip -C $dest Conduit
if($LASTEXITCODE){throw 'Archive failed'}
