using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Devices.Enumeration;
using Windows.Storage.Streams;
using System.Text.RegularExpressions;
using System.Security.Cryptography;
using System.Text;

static class Program {
    static readonly TaskCompletionSource quit=new(TaskCreationOptions.RunContinuationsAsynchronously);
    static void Emit(string line){Console.WriteLine(line);Console.Out.Flush();}
    static string Family(string name){
        if(!Regex.IsMatch(name,@"\A(?:ASB|TID-MIC)[0-9a-fA-F]{6}\z",RegexOptions.IgnoreCase|RegexOptions.CultureInvariant))return "";
        return name.StartsWith("ASB",StringComparison.OrdinalIgnoreCase)?"A":"T";
    }
    static Guid Id(string hex)=>Guid.Parse("0000"+hex+"-0000-1000-8000-00805f9b34fb");
    // Keep the Windows device path out of the UI and process arguments.
    static string Paired(string id)=>"P"+Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(id)));
    static bool Matches(string name,string id,string expected,string token)=>
        name.Equals(expected,StringComparison.OrdinalIgnoreCase)&&Paired(id)==token;
    static string Nearby(ulong address,BluetoothAddressType type)=>
        (type==BluetoothAddressType.Public?"B":type==BluetoothAddressType.Random?"R":"U")+address.ToString("X12");
    static (ulong address,BluetoothAddressType type) ParseNearby(string token){
        if(!Regex.IsMatch(token,@"\A[BRU][0-9A-F]{12}\z"))throw new IOException("Find the button again");
        return (Convert.ToUInt64(token[1..],16),token[0] switch {
            'B'=>BluetoothAddressType.Public,'R'=>BluetoothAddressType.Random,_=>BluetoothAddressType.Unspecified});
    }
    static readonly Guid Aina=Guid.Parse("127face1-cb21-11e5-93d0-0002a5d5c51b");
    static (Guid service,string key)[] Paths(bool tid)=>tid?
        new[]{(Id("ffe0"),"ffe1"),(Id("ff00"),"ff01")}:new[]{(Aina,"beef")};
    static byte Report(IBuffer data,bool tid){
        using var reader=DataReader.FromBuffer(data);
        if(reader.UnconsumedBufferLength!=1)throw new IOException("Invalid button report");
        byte b=reader.ReadByte();
        if(tid&&b>1)throw new IOException("Invalid TID-MIC report");
        return b;
    }
    static void SelfTest(){
        const string name="TID-MIC123456";
        string token=Paired("device-1");
        if(!Matches(name,"device-1",name,token)||Matches(name,"device-2",name,token)||
            Matches("TID-MIC123457","device-1",name,token))throw new InvalidOperationException("Paired device identity");
        var seen=new HashSet<string>();
        foreach(var type in new[]{BluetoothAddressType.Public,BluetoothAddressType.Random,BluetoothAddressType.Unspecified})
            foreach(ulong address in new ulong[]{1,0xFEDCBA987654}){
                string key=Nearby(address,type);
                if(!seen.Add(key)||ParseNearby(key)!=(address,type))throw new InvalidOperationException("BLE address identity");
            }
        Emit("PASS paired device replacement, duplicate names and six BLE address identities");
        if(Family("ASB09aF12")!="A"||Family("TID-MIC09aF12")!="T"||
            Family("ASB12345")!=""||Family("ASB123456X")!=""||Family("OCW_RSM_KODIAK")!="")
            throw new InvalidOperationException("Discovery filter");
        if(Paths(false).Single()!=(Aina,"beef")||Paths(true)[0]!=(Id("ffe0"),"ffe1")||
            Paths(true)[1]!=(Id("ff00"),"ff01"))throw new InvalidOperationException("Service selection");
        for(int i=0;i<=255;i++){
            using var writer=new DataWriter();
            writer.WriteByte((byte)i);
            var buffer=writer.DetachBuffer();
            if(Report(buffer,false)!=i)throw new InvalidOperationException("AINA state");
            try{
                if(Report(buffer,true)!=i||i>1)throw new InvalidOperationException("TID state");
            }catch(IOException)when(i>1){}
        }
        Emit("PASS Bluetooth discovery, service selection and 256 Windows GATT report values");
    }
    static async Task Main(string[] args){
        try{
            if(args.Length==1&&args[0]=="--self-test"){SelfTest();await TestDisconnect();return;}
            if(args.Length==0||args[0]=="list"){
                var devices=await DeviceInformation.FindAllAsync(BluetoothLEDevice.GetDeviceSelectorFromPairingState(true));
                foreach(var d in devices)if(Family(d.Name)!="")Emit(Family(d.Name)+" "+d.Name+" "+Paired(d.Id));
                return;
            }
            if(args[0]=="scan"){
                var scan=new Windows.Devices.Bluetooth.Advertisement.BluetoothLEAdvertisementWatcher();
                scan.ScanningMode=Windows.Devices.Bluetooth.Advertisement.BluetoothLEScanningMode.Active;
                var seen=new System.Collections.Concurrent.ConcurrentDictionary<string,bool>();
                scan.Received+=(_,a)=>{
                    string name=a.Advertisement.LocalName;
                    if(Family(name)=="")return;
                    string key=Nearby(a.BluetoothAddress,a.BluetoothAddressType);
                    if(seen.TryAdd(key,true))Emit(Family(name)+" "+name+" "+key);
                };
                var stopped=new TaskCompletionSource<BluetoothError>(TaskCreationOptions.RunContinuationsAsynchronously);
                scan.Stopped+=(_,args)=>stopped.TrySetResult(args.Error);
                scan.Start();
                if(await Task.WhenAny(stopped.Task,Task.Delay(7000))==stopped.Task)
                    throw new IOException("Bluetooth scan stopped early · "+await stopped.Task);
                scan.Stop();
                var result=await stopped.Task.WaitAsync(TimeSpan.FromSeconds(2));
                if(result!=BluetoothError.Success)throw new IOException("Bluetooth scan failed · "+result);
                return;
            }
            if(args.Length==3&&args[0]!=""&&args[0]==Family(args[1]))await Button(args);
            else throw new ArgumentException("Unsupported Bluetooth command");
        }catch(Exception e){Emit("ERROR "+e.Message.Split('\n')[0]);Environment.ExitCode=1;}
    }
    static async Task MonitorButton(object gate,TaskCompletionSource stopped,Func<bool> connected,
                                    Action<string> send,Func<Task> delay){
        // TID only reports edges. Helper liveness must never renew an AINA hold.
        while(!stopped.Task.IsCompleted&&connected()){
            lock(gate){
                if(stopped.Task.IsCompleted)break;
                send("ALIVE "+DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            }
            await Task.WhenAny(stopped.Task,delay());
        }
        // Cancel PTT before Windows releases the GATT device. Disposal can block.
        lock(gate){
            stopped.TrySetResult();
            send("ERROR Button disconnected");
        }
    }
    static async Task TestDisconnect(){
        var stopped=new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var timer=new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var lines=new List<string>();
        var monitor=MonitorButton(new object(),stopped,()=>true,lines.Add,()=>timer.Task);
        stopped.SetResult();
        await monitor.WaitAsync(TimeSpan.FromSeconds(2));
        if(timer.Task.IsCompleted||lines.Count!=2||!lines[0].StartsWith("ALIVE ")||lines[1]!="ERROR Button disconnected")
            throw new InvalidOperationException("Bluetooth disconnect ordering");
        Emit("PASS Bluetooth disconnect interrupts a pending heartbeat before cleanup");
    }
    static async Task Button(string[] args){
        BluetoothLEDevice? dev;
        if(args[2].StartsWith('P')){
            var list=await DeviceInformation.FindAllAsync(BluetoothLEDevice.GetDeviceSelectorFromPairingState(true));
            var selected=list.SingleOrDefault(d=>Matches(d.Name,d.Id,args[1],args[2]));
            if(selected==null)throw new IOException("Pairing changed · Find devices again");
            dev=await BluetoothLEDevice.FromIdAsync(selected.Id);
        }else{
            var (address,type)=ParseNearby(args[2]);
            dev=type==BluetoothAddressType.Unspecified?await BluetoothLEDevice.FromBluetoothAddressAsync(address):
                await BluetoothLEDevice.FromBluetoothAddressAsync(address,type);
        }
        bool tid=args[0]=="T";
        using var device=dev??throw new IOException("Button unavailable");
        if(!device.Name.Equals(args[1],StringComparison.OrdinalIgnoreCase))throw new IOException("Check button name");
        var services=await device.GetGattServicesAsync(BluetoothCacheMode.Uncached);
        if(services.Status!=GattCommunicationStatus.Success)throw new IOException("Cannot discover button services");
        foreach(var (service,key) in Paths(tid)){
            var svc=services.Services.FirstOrDefault(s=>s.Uuid==service);
            if(svc==null)continue;
            var keys=await svc.GetCharacteristicsForUuidAsync(Id(key),BluetoothCacheMode.Uncached);
            var control=keys.Characteristics.FirstOrDefault();
            if(control==null)continue;
            var notify=control.CharacteristicProperties.HasFlag(GattCharacteristicProperties.Notify);
            if(!tid&&(!notify||!control.CharacteristicProperties.HasFlag(GattCharacteristicProperties.Read)))continue;
            if(!notify&&!control.CharacteristicProperties.HasFlag(GattCharacteristicProperties.Indicate))continue;
            var kind=notify?GattClientCharacteristicConfigurationDescriptorValue.Notify:GattClientCharacteristicConfigurationDescriptorValue.Indicate;
            object gate=new();
            bool reading=!tid;
            control.ValueChanged+=(_,a)=>{
                lock(gate){
                    if(quit.Task.IsCompleted)return;
                    try{
                        var stamp=a.Timestamp.ToUnixTimeMilliseconds();
                        Emit((reading?"BEFORE ":"KEY ")+Report(a.CharacteristicValue,tid)+" "+stamp);
                    }
                    catch(Exception){quit.TrySetResult();}
                }
            };
            device.ConnectionStatusChanged+=(sender,_)=>{if(sender.ConnectionStatus!=BluetoothConnectionStatus.Connected)quit.TrySetResult();};
            if(await control.WriteClientCharacteristicConfigurationDescriptorAsync(kind)!=GattCommunicationStatus.Success)
                throw new IOException("Button notification subscription failed");
            if(!tid){
                var initial=await control.ReadValueAsync(BluetoothCacheMode.Uncached);
                if(initial.Status!=GattCommunicationStatus.Success)throw new IOException("Cannot read AINA button state");
                lock(gate){
                    if(quit.Task.IsCompleted)return;
                    Emit("INITIAL "+Report(initial.Value,false));
                    reading=false;
                }
            }
            lock(gate){
                if(quit.Task.IsCompleted)return;
                Emit("READY "+key.ToUpperInvariant()+" "+DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            }
            await MonitorButton(gate,quit,()=>device.ConnectionStatus==BluetoothConnectionStatus.Connected,
                Emit,()=>Task.Delay(150));
            return;
        }
        throw new IOException("No supported PTT service found");
    }
}
