// Build with tests/RouteSnapshotTest.ps1. No real route or adapter changes.
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#include <jni.h>
#include <array>
#include <cassert>
#include <cstdio>
#include <cstring>

static MIB_IPFORWARD_TABLE2 table{};
static IN6_ADDR temporary{};
static int peerQueries;
static ULONG defaults(ADDRESS_FAMILY family,PMIB_IPFORWARD_TABLE2* result){
    assert(family==AF_INET6);
    *result=&table;
    return NO_ERROR;
}
static ULONG adapter(PMIB_IPINTERFACE_ROW row){
    assert(row->InterfaceLuid.Value==table.Table[0].InterfaceLuid.Value);
    row->Connected=TRUE;
    return NO_ERROR;
}
static ULONG peer(PMIB_IPFORWARD_ROW2 row,SOCKADDR_INET* source){
    ++peerQueries;
    *row=table.Table[0];
    source->Ipv6.sin6_addr=temporary;
    return NO_ERROR;
}
#define GetIpForwardTable2 defaults
#define GetIpInterfaceEntry adapter
#define FreeMibTable(p) assert((p)==&table)
#define GetBestRoute2(a,b,c,d,e,row,source) peer(row,source)
#include "../Resolver.cpp"

static std::array<jlong,5> result;
static jsize length;
static _jlongArray out;
static _jbyteArray address;
static auto snapshot(bool selected){
    JNINativeInterface_ api{};
    api.GetArrayLength=[](JNIEnv*,jarray)->jsize{return 16;};
    api.GetByteArrayRegion=[](JNIEnv*,jbyteArray,jsize,jsize n,jbyte* bytes){std::memset(bytes,0,n);};
    api.NewLongArray=[](JNIEnv*,jsize n)->jlongArray{
        assert(n==3||n==5);
        length=n;
        result.fill(0);
        return &out;
    };
    api.SetLongArrayRegion=[](JNIEnv*,jlongArray,jsize at,jsize count,const jlong* values){
        assert(at>=0&&at+count<=length);
        std::copy_n(values,count,result.begin()+at);
    };
    JNIEnv env{&api};
    auto key=Java_local_relay_voice_Session_routePath(&env,nullptr,selected?&address:nullptr,6);
    assert(key==&out&&length==(selected?5:3));
    return result;
}
int main(){
    table.NumEntries=1;
    auto& row=table.Table[0];
    row.ValidLifetime=300;
    row.InterfaceLuid.Value=42;
    auto& gateway=row.NextHop.Ipv6.sin6_addr;
    gateway.s6_addr[0]=0xfe;
    gateway.s6_addr[1]=0x80;
    gateway.s6_addr[15]=1;
    temporary.s6_addr[15]=12;
    auto initial=snapshot(false);
    assert(peerQueries==0);
    auto selected=snapshot(true);
    temporary.s6_addr[15]=13;
    assert(snapshot(false)==initial&&peerQueries==1);
    assert(snapshot(true)!=selected);
    for(auto& byte:gateway.s6_addr){
        byte^=1;
        assert(snapshot(false)!=initial);
        byte^=1;
    }
    assert(snapshot(false)==initial);
    row.InterfaceLuid.Value++;
    assert(snapshot(false)!=initial);
    std::puts("PASS Windows IPv6 default ignores privacy rotation, peer tracks source, all 16 router bytes and interface changes detected");
}
