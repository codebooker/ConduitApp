#!/bin/bash
set -eu
cd "$(dirname "$0")"
mkdir -p build/tests
find build/tests -name "*.class" -delete
cp='build/jars/*:build/tests'
sed s/WindowsSelectorProvider/KQueueSelectorProvider/ tests/desktop/WindowsRecoveryTest.java >build/WindowsRecoveryTest.java
javac tests/radio/{FavoriteDraft,MicReader,Directory,TimerFace}.java MacEQTest.java MacRecordFocusTest.java MacLogTest.java VerifiedModelTest.java MacAslHttpTest.java MacAslTlsTest.java MacTrayTest.java MacPathTest.java MacDmrPathTest.java MacReconnectTest.java MacLoginTest.java MacDispatchTest.java MacReflectorTest.java MacEchoPathTest.java MacEchoSetupTest.java MacEchoRetryTest.java MacCallerLevelTest.java MacIaxTimingTest.java MacMuteTest.java MacM17WireTest.java MacSpeechTest.java ButtonReportsTest.java MacMicTest.java MacCaptureTest.java MacOutputTest.java build/WindowsRecoveryTest.java -cp "$cp" -d build/tests tests/desktop/DesktopTest.java tests/desktop/{StationSettingsTest,PitchTest,RadioParityTest,GlobeSpeakerTest,SpaceKeyTest,CallerTest,DeviceSyncTest,TransmitGainTest,AudioTestsTest,SpeechModelsTest}.java tests/radio/{TaperedVowelTest,P25OrderTest,ReflectorOrderTest,BleMaskTest,M17Test,M17SenderTest,DmrHeartbeatTest,TgifTest,EchoPeerTest,EchoSessionTest,EchoDirectoryTest,EchoProxyTest,EchoProxyFrameTest,Loop,ReflectorIdleTest,IaxLinkTest,IaxLoopbackTest,IaxJitterTest,IaxCallTest}.java
(cd ../android && java -ea -cp "../macos/build/jars/*:../macos/build/tests" local.relay.voice.ReflectorIdleTest setup)
java -ea -cp "$cp" local.relay.voice.IaxLinkTest retained
java -ea -cp "$cp" local.relay.voice.IaxLoopbackTest deadline
java -ea -cp "$cp" local.relay.voice.DmrHeartbeatTest retune
java -ea -Dconduit.silentRemoval=true -Dconduit.layoutTest=true --enable-native-access=ALL-UNNAMED -Djava.library.path="$PWD/build/native/radio" -cp "$cp" local.relay.voice.MacReconnectTest
java -ea -Dconduit.muteRace=true -Dconduit.layoutTest=true --enable-native-access=ALL-UNNAMED -Djava.library.path="$PWD/build/native/radio" -cp "$cp" local.relay.voice.MacReconnectTest
java -ea -Djdk.net.hosts.file="$PWD/tests/echo.hosts" -Dconduit.layoutTest=true --enable-native-access=ALL-UNNAMED -Djava.library.path="$PWD/build/native/radio" -cp "$cp" local.relay.voice.MacEchoRetryTest
java -ea --enable-native-access=ALL-UNNAMED -Djava.library.path="$PWD/build/native/radio" -cp "$cp" local.relay.voice.VerifiedModelTest "${CONDUIT_MODEL:-build/tiny.en.bin}"
for t in StationSettingsTest MacEQTest MacLogTest TaperedVowelTest MacTrayTest MacPathTest MacDmrPathTest MacReconnectTest MacAslHttpTest MacLoginTest MacDispatchTest MacReflectorTest MacEchoPathTest MacEchoSetupTest MacCallerLevelTest MacMuteTest MacM17WireTest MacSpeechTest ButtonReportsTest MacMicTest MacCaptureTest MacOutputTest P25OrderTest ReflectorOrderTest BleMaskTest M17Test M17SenderTest WindowsRecoveryTest PitchTest RadioParityTest GlobeSpeakerTest SpaceKeyTest CallerTest DeviceSyncTest TransmitGainTest AudioTestsTest SpeechModelsTest DesktopTest; do
 echo "$t"
 java -ea -Dconduit.layoutTest=true --enable-native-access=ALL-UNNAMED -Djava.library.path="$PWD/build/native/radio" -cp "$cp" local.relay.voice.$t
done
python3 - <<'PY'
import subprocess,tempfile
with tempfile.TemporaryDirectory(dir="build") as d:
    paths=[d+"/local.p12",d+"/wrong.p12"]
    for path,san in zip(paths,["ip:127.0.0.1","dns:wrong.invalid"]):
        subprocess.run(["keytool","-genkeypair","-alias","test","-storetype","PKCS12","-keystore",path,"-storepass","temporary","-keyalg","EC","-dname","CN=test.invalid","-ext","SAN="+san,"-validity","1"],check=True)
    subprocess.run(["java","-ea","-cp","build/jars/*:build/tests","local.relay.voice.MacAslTlsTest",*paths],check=True)
PY
