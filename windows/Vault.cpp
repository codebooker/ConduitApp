#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <wincrypt.h>
#include <jni.h>

// Bind each encrypted value to the signed-in Windows user and account slot.
extern "C" JNIEXPORT jbyteArray JNICALL Java_local_relay_voice_Vault_transform(
        JNIEnv *env,jclass,jbyteArray value,jbyteArray context,jboolean protect){
    jbyte *raw=env->GetByteArrayElements(value,nullptr);
    if(!raw)return nullptr;
    jbyte *tag=env->GetByteArrayElements(context,nullptr);
    if(!tag){env->ReleaseByteArrayElements(value,raw,JNI_ABORT);return nullptr;}
    DATA_BLOB data={(DWORD)env->GetArrayLength(value),(BYTE*)raw};
    DATA_BLOB entropy={(DWORD)env->GetArrayLength(context),(BYTE*)tag};
    DATA_BLOB output{};
    BOOL ok=protect?CryptProtectData(&data,L"Conduit",&entropy,nullptr,nullptr,CRYPTPROTECT_UI_FORBIDDEN,&output)
                   :CryptUnprotectData(&data,nullptr,&entropy,nullptr,nullptr,CRYPTPROTECT_UI_FORBIDDEN,&output);
    if(protect)SecureZeroMemory(raw,data.cbData);
    env->ReleaseByteArrayElements(value,raw,JNI_ABORT);
    env->ReleaseByteArrayElements(context,tag,JNI_ABORT);
    jbyteArray result=nullptr;
    if(ok){
        result=env->NewByteArray(output.cbData);
        if(result)env->SetByteArrayRegion(result,0,output.cbData,(jbyte*)output.pbData);
    }
    if(output.pbData){SecureZeroMemory(output.pbData,output.cbData);LocalFree(output.pbData);}
    return result;
}
