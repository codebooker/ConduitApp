#include <jni.h>
#include <SystemConfiguration/SystemConfiguration.h>
#include <Carbon/Carbon.h>
#include <CoreGraphics/CoreGraphics.h>
#include <Security/Security.h>
#include <mach/mach_time.h>
#include <atomic>
#include <chrono>
#include <thread>

#define JNI(name) Java_local_relay_voice_##name
// Read both default routes in one local snapshot. Missing families are valid.
// Keep the ordered identity in memory only, never in connection diagnostics.
extern "C" JNIEXPORT jbyteArray JNICALL JNI(MacPath_defaults)(JNIEnv* env,jclass){
    auto store=SCDynamicStoreCreate(nullptr,CFSTR("Conduit route check"),nullptr,nullptr);
    if(!store)return nullptr;
    const void* families[]={CFSTR("State:/Network/Global/IPv4"),CFSTR("State:/Network/Global/IPv6")};
    auto keys=CFArrayCreate(nullptr,families,2,&kCFTypeArrayCallBacks);
    auto snapshot=keys?SCDynamicStoreCopyMultiple(store,keys,nullptr):nullptr;
    if(keys)CFRelease(keys);
    CFRelease(store);
    if(!snapshot)return nullptr;
    const void* fields[]={CFSTR("PrimaryInterface"),CFSTR("PrimaryService"),CFSTR("Router")};
    const void* values[6];
    int count=0;
    for(auto family:families){
        auto route=static_cast<CFDictionaryRef>(CFDictionaryGetValue(snapshot,family));
        if(route&&CFGetTypeID(route)!=CFDictionaryGetTypeID())route=nullptr;
        for(auto field:fields){
            auto value=route?CFDictionaryGetValue(route,field):nullptr;
            values[count++]=value&&CFGetTypeID(value)==CFStringGetTypeID()?value:CFSTR("");
        }
    }
    auto identity=CFArrayCreate(nullptr,values,count,&kCFTypeArrayCallBacks);
    CFRelease(snapshot);
    if(!identity)return nullptr;
    auto data=CFPropertyListCreateData(nullptr,identity,kCFPropertyListBinaryFormat_v1_0,0,nullptr);
    CFRelease(identity);
    if(!data)return nullptr;
    auto size=CFDataGetLength(data);
    auto result=env->NewByteArray(size);
    if(result)env->SetByteArrayRegion(result,0,size,reinterpret_cast<const jbyte*>(CFDataGetBytePtr(data)));
    CFRelease(data);
    return result;
}

extern "C" JNIEXPORT jlong JNICALL JNI(Accessory_helperMillis)(JNIEnv*,jclass){
    mach_timebase_info_data_t scale;
    mach_timebase_info(&scale);
    return mach_continuous_time()*double(scale.numer)/scale.denom/1e6;
}
extern "C" JNIEXPORT jlong JNICALL JNI(Session_sleepMillis)(JNIEnv*,jclass){
    mach_timebase_info_data_t scale;
    mach_timebase_info(&scale);
    auto awake=mach_absolute_time();
    return (mach_continuous_time()-awake)*double(scale.numer)/scale.denom/1e6;
}

// Only sampled for an actual mouse PTT. A different release count means
// another click started while Swing was delayed, even if the button is down.
extern "C" JNIEXPORT jlong JNICALL JNI(MacLifecycle_mouseStamp)(JNIEnv*,jclass){
    constexpr auto source=kCGEventSourceStateCombinedSessionState;
    auto before=CGEventSourceCounterForEventType(source,kCGEventLeftMouseUp);
    if(!CGEventSourceButtonState(source,kCGMouseButtonLeft))return -1;
    return before==CGEventSourceCounterForEventType(source,kCGEventLeftMouseUp)?jlong(before):-1;
}

// Read only Conduit's random wrapping key. Never put credentials on a command line.
extern "C" JNIEXPORT jbyteArray JNICALL JNI(MacVault_key)(JNIEnv* env,jclass,jboolean create){
    auto q=CFDictionaryCreateMutable(nullptr,0,&kCFTypeDictionaryKeyCallBacks,&kCFTypeDictionaryValueCallBacks);
    CFDictionarySetValue(q,kSecClass,kSecClassGenericPassword);
    CFDictionarySetValue(q,kSecAttrService,CFSTR("app.conduitradio.desktop"));
    CFDictionarySetValue(q,kSecAttrAccount,CFSTR("Conduit local encryption v1"));
    CFDictionarySetValue(q,kSecReturnData,kCFBooleanTrue);
    CFTypeRef data=nullptr;
    auto status=SecItemCopyMatching(q,&data);
    if(status==errSecItemNotFound && create){
        UInt8 bytes[32];
        if(SecRandomCopyBytes(kSecRandomDefault,sizeof bytes,bytes)==errSecSuccess){
            auto value=CFDataCreate(nullptr,bytes,sizeof bytes);
            memset_s(bytes,sizeof bytes,0,sizeof bytes);
            CFDictionaryRemoveValue(q,kSecReturnData);
            CFDictionarySetValue(q,kSecValueData,value);
            status=SecItemAdd(q,nullptr);
            CFRelease(value);
            if(status==errSecSuccess||status==errSecDuplicateItem){
                CFDictionaryRemoveValue(q,kSecValueData);
                CFDictionarySetValue(q,kSecReturnData,kCFBooleanTrue);
                status=SecItemCopyMatching(q,&data);
            }
        }
    }
    CFRelease(q);
    jbyteArray key=nullptr;
    if(data){
        auto d=(CFDataRef)data;
        if(status==errSecSuccess&&CFGetTypeID(d)==CFDataGetTypeID()&&CFDataGetLength(d)==32){
            key=env->NewByteArray(32);
            if(key)env->SetByteArrayRegion(key,0,32,(const jbyte*)CFDataGetBytePtr(d));
        }
        CFRelease(data);
    }
    return key;
}

// Register a single chosen shortcut, without monitoring other keys.
static EventHotKeyRef hot;
static EventHandlerRef handler;
static UInt32 serial;
static std::atomic<int> active;
static std::atomic<jlong> held,edge;
static jlong sequence;
static std::atomic<double> pressedAt;
static const UInt32 keys[]={kVK_Space,kVK_F1,kVK_F2,kVK_F3,kVK_F4,kVK_F5,kVK_F6,kVK_F7,kVK_F8,kVK_F9,kVK_F10,kVK_F11};
static OSStatus event(EventHandlerCallRef,EventRef e,void*){
    EventHotKeyID id{};
    if(GetEventParameter(e,kEventParamDirectObject,typeEventHotKeyID,nullptr,sizeof id,nullptr,&id)
       || id.signature!='Cndt'||id.id!=serial)return eventNotHandledErr;
    if(GetEventKind(e)==kEventHotKeyReleased){held=0;edge=0;}
    else if(active.load()&&!held.load()){
        pressedAt=GetEventTime(e);
        held=++sequence;
        edge=sequence;
    }
    return noErr;
}
extern "C" JNIEXPORT jint JNICALL JNI(Hotkey_bind)(JNIEnv*,jclass,jint key){
    if(key!=32&&(key<112||key>122))return -1;
    __block OSStatus result=-1;
    dispatch_sync(dispatch_get_main_queue(),^{
        if(hot)return;
        EventTypeSpec events[]={{kEventClassKeyboard,kEventHotKeyPressed},{kEventClassKeyboard,kEventHotKeyReleased}};
        if(!handler&&InstallApplicationEventHandler(event,2,events,nullptr,&handler)!=noErr)return;
        result=RegisterEventHotKey(keys[key==32?0:key-111],controlKey|optionKey,{'Cndt',++serial},GetApplicationEventTarget(),0,&hot);
        if(!result)active=key;
    });
    return result;
}
extern "C" JNIEXPORT void JNICALL JNI(Hotkey_unbind)(JNIEnv*,jclass){
    dispatch_sync(dispatch_get_main_queue(),^{
        if(hot)UnregisterEventHotKey(hot);
        hot=nullptr;active=0;held=0;edge=0;
    });
}
// Check only the registered chord while a Carbon press is active. Capture
// must observe release even if the Java shortcut worker cannot run.
extern "C" JNIEXPORT jlong JNICALL JNI(Hotkey_stamp)(JNIEnv*,jclass,jint key){
    jlong token=held.load();
    if(!token||!key||key!=active.load())return -1;
    constexpr auto source=kCGEventSourceStateCombinedSessionState;
    constexpr auto modifiers=kCGEventFlagMaskControl|kCGEventFlagMaskAlternate;
    if(!CGEventSourceKeyState(source,keys[key==32?0:key-111])||
            (CGEventSourceFlagsState(source)&modifiers)!=modifiers){
        held.compare_exchange_strong(token,0);
        return -1;
    }
    return token==held.load()?token:-1;
}
extern "C" JNIEXPORT jlong JNICALL JNI(Hotkey_ageMs)(JNIEnv*,jclass,jlong token){
    double ms=(GetCurrentEventTime()-pressedAt.load())*1000;
    return token==held.load()&&ms>=0&&ms<=300?static_cast<jlong>(ms):-1;
}
extern "C" JNIEXPORT jlong JNICALL JNI(Hotkey_pressed)(JNIEnv*,jclass,jint key){
    std::this_thread::sleep_for(std::chrono::milliseconds(15));
    return active==key?edge.exchange(0):0;
}
