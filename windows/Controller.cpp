#define WIN32_LEAN_AND_MEAN
#define DIRECTINPUT_VERSION 0x0800
#include <windows.h>
#include <dinput.h>
#include <cstdio>
#include <cstring>

// A separate process keeps a stalled controller driver off the radio thread.
// DirectInput enumerates only game controllers. HID switches use a separate filter.
int hidButton(const char* selection);
bool hidButtonTest();
static BOOL CALLBACK list(const DIDEVICEINSTANCEW* info,void*){
    wchar_t id[40]={};
    if(!StringFromGUID2(info->guidInstance,id,40))return DIENUM_CONTINUE;
    char name[1024]={};
    if(!WideCharToMultiByte(CP_UTF8,0,info->tszProductName,-1,name,sizeof(name),nullptr,nullptr))return DIENUM_CONTINUE;
    for(char* p=name;*p;p++)if((unsigned char)*p<32)*p=' ';
    std::printf("C %ls %s\n",id,name);
    return DIENUM_CONTINUE;
}
struct Selection {const char* wanted;GUID id;bool found;};
static BOOL CALLBACK selectDevice(const DIDEVICEINSTANCEW* info,void* param){
    auto& pick=*static_cast<Selection*>(param);
    wchar_t id[40]={};char ascii[40]={};
    if(!StringFromGUID2(info->guidInstance,id,40))return DIENUM_CONTINUE;
    if(!WideCharToMultiByte(CP_UTF8,0,id,-1,ascii,sizeof(ascii),nullptr,nullptr)||std::strcmp(ascii,pick.wanted))return DIENUM_CONTINUE;
    pick.id=info->guidInstance;pick.found=true;return DIENUM_STOP;
}
static int button(const DIJOYSTATE2& state){
    int pressed=0;
    for(int i=0;i<128;i++)if(state.rgbButtons[i]&0x80){
        if(pressed)return -1;
        pressed=i+1;
    }
    return pressed;
}
static int watch(IDirectInputDevice8W* device,HWND window){
    if(FAILED(device->SetDataFormat(&c_dfDIJoystick2))||
       FAILED(device->SetCooperativeLevel(window,DISCL_BACKGROUND|DISCL_NONEXCLUSIVE))||
       FAILED(device->Acquire()))return 2;
    int last=-2;
    ULONGLONG sent=0;
    for(;;){
        MSG msg;
        while(PeekMessageW(&msg,nullptr,0,0,PM_REMOVE)){
            if(msg.message==WM_QUIT)return 0;
            DispatchMessageW(&msg);
        }
        DIJOYSTATE2 state={};
        if(FAILED(device->Poll())||FAILED(device->GetDeviceState(sizeof(state),&state)))return 3;
        int value=button(state);
        ULONGLONG now=GetTickCount64();
        if(last!=value||now-sent>=100){
            FILETIME stamp;GetSystemTimeAsFileTime(&stamp);
            ULARGE_INTEGER ticks;ticks.LowPart=stamp.dwLowDateTime;ticks.HighPart=stamp.dwHighDateTime;
            auto ms=ticks.QuadPart/10000ULL-11644473600000ULL;
            if(std::printf("BUTTON %d %llu\n",value,ms)<0||std::fflush(stdout))return 0;
            sent=now;last=value;
        }
        Sleep(10);
    }
}
int main(int argc,char** argv){
    if(argc==2&&!std::strcmp(argv[1],"--self-test")){
        DIJOYSTATE2 s={};
        if(button(s)!=0)return 1;
        for(int i=0;i<128;i++){
            s.rgbButtons[i]=128;if(button(s)!=i+1)return 1;
            s.rgbButtons[(i+1)%128]=128;if(button(s)!=-1)return 1;
            s={};
        }
        if(!hidButtonTest())return 1;
        std::puts("PASS 128 controller buttons, HID collection filter, duplicate snapshots and conflicting batches");return 0;
    }
    if(argc!=2)return 1;
    if(!std::strcmp(argv[1],"hid-list"))return hidButton(nullptr);
    if(!std::strncmp(argv[1],"HID-",4))return hidButton(argv[1]);
    auto instance=GetModuleHandleW(nullptr);
    IDirectInput8W* input=nullptr;
    if(FAILED(DirectInput8Create(instance,DIRECTINPUT_VERSION,IID_IDirectInput8W,(void**)&input,nullptr)))return 2;
    int code=2;
    if(!std::strcmp(argv[1],"list")){
        code=FAILED(input->EnumDevices(DI8DEVCLASS_GAMECTRL,list,nullptr,DIEDFL_ATTACHEDONLY))?2:0;
    }else{
        Selection pick={argv[1],{},false};
        IDirectInputDevice8W* device=nullptr;
        if(SUCCEEDED(input->EnumDevices(DI8DEVCLASS_GAMECTRL,selectDevice,&pick,DIEDFL_ATTACHEDONLY))&&pick.found&&
           SUCCEEDED(input->CreateDevice(pick.id,&device,nullptr))){
            HWND window=CreateWindowExW(0,L"STATIC",L"Conduit PTT",WS_POPUP,0,0,0,0,nullptr,nullptr,instance,nullptr);
            if(window){code=watch(device,window);device->Unacquire();DestroyWindow(window);}
            device->Release();
        }
    }
    input->Release();return code;
}
