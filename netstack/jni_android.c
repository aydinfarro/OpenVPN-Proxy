#include <jni.h>
#include "_cgo_export.h"

JNIEXPORT jint JNICALL Java_de_blinkt_openvpn_proxy_PacketTunnel_start(
        JNIEnv *env, jclass type, jstring local, jstring dns, jint mtu) {
    const char *addresses = (*env)->GetStringUTFChars(env, local, NULL);
    if (!addresses) return -1;
    const char *servers = (*env)->GetStringUTFChars(env, dns, NULL);
    int fd = -1;
    if (servers) {
        fd = startTunnel((char *)addresses, (char *)servers, mtu);
        (*env)->ReleaseStringUTFChars(env, dns, servers);
    }
    (*env)->ReleaseStringUTFChars(env, local, addresses);
    return fd;
}

JNIEXPORT void JNICALL Java_de_blinkt_openvpn_proxy_PacketTunnel_stop(JNIEnv *env, jclass type) {
    stopTunnel();
}

JNIEXPORT jint JNICALL Java_de_blinkt_openvpn_proxy_PacketTunnel_dial(
        JNIEnv *env, jclass type, jstring host, jint port) {
    const char *name = (*env)->GetStringUTFChars(env, host, NULL);
    if (!name) return -1;
    int fd = connectTunnel((char *)name, port);
    (*env)->ReleaseStringUTFChars(env, host, name);
    return fd;
}
