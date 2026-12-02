#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>

#include "log.h"
#include "rtmp.h"

typedef struct {
    RTMP *rtmp;
    char *url;
} PreviewConnection;

static void close_connection(PreviewConnection *connection) {
    if (connection->rtmp) {
        RTMP_Close(connection->rtmp);
        RTMP_Free(connection->rtmp);
    }
    // librtmp retains pointers into the mutable URL until RTMP_Close.
    free(connection->url);
    free(connection);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm;
    (void) reserved;
    RTMP_LogSetLevel(RTMP_LOGCRIT);
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL
Java_com_gushu_longvc_PreviewRtmpSession_openNative(JNIEnv *env, jclass type, jstring uri, jint fd) {
    (void) type;
    PreviewConnection *connection = calloc(1, sizeof(*connection));
    if (!connection) return 0;
    connection->rtmp = RTMP_Alloc();
    if (!connection->rtmp) {
        close_connection(connection);
        return 0;
    }
    RTMP *rtmp = connection->rtmp;
    RTMP_Init(rtmp);
    const char *url = (*env)->GetStringUTFChars(env, uri, NULL);
    if (url) {
        connection->url = strdup(url);
        (*env)->ReleaseStringUTFChars(env, uri, url);
    }
    if (!connection->url || RTMP_SetupURL(rtmp, connection->url) != RTMP_SUCCESS ||
        rtmp->Link.protocol != RTMP_PROTOCOL_RTMP) {
        close_connection(connection);
        return 0;
    }

    // Java owns TCP setup and cancellation. librtmp owns only this duplicate.
    const int socket = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    rtmp->m_sb.sb_socket = socket;
    const struct timeval timeout = {.tv_sec = 4, .tv_usec = 0};
    rtmp->m_bSendCounter = TRUE;
    if (socket < 0 || setsockopt(socket, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) < 0 ||
        setsockopt(socket, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout)) < 0 ||
        RTMP_Connect1(rtmp, NULL) != RTMP_SUCCESS || RTMP_ConnectStream(rtmp, 0) != RTMP_SUCCESS) {
        close_connection(connection);
        return 0;
    }
    return (jlong) (intptr_t) connection;
}

JNIEXPORT jint JNICALL
Java_com_gushu_longvc_PreviewRtmpSession_readNative(JNIEnv *env, jclass type, jlong handle,
                                                  jbyteArray data, jint offset, jint length) {
    (void) type;
    PreviewConnection *connection = (PreviewConnection *) (intptr_t) handle;
    if (!connection || offset < 0 || length <= 0 || offset > (*env)->GetArrayLength(env, data) - length)
        return -1;
    jbyte buffer[32768];
    const int limit = length < (int) sizeof(buffer) ? length : (int) sizeof(buffer);
    const int count = RTMP_Read(connection->rtmp, (char *) buffer, limit);
    if (count > limit) return -1;
    if (count > 0) (*env)->SetByteArrayRegion(env, data, offset, count, buffer);
    return count;
}

JNIEXPORT void JNICALL
Java_com_gushu_longvc_PreviewRtmpSession_closeNative(JNIEnv *env, jclass type, jlong handle) {
    (void) env;
    (void) type;
    close_connection((PreviewConnection *) (intptr_t) handle);
}
