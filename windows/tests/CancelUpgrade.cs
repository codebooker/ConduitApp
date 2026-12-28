using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.Cryptography;

// Called only from the isolated installer test. Cancel from a Windows
// Installer progress callback once the replacement JAR is actually on disk.
public static class CancelUpgrade {
    [UnmanagedFunctionPointer(CallingConvention.Winapi)]
    private delegate int Handler(IntPtr context, uint message, IntPtr text);

    [DllImport("msi.dll")]
    private static extern uint MsiSetInternalUI(uint level, IntPtr window);
    [DllImport("msi.dll", CharSet=CharSet.Unicode)]
    private static extern IntPtr MsiSetExternalUIW(Handler handler, uint filter, IntPtr context);
    [DllImport("msi.dll", CharSet=CharSet.Unicode)]
    private static extern uint MsiInstallProductW(string path, string properties);
    [DllImport("msi.dll", CharSet=CharSet.Unicode)]
    private static extern uint MsiEnableLogW(uint mode, string path, uint attributes);

    public static void Run(string msi, string jar, string replacement, string log) {
        var expected=SHA256.HashData(File.ReadAllBytes(replacement));
        var length=new FileInfo(replacement).Length;
        if (SHA256.HashData(File.ReadAllBytes(jar)).AsSpan().SequenceEqual(expected))
            throw new InvalidOperationException("Upgrade requires a changed JAR");
        bool cancelled=false;
        Handler progress=(context,message,text)=>{
            if (cancelled) return 1;
            try {
                if (new FileInfo(jar).Length!=length) return 1;
                using var input=new FileStream(jar,FileMode.Open,FileAccess.Read,FileShare.ReadWrite|FileShare.Delete);
                if (!SHA256.HashData(input).AsSpan().SequenceEqual(expected)) return 1;
                cancelled=true;
                return 2; // IDCANCEL
            } catch (IOException) { return 1; } // MSI may still be writing.
              catch (UnauthorizedAccessException) { return 1; }
        };
        uint original=MsiSetInternalUI(2,IntPtr.Zero);
        try {
            if (MsiEnableLogW(0xffff,log,0)!=0) throw new IOException("Could not enable MSI log");
            MsiSetExternalUIW(progress,(1u<<10)|(1u<<9)|(1u<<8),IntPtr.Zero);
            uint result=MsiInstallProductW(msi,"REBOOT=ReallySuppress");
            if (!cancelled || result!=1602)
                throw new InvalidOperationException($"MSI result {result}, cancellation requested {cancelled}. See {log}");
        } finally {
            MsiSetExternalUIW(null,0,IntPtr.Zero);
            GC.KeepAlive(progress);
            MsiEnableLogW(0,null,0);
            MsiSetInternalUI(original,IntPtr.Zero);
        }
    }
}
