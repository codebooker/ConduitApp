#requires -Version 7.4
param([string]$Library="$PSScriptRoot/../build/relay.dll")
$ErrorActionPreference='Stop'
# Exercise the packaged JNI reader on a private thread. No shortcut registration or input injection.
if(!('ConduitHotkeyQueueTest' -as [type])){
Add-Type -TypeDefinition @'
using System;
using System.Threading;
using System.Runtime.InteropServices;
public static class ConduitHotkeyQueueTest {
    [DllImport("kernel32.dll")] static extern uint GetCurrentThreadId();
    [DllImport("user32.dll", ExactSpelling=true, SetLastError=true)]
    static extern bool PostThreadMessageW(uint id,uint msg,UIntPtr registration,IntPtr chord);
    delegate long Poll(IntPtr env,IntPtr cls,int key,byte held);
    static void Post(int key,uint registration=1) {
        if(!PostThreadMessageW(GetCurrentThreadId(),0x312,(UIntPtr)registration,(IntPtr)((key<<16)|3)))
            throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
    }
    static void Check(bool ok,string message) { if(!ok)throw new Exception(message); }
    public static void Run(string path) {
        Exception failure=null;
        var thread=new Thread(()=>{
            try {
                var dll=NativeLibrary.Load(path);
                try {
                    var poll=Marshal.GetDelegateForFunctionPointer<Poll>(
                        NativeLibrary.GetExport(dll,"Java_local_relay_voice_Hotkey_pollPress"));
                    foreach(int key in new[]{32,112,122}) {
                        long Read(byte held=1,int stall=0) {
                            long stamp=poll(IntPtr.Zero,IntPtr.Zero,key,held);
                            if(stall>0)Thread.Sleep(stall);
                            return stamp<0 ? -1 : Environment.TickCount64-stamp;
                        }
                        Check(Read()==-1,"Unexpected queued press");
                        Post(key,2); Post(key+1);
                        Check(Read()==-1,"Accepted another registration or key");
                        Post(key);
                        Check(Read(0) is >=0 and <=300,"Missed initial press");
                        Post(key);
                        Check(Read() is >=0 and <=300,"Missed re-press during hold");
                        Post(key); Check(Read(stall:360)>300,"Lost time after dequeue");
                        Post(key); Thread.Sleep(360);
                        Check(Read()>300,"Lost original press time");
                        Post(key); Thread.Sleep(360); Post(key);
                        Check(Read() is >=0 and <=300,"Did not return newest press");
                        Check(Read()==-1,"Replayed old press");
                    }
                } finally { NativeLibrary.Free(dll); }
            } catch(Exception e) { failure=e; }
        });
        thread.IsBackground=true;
        thread.Start();
        Check(thread.Join(8000),"Native hotkey reader timeout");
        if(failure!=null)throw failure;
    }
}
'@
}
[ConduitHotkeyQueueTest]::Run((Resolve-Path -LiteralPath $Library).Path)
Write-Output 'PASS native shortcut queue · Space, F1, F11 · initial, repeated, delayed and unrelated messages'
