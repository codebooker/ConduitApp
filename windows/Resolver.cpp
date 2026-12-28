#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <jni.h>
#include <iphlpapi.h>
#include <algorithm>
#include <array>
#include <vector>
#include <cstring>

// Snapshot IPv4 or IPv6 defaults for discovery or the actual peer
// route for a radio session (including scoped IPv6 and split VPN routes).
// No test traffic, DNS lookup or adapter enumeration on the audio thread.
extern "C" JNIEXPORT jlongArray JNICALL Java_local_relay_voice_Session_routePath(
        JNIEnv* env,jclass,jbyteArray address,jint scope){
    std::vector<std::array<jlong,3>> paths;
    if(address){
        SOCKADDR_INET dest={},source={};
        int size=env->GetArrayLength(address);
        if(size==4){
            dest.Ipv4.sin_family=AF_INET;
            env->GetByteArrayRegion(address,0,4,reinterpret_cast<jbyte*>(&dest.Ipv4.sin_addr));
        }else if(size==16){
            dest.Ipv6.sin6_family=AF_INET6;
            dest.Ipv6.sin6_scope_id=scope;
            env->GetByteArrayRegion(address,0,16,reinterpret_cast<jbyte*>(&dest.Ipv6.sin6_addr));
        }else return nullptr;
        MIB_IPFORWARD_ROW2 row={};
        if(GetBestRoute2(nullptr,0,nullptr,&dest,0,&row,&source)!=NO_ERROR)return nullptr;
        if(size==16){
            jlong key[5]={static_cast<jlong>(row.InterfaceLuid.Value)};
            std::memcpy(key+1,&row.NextHop.Ipv6.sin6_addr,16);
            std::memcpy(key+3,&source.Ipv6.sin6_addr,16);
            auto result=env->NewLongArray(5);
            if(result)env->SetLongArrayRegion(result,0,5,key);
            return result;
        }
        paths.push_back({static_cast<jlong>(row.InterfaceLuid.Value),
            row.NextHop.Ipv4.sin_addr.s_addr,source.Ipv4.sin_addr.s_addr});
    }else{
        PMIB_IPFORWARD_TABLE2 routes=nullptr;
        // With no destination the second argument selects the default
        // family. Zero selects IPv4 and six selects IPv6.
        const ADDRESS_FAMILY family=scope==6?AF_INET6:AF_INET;
        if(GetIpForwardTable2(family,&routes)!=NO_ERROR)return nullptr;
        ULONGLONG best=~0ULL;
        for(ULONG i=0;i<routes->NumEntries;++i){
            const auto &row=routes->Table[i];
            if(row.DestinationPrefix.PrefixLength||!row.ValidLifetime||row.Loopback)continue;
            MIB_IPINTERFACE_ROW iface={};
            iface.Family=family;
            iface.InterfaceLuid=row.InterfaceLuid;
            if(GetIpInterfaceEntry(&iface)!=NO_ERROR||!iface.Connected)continue;
            ULONGLONG metric=static_cast<ULONGLONG>(row.Metric)+iface.Metric;
            // Preserve equal-cost routes across arbitrary table ordering.
            if(metric>best)continue;
            if(metric<best){best=metric;paths.clear();}
            std::array<jlong,3> key={static_cast<jlong>(row.InterfaceLuid.Value),0,0};
            if(family==AF_INET6)std::memcpy(key.data()+1,&row.NextHop.Ipv6.sin6_addr,16);
            else key[1]=row.NextHop.Ipv4.sin_addr.s_addr;
            paths.push_back(key);
        }
        FreeMibTable(routes);
        std::sort(paths.begin(),paths.end());
        // No default is a valid state on a machine with specific routes.
    }
    auto result=env->NewLongArray(static_cast<jsize>(3*paths.size()));
    if(result){
        jsize index=0;
        for(const auto &key:paths){
            env->SetLongArrayRegion(result,index,3,key.data());
            index+=3;
        }
    }
    return result;
}

// A new network may use a different IP family from the previous socket.
// Inspect both default routes locally. If enumeration fails, leave the
// bounded login retry in charge instead of waiting forever.
extern "C" JNIEXPORT jboolean JNICALL Java_local_relay_voice_Session_hasDefaultRoute(
        JNIEnv*,jclass){
    PMIB_IPFORWARD_TABLE2 routes=nullptr;
    if(GetIpForwardTable2(AF_UNSPEC,&routes)!=NO_ERROR)return JNI_TRUE;
    bool available=false;
    for(ULONG i=0;i<routes->NumEntries;++i){
        const auto &route=routes->Table[i];
        if(route.DestinationPrefix.PrefixLength||!route.ValidLifetime||route.Loopback)continue;
        MIB_IF_ROW2 adapter={};
        adapter.InterfaceLuid=route.InterfaceLuid;
        if(GetIfEntry2(&adapter)!=NO_ERROR||adapter.OperStatus==IfOperStatusUp){
            available=true;
            break;
        }
    }
    FreeMibTable(routes);
    return available;
}

// Consult the actual peer route, so LAN and VPN radios still work without
// a public default route. This does not send a probe or open another socket.
extern "C" JNIEXPORT jboolean JNICALL Java_local_relay_voice_Session_hasRoute(
        JNIEnv* env,jclass,jbyteArray address,jint scope){
    SOCKADDR_INET dest={};
    int size=env->GetArrayLength(address);
    if(size==4){
        dest.Ipv4.sin_family=AF_INET;
        env->GetByteArrayRegion(address,0,4,reinterpret_cast<jbyte*>(&dest.Ipv4.sin_addr));
    }else if(size==16){
        dest.Ipv6.sin6_family=AF_INET6;
        dest.Ipv6.sin6_scope_id=scope;
        env->GetByteArrayRegion(address,0,16,reinterpret_cast<jbyte*>(&dest.Ipv6.sin6_addr));
    }else return JNI_FALSE;
    DWORD index=0;
    return GetBestInterfaceEx(reinterpret_cast<sockaddr*>(&dest),&index)==NO_ERROR&&index!=0;
}

// Bypass the JVM's positive and negative address caches on recovery.
// Keep Windows hosts, VPN/split DNS policy and address ordering intact.
extern "C" JNIEXPORT jobjectArray JNICALL Java_local_relay_voice_SessionDns_windowsAddresses(
        JNIEnv* env,jclass,jstring host,jboolean ipv4){
    if(!host||env->GetStringLength(host)>255)return nullptr;
    wchar_t name[256]={};
    env->GetStringRegion(host,0,env->GetStringLength(host),reinterpret_cast<jchar*>(name));
    if(env->ExceptionCheck()||!name[0])return nullptr;
    WSADATA wsa;
    if(WSAStartup(MAKEWORD(2,2),&wsa)!=0)return nullptr;
    ADDRINFOW hint={},*records=nullptr;
    hint.ai_family=ipv4?AF_INET:AF_UNSPEC;
    hint.ai_socktype=SOCK_DGRAM;
    jobjectArray result=nullptr;
    if(GetAddrInfoW(name,nullptr,&hint,&records)==0){
        int count=0;
        for(auto p=records;p;p=p->ai_next)
            if(p->ai_family==AF_INET||p->ai_family==AF_INET6)++count;
        jclass bytes=env->FindClass("[B");
        if(bytes)result=env->NewObjectArray(count,bytes,nullptr);
        int index=0;
        for(auto p=records;result&&p;p=p->ai_next){
            if(p->ai_family!=AF_INET&&p->ai_family!=AF_INET6)continue;
            bool v6=p->ai_family==AF_INET6;
            jbyteArray row=env->NewByteArray(v6?20:4);
            if(!row)break;
            if(v6){
                auto ip=reinterpret_cast<sockaddr_in6*>(p->ai_addr);
                env->SetByteArrayRegion(row,0,16,reinterpret_cast<const jbyte*>(&ip->sin6_addr));
                auto scope=htonl(ip->sin6_scope_id);
                env->SetByteArrayRegion(row,16,4,reinterpret_cast<const jbyte*>(&scope));
            }else{
                auto ip=reinterpret_cast<sockaddr_in*>(p->ai_addr);
                env->SetByteArrayRegion(row,0,4,reinterpret_cast<const jbyte*>(&ip->sin_addr));
            }
            env->SetObjectArrayElement(result,index++,row);
            env->DeleteLocalRef(row);
            if(env->ExceptionCheck())break;
        }
        FreeAddrInfoW(records);
    }
    WSACleanup();
    return result;
}
