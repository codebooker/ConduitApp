import Foundation
import CoreBluetooth
func emit(_ s:String){ FileHandle.standardOutput.write(Data((s+"\n").utf8)) }
// Use the same sleep-inclusive clock as Accessory.helperMillis().
func helperMillis() -> Int64 {
    var scale = mach_timebase_info_data_t()
    mach_timebase_info(&scale)
    return Int64(Double(mach_continuous_time()) * Double(scale.numer) / Double(scale.denom) / 1e6)
}
func timed(_ s:String){ emit("\(s) \(helperMillis())") }
func fail(_ s:String)->Never { emit("ERROR "+s); exit(1) }

final class Button:NSObject,CBCentralManagerDelegate,CBPeripheralDelegate {
    let args=CommandLine.arguments
    var central:CBCentralManager!
    var button:CBPeripheral?
    var channels:[CBService]=[]
    var control:CBCharacteristic?
    var seen=Set<UUID>()
    var ready=false
    func start(){
        central=CBCentralManager(delegate:self,queue:nil)
        DispatchQueue.main.asyncAfter(deadline:.now()+15){ if !self.ready {fail("TID-MIC connection timed out")} }
    }
    func centralManagerDidUpdateState(_ manager:CBCentralManager){
        switch manager.state {
        case .unknown,.resetting: if ready {fail("Bluetooth interrupted")};return
        case .poweredOn: break
        case .unauthorized: fail("Allow Bluetooth in System Settings → Privacy & Security")
        default: fail("Turn on Bluetooth and try again")
        }
        if args[1]=="scan" {
            manager.scanForPeripherals(withServices:nil)
            DispatchQueue.main.asyncAfter(deadline:.now()+7){ manager.stopScan();exit(0) }
        } else if args.count==4,args[1]=="T",let id=UUID(uuidString:args[3]),
                  let target=manager.retrievePeripherals(withIdentifiers:[id]).first,
                  valid(args[2]),target.name?.uppercased()==args[2].uppercased(){
            button=target;target.delegate=self;manager.connect(target)
        } else {fail("Wake the TID-MIC and scan again")}
    }
    func valid(_ s:String)->Bool{s.range(of:"^TID-MIC[0-9A-F]{6}$",options:[.regularExpression,.caseInsensitive]) != nil}
    func centralManager(_ manager:CBCentralManager,didDiscover p:CBPeripheral,advertisementData a:[String:Any],rssi:NSNumber){
        guard let name=a[CBAdvertisementDataLocalNameKey] as? String ?? p.name, valid(name), seen.insert(p.identifier).inserted else{return}
        emit("T "+name+" "+p.identifier.uuidString)
    }
    func centralManager(_ manager:CBCentralManager,didConnect p:CBPeripheral){
        p.discoverServices(["FFE0","FF00"].map{CBUUID(string:$0)})
    }
    func centralManager(_ manager:CBCentralManager,didFailToConnect p:CBPeripheral,error:Error?){fail("Button unavailable")}
    func centralManager(_ manager:CBCentralManager,didDisconnectPeripheral p:CBPeripheral,error:Error?){fail("Button disconnected")}
    func peripheral(_ p:CBPeripheral,didModifyServices invalidatedServices:[CBService]){fail("Button changed. Reconnect.")}
    func peripheral(_ p:CBPeripheral,didDiscoverServices error:Error?){
        channels=["FF00","FFE0"].compactMap{ id in p.services?.first{$0.uuid.uuidString==id} }
        next(p)
    }
    func next(_ p:CBPeripheral){
        guard !channels.isEmpty else{fail("No supported TID-MIC button found")}
        let service=channels.removeFirst()
        p.discoverCharacteristics([CBUUID(string:service.uuid.uuidString=="FF00" ? "FF01":"FFE1")],for:service)
    }
    func peripheral(_ p:CBPeripheral,didDiscoverCharacteristicsFor service:CBService,error:Error?){
        guard let c=service.characteristics?.first(where:{$0.properties.contains(.notify)||$0.properties.contains(.indicate)}) else {next(p);return}
        control=c;p.setNotifyValue(true,for:c)
    }
    func peripheral(_ p:CBPeripheral,didUpdateNotificationStateFor c:CBCharacteristic,error:Error?){
        guard c===control else{return}
        if !c.isNotifying || error != nil {
            if ready {fail("Button notifications stopped")}
            control=nil;next(p);return
        }
        guard !ready else{return}
        ready=true;emit("READY "+c.uuid.uuidString)
    }
    func peripheral(_ p:CBPeripheral,didUpdateValueFor c:CBCharacteristic,error:Error?){
        guard c===control,ready else{return}
        guard error==nil,let d=c.value,d.count==1,let b=d.first,b<=1 else {fail("Unexpected PTT report")}
        timed("KEY \(b)")
    }
}
guard CommandLine.arguments.count>1 else{exit(1)}
if CommandLine.arguments[1]=="clock" { timed("PULSE"); exit(0) }
if CommandLine.arguments[1]=="list"{exit(0)}
let parent=getppid()
let button=Button()
let timer=Timer.scheduledTimer(withTimeInterval:0.15,repeats:true){ _ in
    if getppid() != parent {exit(0)}
    if button.ready {
        guard button.button?.state == .connected,button.control?.isNotifying == true else{fail("Button disconnected")}
        timed("PULSE")
    }
}
button.start()
RunLoop.main.run()
