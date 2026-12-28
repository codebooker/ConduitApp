#include <cpuid.h>
#include <jni.h>

// Keep detection in baseline code. AVX also needs OS support for saving
// XMM and YMM state. XGETBV is only valid when CPUID reports OSXSAVE.
extern "C" JNIEXPORT jboolean JNICALL Java_local_relay_voice_SpeechEngine_supported(JNIEnv*,jclass){
    unsigned a,b,c,d;
    if(__get_cpuid_max(0,nullptr)<7)return JNI_FALSE;
    __cpuid(1,a,b,c,d);
    constexpr unsigned required=bit_SSE4_2|bit_FMA|bit_AVX|bit_F16C|bit_OSXSAVE;
    if((c&required)!=required)return JNI_FALSE;
    __asm__ volatile("xgetbv":"=a"(a),"=d"(d):"c"(0));
    if((a&6)!=6)return JNI_FALSE;
    __cpuid_count(7,0,a,b,c,d);
    return (b&(bit_AVX2|bit_BMI2))==(bit_AVX2|bit_BMI2);
}
