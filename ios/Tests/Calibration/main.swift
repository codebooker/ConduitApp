// Optional arguments are raw mono 16 kHz signed 16-bit little-endian speech files.
import Foundation
let silent=[Int16](repeating:0,count:32000)
precondition(VoiceChain.measure(silent,input:0,eq:VoiceEQ()) == .tooQuiet)
precondition(VoiceChain.measure(silent,input:1,eq:VoiceEQ()) == .clipped)
precondition(VoiceChain.measure([],input:0,eq:VoiceEQ()) == .tooShort)
var total=0
for file in CommandLine.arguments.dropFirst(){
 let data=try Data(contentsOf:URL(fileURLWithPath:file))
 let input=data.withUnsafeBytes{$0.bindMemory(to:Int16.self).map{Float($0)/40000}}
 let mic=Speech(rate:16000)
 let raw=mic.resample(input)
 let pcm=stride(from:0,to:raw.count-159,by:160).flatMap{mic.normalize(Array(raw[$0..<$0+160]))}
 for eq in [VoiceEQ(),VoiceEQ(bass:6,mid:6,high:6),VoiceEQ(bass:-4,mid:2,high:3)]{
 guard case let .level(db,peak)=VoiceChain.measure(pcm,input:input.map{abs($0)}.max()!,eq:eq) else{fatalError(file)}
 var chain=VoiceChain(eq,protect:true),other=chain
 let out=chain.apply(pcm,scale:TransmitGain.scale(db))
 precondition(out.map{abs(Int($0))}.max()! <= 5827 && peak <= 0.178)
 let parts=stride(from:0,to:pcm.count,by:160).flatMap{other.apply(Array(pcm[$0..<$0+160]),scale:TransmitGain.scale(db))}
 precondition(parts==out)
 precondition(chain.apply([32767,-32767],scale:2).allSatisfy{abs(Int($0))<=5827})
 total+=1
 }
}
print("iOS PASS",total,"profiles, speech, peak protection, frame continuity, invalid samples")

// Old profiles only supplied gains. Invalid centers fall back independently.
let suite = "ConduitEQTest." + UUID().uuidString
let prefs = UserDefaults(suiteName: suite)!
defer { prefs.removePersistentDomain(forName: suite) }
prefs.set([6, 0, -4], forKey: "speechEQ")
precondition(VoiceEQ.load(prefs) == VoiceEQ(bass: 6, mid: 0, high: -4))
prefs.set([200, 9999, 3250], forKey: "speechEQHz")
let custom = VoiceEQ(bass: 6, mid: 0, high: -4, lowHz: 200, midHz: 1100, highHz: 3250)
precondition(VoiceEQ.load(prefs) == custom)
custom.save(prefs)
precondition(VoiceEQ.load(prefs) == custom)
for (band, choices) in VoiceEQ.frequencies.enumerated() {
  for hz in choices {
    var eq = VoiceEQ()
    switch band {
    case 0: eq.bass = 6; eq.lowHz = hz
    case 1: eq.mid = 6; eq.midHz = hz
    default: eq.high = 6; eq.highHz = hz
    }
    var filter = VoiceChain(eq)
    let tone = (0..<1600).map { Int16(2000 * sin(Double($0 * hz) * Double.pi / 4000)) }
    let out = filter.apply(tone, scale: 1)
    func energy(_ a: [Int16]) -> Double {
      a.suffix(800).reduce(0.0) { $0 + Double($1) * Double($1) }
    }
    precondition(abs(10 * log10(energy(out) / energy(tone)) - 6) < 0.01)
  }
}
print("PASS iOS EQ frequency response, defaults and saved centers")
