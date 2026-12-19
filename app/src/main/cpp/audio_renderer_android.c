/* audio_renderer_android.c — 音频渲染器：压缩帧(ct: 2=AAC, 3=AAC-ELD, 0=PCM)经 JNI 推给 Java 解码播放 */
#include <stdlib.h>
#include <stdint.h>
#include <stdbool.h>
#include <string.h>
#include <jni.h>
#include <android/log.h>

typedef unsigned int guint;
#include "../../../../uxplay/renderers/audio_renderer.h"
#include "jni_bridge.h"

extern JavaVM *g_vm;

static unsigned char compression = 3;  /* 默认 AAC-ELD（镜像） */
static long audio_push_count = 0;

int alac_wrap_decode(const unsigned char *in, int len, unsigned char *out, int out_cap);

void bridge_push_audio_c(unsigned char *data, int len, unsigned char ct, uint64_t ntp_local) {
    JNIEnv *env = NULL;
    bridge_attach_env(&env);
    if (!env || !g_bridge_cls || !g_m_push_audio || len <= 0) return;
    if ((++audio_push_count % 500) == 1)
        __android_log_print(ANDROID_LOG_INFO, "AudioBridge", "audio frame #%ld len=%d ct=%d",
                            audio_push_count, len, ct);
    jbyteArray arr = (*env)->NewByteArray(env, len);
    if (!arr) { if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env); return; }
    (*env)->SetByteArrayRegion(env, arr, 0, len, (const jbyte *) data);
    (*env)->CallStaticVoidMethod(env, g_bridge_cls, g_m_push_audio, arr, len, (jbyte) ct, (jlong) ntp_local);
    (*env)->DeleteLocalRef(env, arr);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

bool gstreamer_init() { return true; }

void audio_renderer_init(logger_t *logger, const char *audiosink, const bool *audio_sync,
                         const bool *video_sync, const char *artp_pipeline) {
    (void) logger; (void) audiosink; (void) audio_sync; (void) video_sync; (void) artp_pipeline;
}

void audio_renderer_start(unsigned char *compression_type) {
    if (compression_type) {
        compression = *compression_type;
        __android_log_print(ANDROID_LOG_INFO, "AudioBridge", "audio_renderer_start ct=%d", compression);
    }
}

void audio_renderer_stop() {}

void audio_renderer_render_buffer(unsigned char *data, int *data_len, unsigned short *seqnum, uint64_t *ntp_time) {
    (void) seqnum;
    uint64_t ntp = ntp_time ? *ntp_time : 0;
    if (compression == 2) {
        /* ALAC (audio-only AirPlay, e.g. Apple Music): no ALAC decoder on Android 9, so decode here to PCM. */
        static unsigned char pcm[352 * 4 * 2];
        int n = alac_wrap_decode(data, *data_len, pcm, sizeof(pcm));
        static int fails = 0;
        if (n > 0) bridge_push_audio_c(pcm, n, 0, ntp);
        else if (fails++ < 3) __android_log_print(ANDROID_LOG_WARN, "AudioBridge", "ALAC decode failed, %d bytes", *data_len);
        return;
    }
    bridge_push_audio_c(data, *data_len, compression, ntp);
}

void audio_renderer_set_volume(double volume) {
    JNIEnv *env = NULL;
    bridge_attach_env(&env);
    if (!env || !g_bridge_cls || !g_m_set_volume) return;
    (*env)->CallStaticVoidMethod(env, g_bridge_cls, g_m_set_volume, (jfloat) volume);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

void audio_renderer_flush() {}
void audio_renderer_destroy() {}
unsigned int audio_renderer_listen(void *loop, int id) { (void) loop; (void) id; return 0; }
