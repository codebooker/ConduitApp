#define WIN32_LEAN_AND_MEAN
#include <windows.h>
extern "C" {
#include <hidsdi.h>
}
#include <cstdio>
#include <cstring>
#include <vector>

// Only telephony and vendor collections with a standard Button page.
// Never register keyboard, mouse, consumer-media or generic desktop input.
static bool supported(USHORT page,USHORT usage){
    return usage&&(page==0x0b||page>=0xff00);
}
static bool buttons(const HIDP_BUTTON_CAPS* caps,USHORT count,int& report){
    report=-1;
    bool seen[129]={};
    for(int i=0;i<count;i++){
        auto& c=caps[i];
        if(c.UsagePage==7)return false;
        if(c.UsagePage!=9)continue;
        if(!c.IsAbsolute||c.IsAlias||(report>=0&&report!=c.ReportID))return false;
        report=c.ReportID;
        int first=c.IsRange?c.Range.UsageMin:c.NotRange.Usage;
        int last=c.IsRange?c.Range.UsageMax:first;
        if(first<1||last<first||last>128)return false;
        for(int n=first;n<=last;n++){
            if(seen[n])return false;
            seen[n]=true;
        }
    }
    return report>=0;
}
static int pressed(USAGE* usages,ULONG count){
    if(!count)return 0;
    if(count!=1||!usages[0]||usages[0]>128)return -1;
    return usages[0];
}
// One raw input message may include unrelated report IDs and several
// identical button snapshots. Never turn a batch into a series of edges.
struct ButtonBatch {
    bool seen=false;
    int value=0;
    bool add(int next){
        if(seen&&value!=next)return false;
        seen=true;
        value=next;
        return true;
    }
};
struct Switch {
    HANDLE handle;
    RID_DEVICE_INFO info{};
    std::vector<BYTE> data;
    int report=-1;
    USHORT length=0;
    PHIDP_PREPARSED_DATA parsed(){return reinterpret_cast<PHIDP_PREPARSED_DATA>(data.data());}
    bool inspect(HANDLE device){
        handle=device;
        UINT size=info.cbSize=sizeof info;
        if(GetRawInputDeviceInfoW(handle,RIDI_DEVICEINFO,&info,&size)!=sizeof info||
           info.dwType!=RIM_TYPEHID||!supported(info.hid.usUsagePage,info.hid.usUsage))return false;
        size=0;
        if(GetRawInputDeviceInfoW(handle,RIDI_PREPARSEDDATA,nullptr,&size)!=0||!size||size>65536)return false;
        data.resize(size);
        if(GetRawInputDeviceInfoW(handle,RIDI_PREPARSEDDATA,data.data(),&size)!=data.size())return false;
        HIDP_CAPS cap{};
        if(HidP_GetCaps(parsed(),&cap)!=HIDP_STATUS_SUCCESS||cap.UsagePage!=info.hid.usUsagePage||
           cap.Usage!=info.hid.usUsage||!cap.InputReportByteLength||cap.InputReportByteLength>4096)return false;
        length=cap.InputReportByteLength;
        USHORT n=cap.NumberInputButtonCaps;
        if(!n||n>256)return false;
        std::vector<HIDP_BUTTON_CAPS> list(n);
        return HidP_GetButtonCaps(HidP_Input,list.data(),&n,parsed())==HIDP_STATUS_SUCCESS&&buttons(list.data(),n,report);
    }
    bool read(LPARAM param,ButtonBatch& batch){
        UINT bytes=0;
        auto input=reinterpret_cast<HRAWINPUT>(param);
        if(GetRawInputData(input,RID_INPUT,nullptr,&bytes,sizeof(RAWINPUTHEADER))!=0||
           bytes<offsetof(RAWINPUT,data.hid.bRawData)||bytes>65536)return false;
        std::vector<BYTE> buf(bytes);
        if(GetRawInputData(input,RID_INPUT,buf.data(),&bytes,sizeof(RAWINPUTHEADER))!=buf.size())return false;
        auto raw=reinterpret_cast<RAWINPUT*>(buf.data());
        if(raw->header.hDevice!=handle)return true;
        auto& hid=raw->data.hid;
        if(raw->header.dwType!=RIM_TYPEHID||hid.dwSizeHid!=length||!hid.dwCount||
           hid.dwCount>(buf.size()-offsetof(RAWINPUT,data.hid.bRawData))/length)return false;
        for(DWORD i=0;i<hid.dwCount;i++){
            auto b=hid.bRawData+i*length;
            if(report&&b[0]!=report)continue;
            USAGE keys[128];ULONG count=128;
            if(HidP_GetUsages(HidP_Input,9,0,keys,&count,parsed(),reinterpret_cast<char*>(b),length)!=HIDP_STATUS_SUCCESS)return false;
            if(!batch.add(pressed(keys,count)))return false;
        }
        return true;
    }
    int watch(){
        HWND window=CreateWindowExW(0,L"STATIC",L"Conduit HID",0,0,0,0,0,HWND_MESSAGE,nullptr,GetModuleHandleW(nullptr),nullptr);
        RAWINPUTDEVICE target{info.hid.usUsagePage,info.hid.usUsage,RIDEV_INPUTSINK|RIDEV_DEVNOTIFY,window};
        if(!window||!RegisterRawInputDevices(&target,1,sizeof target))return 2;
        Switch current;
        if(!current.inspect(handle)||current.data!=data)return 2;
        int state=-2,last=-3;
        ULONGLONG sent=0;
        for(;;){
            MSG msg;DWORD age=0;
            if(PeekMessageW(&msg,nullptr,0,0,PM_REMOVE)){
                if(msg.message==WM_QUIT)return 0;
                if(msg.message==WM_INPUT_DEVICE_CHANGE&&reinterpret_cast<HANDLE>(msg.lParam)==handle)return 3;
                if(msg.message==WM_INPUT){
                    ButtonBatch batch;
                    if(!read(msg.lParam,batch))return 3;
                    if(batch.seen){
                        age=GetTickCount()-msg.time;
                        if(age>300)return 3;
                        state=batch.value;
                    }
                }
                DispatchMessageW(&msg);
            }else MsgWaitForMultipleObjects(0,nullptr,FALSE,25,QS_ALLINPUT);
            auto now=GetTickCount64();
            if(last==state&&now-sent<100)continue;
            FILETIME stamp;GetSystemTimeAsFileTime(&stamp);
            ULARGE_INTEGER ticks;ticks.LowPart=stamp.dwLowDateTime;ticks.HighPart=stamp.dwHighDateTime;
            if(std::printf("HID %d %llu\n",state,ticks.QuadPart/10000ULL-11644473600000ULL-age)<0||std::fflush(stdout))return 0;
            sent=now;last=state;
        }
    }
};
int hidButton(const char* selection){
    UINT count=0;
    if(GetRawInputDeviceList(nullptr,&count,sizeof(RAWINPUTDEVICELIST))!=0||count>4096)return 2;
    std::vector<RAWINPUTDEVICELIST> devices(count);
    auto n=GetRawInputDeviceList(devices.data(),&count,sizeof(RAWINPUTDEVICELIST));
    if(n>devices.size())return 2;
    for(UINT i=0;i<n;i++){
        if(devices[i].dwType!=RIM_TYPEHID)continue;
        Switch button;
        if(!button.inspect(devices[i].hDevice))continue;
        auto& hid=button.info.hid;
        char id[80];
        std::snprintf(id,sizeof id,"HID-%04lX-%04lX-%llX",hid.dwVendorId,hid.dwProductId,
            static_cast<unsigned long long>(reinterpret_cast<ULONG_PTR>(button.handle)));
        if(!selection)std::printf("H %s\n",id);
        else if(!std::strcmp(id,selection))return button.watch();
    }
    return selection?2:0;
}
bool hidButtonTest(){
    for(int key=1;key<=128;key++){
        ButtonBatch down,up;
        if(down.seen||up.seen)return false;
        for(int i=0;i<32;i++)if(!down.add(key)||!up.add(0))return false;
        if(!down.seen||!up.seen||down.value!=key||up.value!=0)return false;
        if(down.add(0)||up.add(key)||down.add(key%128+1)||down.add(-1))return false;
    }
    if(supported(1,6)||supported(7,1)||supported(12,1)||!supported(11,5)||!supported(0xff02,1))return false;
    HIDP_BUTTON_CAPS caps[2]={};
    auto& c=caps[0];c.UsagePage=9;c.ReportID=4;c.IsRange=TRUE;c.Range.UsageMin=1;c.Range.UsageMax=128;
    int id;
    if(buttons(caps,1,id))return false;
    c.IsAbsolute=TRUE;
    if(!buttons(caps,1,id)||id!=4)return false;
    caps[1]=c;
    if(buttons(caps,2,id))return false;
    caps[1].ReportID=5;
    if(buttons(caps,2,id))return false;
    caps[1].UsagePage=7;
    if(buttons(caps,2,id))return false;
    c.Range.UsageMax=129;
    USAGE keys[]={128,2};
    return !buttons(caps,1,id)&&pressed(keys,0)==0&&pressed(keys,1)==128&&pressed(keys,2)==-1;
}
