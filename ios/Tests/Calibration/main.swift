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
