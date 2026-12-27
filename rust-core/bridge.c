#include <jni.h>
#include <stdint.h>
extern int packet_start(const char *, const char *, int);
extern int packet_listen(int, int, int);
extern void packet_stop(int);
extern int64_t packet_stat(int);

#define JNI(name) Java_de_blinkt_openvpn_proxy_PacketTunnel_##name
JNIEXPORT jint JNICALL JNI(start)(JNIEnv *env, jclass type, jstring local, jstring dns, jint mtu) {
    const char *addresses = (*env)->GetStringUTFChars(env, local, NULL);
    if (!addresses) return -1;
    const char *servers = (*env)->GetStringUTFChars(env, dns, NULL);
    int fd = -1;
    if (servers) {
        fd = packet_start(addresses, servers, mtu);
        (*env)->ReleaseStringUTFChars(env, dns, servers);
    }
    (*env)->ReleaseStringUTFChars(env, local, addresses);
    return fd;
}
JNIEXPORT jboolean JNICALL JNI(listen)(JNIEnv *env,jclass type,jint socks,jint http,jboolean filter) {
    return packet_listen(socks,http,filter);
}
JNIEXPORT void JNICALL JNI(stop)(JNIEnv *env,jclass type,jboolean all) {
    packet_stop(all);
}
JNIEXPORT jlong JNICALL JNI(stat)(JNIEnv *env,jclass type,jint index) {
    return packet_stat(index);
}
