param([Parameter(Mandatory)][string]$Path)
$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.Speech
$voice=[System.Speech.Synthesis.SpeechSynthesizer]::new()
try {
    $voice.SelectVoiceByHints('NotSet','NotSet',0,[Globalization.CultureInfo]::GetCultureInfo('en-US'))
    $format=[System.Speech.AudioFormat.SpeechAudioFormatInfo]::new(16000,'Sixteen','Mono')
    $out=[IO.File]::Create($Path)
    try {
        $voice.SetOutputToAudioStream($out,$format)
        $voice.Speak("This station is running on battery power. Please report to net control.")
        $voice.SetOutputToNull()
    } finally {$out.Dispose()}
} finally {$voice.Dispose()}
