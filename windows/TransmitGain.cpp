#include <jni.h>
#include "../android/Voice/SpeechFilter.h"

// The Windows trim helper and the shared JNI entry point support -24 to +6 dB.
// Each SpeechFilter snapshots this thread-local value in its constructor.
extern "C" JNIEXPORT jdouble JNICALL Java_local_relay_voice_TransmitGain_swap(
        JNIEnv*,jclass,jdouble linear){
    const double previous=SpeechFilter::nextTrim;
    SpeechFilter::nextTrim=std::clamp(double(linear),0.06,2.0);
    return previous;
}
