#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <jni.h>
#include <mmdeviceapi.h>
#include <new>

// Compare only in memory. No endpoint name or identifier is persisted.
static bool includeEndpoint(IMMDevice *device, unsigned long long &hash){
    LPWSTR id=nullptr;
    if(FAILED(device->GetId(&id)))return false;
    for(auto p=id;*p;++p)hash=(hash^*p)*1099511628211ULL;
    CoTaskMemFree(id);
    return true;
}
struct CaptureRoute {
    IMMDeviceEnumerator *devices;
    bool uninitialize;
};
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_MicGuard_begin(JNIEnv*,jclass){
    HRESULT init=CoInitializeEx(nullptr,COINIT_MULTITHREADED);
    if(FAILED(init)&&init!=RPC_E_CHANGED_MODE)return 0;
    IMMDeviceEnumerator *devices=nullptr;
    if(FAILED(CoCreateInstance(__uuidof(MMDeviceEnumerator),nullptr,CLSCTX_INPROC_SERVER,
                                  __uuidof(IMMDeviceEnumerator),(void**)&devices))){
        if(SUCCEEDED(init))CoUninitialize();
        return 0;
    }
    auto state=new(std::nothrow) CaptureRoute{devices,SUCCEEDED(init)};
    if(!state){devices->Release();if(SUCCEEDED(init))CoUninitialize();}
    return reinterpret_cast<jlong>(state);
}
extern "C" JNIEXPORT void JNICALL Java_local_relay_voice_MicGuard_end(JNIEnv*,jclass,jlong handle){
    auto state=reinterpret_cast<CaptureRoute*>(handle);
    if(!state)return;
    state->devices->Release();
    if(state->uninitialize)CoUninitialize();
    delete state;
}
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_MicGuard_route(JNIEnv*,jclass,jlong handle,jboolean useDefault){
    if(!handle)return 0;
    auto devices=reinterpret_cast<CaptureRoute*>(handle)->devices;
    unsigned long long hash=14695981039346656037ULL;
    bool ok=false;
    {
        if(useDefault){
            IMMDevice *mic=nullptr;
            if(SUCCEEDED(devices->GetDefaultAudioEndpoint(eCapture,eConsole,&mic))){
                ok=includeEndpoint(mic,hash);
                mic->Release();
            }
        }else{
            // Java Sound can truncate mixer names. Watch the active capture
            // set instead of guessing which of two similar names it opened.
            IMMDeviceCollection *inputs=nullptr;
            if(SUCCEEDED(devices->EnumAudioEndpoints(eCapture,DEVICE_STATE_ACTIVE,&inputs))){
                UINT n=0;
                ok=SUCCEEDED(inputs->GetCount(&n))&&n>0;
                for(UINT i=0;ok&&i<n;++i){
                    IMMDevice *mic=nullptr;
                    ok=SUCCEEDED(inputs->Item(i,&mic));
                    if(ok){ok=includeEndpoint(mic,hash);mic->Release();}
                }
                inputs->Release();
            }
        }
    }
    return ok?static_cast<jlong>(hash):0;
}

extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_AudioRoute_defaultSpeaker(JNIEnv* env,jclass cls){
    auto handle=Java_local_relay_voice_MicGuard_begin(env,cls);
    if(!handle)return 0;
    auto devices=reinterpret_cast<CaptureRoute*>(handle)->devices;
    IMMDevice *speaker=nullptr;
    unsigned long long hash=14695981039346656037ULL;
    bool ok=false;
    if(SUCCEEDED(devices->GetDefaultAudioEndpoint(eRender,eConsole,&speaker))){
        ok=includeEndpoint(speaker,hash);
        speaker->Release();
    }
    Java_local_relay_voice_MicGuard_end(env,cls,handle);
    return ok?static_cast<jlong>(hash):0;
}

// Stability is earned only while awake. Read one clock directly so a
// suspend between two clock samples cannot be mistaken for time online.
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Session_awakeMillis(JNIEnv*,jclass){
    ULONGLONG awake=0;
    static const auto precise=reinterpret_cast<decltype(&QueryUnbiasedInterruptTimePrecise)>(
        GetProcAddress(GetModuleHandleW(L"kernel32.dll"),"QueryUnbiasedInterruptTimePrecise"));
    if(precise)precise(&awake);
    else if(!QueryUnbiasedInterruptTime(&awake))return 0;
    return static_cast<jlong>(awake/10000);
}

// GetTickCount64 includes sleep, while unbiased interrupt time excludes it.
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Session_sleepMillis(JNIEnv*,jclass){
    ULONGLONG awake=0;
    if(!QueryUnbiasedInterruptTime(&awake))return 0;
    return static_cast<jlong>(GetTickCount64())-static_cast<jlong>(awake/10000);
}

// Check only Space on focus return. Its release may have gone to another app.
extern "C" JNIEXPORT jboolean JNICALL Java_local_relay_voice_Hotkey_spaceDown(JNIEnv*,jclass){
    return (GetAsyncKeyState(VK_SPACE)&0x8000)!=0;
}
// A stalled Swing dispatcher must not keep a local radio press alive.
// Only return a window owned by this process. Never inspect another app's input.
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Hotkey_localWindow(JNIEnv*,jclass){
    HWND window=GetForegroundWindow();
    DWORD pid=0;
    if(!window||!GetWindowThreadProcessId(window,&pid)||pid!=GetCurrentProcessId()||IsIconic(window))return 0;
    return reinterpret_cast<jlong>(window);
}
extern "C" JNIEXPORT jboolean JNICALL Java_local_relay_voice_Hotkey_primaryDown(JNIEnv*,jclass){
    // GetAsyncKeyState uses physical buttons, while Swing reports the logical primary.
    return (GetAsyncKeyState(GetSystemMetrics(SM_SWAPBUTTON)?VK_RBUTTON:VK_LBUTTON)&0x8000)!=0;
}
// GetCapture() is thread-local. The audio worker needs the AWT window
// thread's capture owner, even if the Swing dispatcher is busy.
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Hotkey_mouseCapture(JNIEnv*,jclass){
    HWND window=GetForegroundWindow();
    DWORD pid=0;
    DWORD thread=window?GetWindowThreadProcessId(window,&pid):0;
    GUITHREADINFO info{};
    info.cbSize=sizeof(info);
    if(!thread||pid!=GetCurrentProcessId()||!GetGUIThreadInfo(thread,&info))return 0;
    return reinterpret_cast<jlong>(info.hwndCapture);
}

// This thread owns just one registered chord. No keyboard hook or text capture.
extern "C" JNIEXPORT jint JNICALL Java_local_relay_voice_Hotkey_bind(JNIEnv*,jclass,jint key){
    if(key!=VK_SPACE && (key<VK_F1 || key>VK_F11))return ERROR_INVALID_PARAMETER;
    if(RegisterHotKey(nullptr,1,MOD_CONTROL|MOD_ALT|MOD_NOREPEAT,key))return 0;
    DWORD err=GetLastError();
    return err?err:ERROR_HOTKEY_ALREADY_REGISTERED;
}
extern "C" JNIEXPORT void JNICALL Java_local_relay_voice_Hotkey_unbind(JNIEnv*,jclass){
    UnregisterHotKey(nullptr,1);
}
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Hotkey_tickMillis(JNIEnv*,jclass){
    return static_cast<jlong>(GetTickCount64());
}
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Hotkey_pollPress(JNIEnv*,jclass,jint key,jboolean held){
    MSG msg;
    MsgWaitForMultipleObjects(0,nullptr,FALSE,held?10:60,QS_HOTKEY);
    jlong stamp=-1;
    while(PeekMessageW(&msg,nullptr,WM_HOTKEY,WM_HOTKEY,PM_REMOVE))
        if(msg.wParam==1 && HIWORD(msg.lParam)==key){
            // Extend the 32-bit message time across the most recent tick rollover.
            const auto now=GetTickCount64();
            stamp=static_cast<jlong>(now)-static_cast<DWORD>(now-msg.time);
        }
    return stamp;
}
extern "C" JNIEXPORT jboolean JNICALL Java_local_relay_voice_Hotkey_down(JNIEnv*,jclass,jint key){
    return (key==VK_SPACE || (key>=VK_F1 && key<=VK_F11)) &&
        (GetAsyncKeyState(VK_CONTROL)&GetAsyncKeyState(VK_MENU)&GetAsyncKeyState(key)&0x8000)!=0;
}
