/*
 * JNI bridge between the UxPlay AirPlay core and the Kotlin app.
 *
 * Native side: mDNS advertising (UxPlay's internal responder), the RAOP/AirPlay
 * HTTP server, pairing, FairPlay, stream decryption and ALAC decoding.
 * Kotlin side (ReceiverListener): H.264/H.265 and AAC decoding with MediaCodec,
 * AudioTrack output, UI.
 */
#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <math.h>
#include <stdarg.h>
#include <time.h>

#include "raop.h"
#include "dnssd.h"
#include "logger.h"
#include "alac.h"

#define TAG "AirPlayNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static JavaVM *g_vm;
static pthread_key_t g_env_key;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;       /* start/stop */
static pthread_mutex_t g_count_lock = PTHREAD_MUTEX_INITIALIZER; /* g_connections */

static jobject g_listener;
static jmethodID m_onLog, m_onConnections, m_onVideoFormat, m_onVideoFrame, m_onVideoReset,
        m_onVideoFlush, m_onAudioFormat, m_onAudioCompressed, m_onAudioPcm, m_onAudioFlush,
        m_onVolume, m_onClient, m_onPin, m_onVideoPlay, m_onVideoScrub, m_onVideoRate, m_onVideoStop,
        m_onPlaylistRemove, m_playbackInfo, m_onMetadata, m_onCoverArt;
static int g_debug = 1;           /* release builds log warnings and errors only */
static int g_pin_mode;            /* 0: open, 1: on-screen PIN on first pairing */
static char g_lang[16] = "en";    /* raop_set_lang keeps the pointer */

static raop_t *g_raop;
static dnssd_t *g_dnssd;
static int g_connections;

static alac_file *g_alac;
static unsigned char g_audio_ct;
static short g_pcm[4096 * 2];

/* ---- JNIEnv per native thread ---------------------------------------------------- */

static void detach_thread(void *unused) {
    (void) unused;
    (*g_vm)->DetachCurrentThread(g_vm);
}

static JNIEnv *env_for_thread(void) {
    JNIEnv *env = NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **) &env, JNI_VERSION_1_6) == JNI_OK) {
        return env;
    }
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) {
        return NULL;
    }
    pthread_setspecific(g_env_key, env); /* detach when the thread exits */
    return env;
}

static void check_exception(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    g_vm = vm;
    pthread_key_create(&g_env_key, detach_thread);
    return JNI_VERSION_1_6;
}

/* ---- helpers ------------------------------------------------------------------------ */

static jobject listener(void) {
    return g_listener; /* global ref, valid between start and stop */
}

static void call_void(jmethodID m, ...) {
    jobject l = listener();
    if (!l) return;
    JNIEnv *env = env_for_thread();
    if (!env) return;
    va_list args;
    va_start(args, m);
    (*env)->CallVoidMethodV(env, l, m, args);
    va_end(args);
    check_exception(env);
}

static void send_bytes(jmethodID m, const void *data, int len, jlong pts) {
    jobject l = listener();
    if (!l || len <= 0) return;
    JNIEnv *env = env_for_thread();
    if (!env) return;
    jbyteArray arr = (*env)->NewByteArray(env, len);
    if (!arr) { check_exception(env); return; }
    (*env)->SetByteArrayRegion(env, arr, 0, len, (const jbyte *) data);
    (*env)->CallVoidMethod(env, l, m, arr, pts);
    (*env)->DeleteLocalRef(env, arr);
    check_exception(env);
}

static jlong ntp_to_us(uint64_t ntp_ns) {
    return (jlong) (ntp_ns / 1000);
}

/* UxPlay's "local" times are CLOCK_REALTIME ns; Java's System.nanoTime() is CLOCK_MONOTONIC. */
static jlong realtime_ns_to_monotonic_us(uint64_t realtime_ns) {
    if (!realtime_ns) return 0;
    struct timespec rt, mono;
    clock_gettime(CLOCK_REALTIME, &rt);
    clock_gettime(CLOCK_MONOTONIC, &mono);
    int64_t rt_now = (int64_t) rt.tv_sec * 1000000000LL + rt.tv_nsec;
    int64_t mono_now = (int64_t) mono.tv_sec * 1000000000LL + mono.tv_nsec;
    return (jlong) ((mono_now + ((int64_t) realtime_ns - rt_now)) / 1000);
}

static void send_audio(jmethodID m, const void *data, int len, jlong sender_us, jlong play_at_us) {
    jobject l = listener();
    if (!l || len <= 0) return;
    JNIEnv *env = env_for_thread();
    if (!env) return;
    jbyteArray arr = (*env)->NewByteArray(env, len);
    if (!arr) { check_exception(env); return; }
    (*env)->SetByteArrayRegion(env, arr, 0, len, (const jbyte *) data);
    (*env)->CallVoidMethod(env, l, m, arr, sender_us, play_at_us);
    (*env)->DeleteLocalRef(env, arr);
    check_exception(env);
}

/* ---- ALAC --------------------------------------------------------------------------- */

static void alac_reset(void) {
    if (g_alac) {
        alac_free(g_alac);
        g_alac = NULL;
    }
}

static void alac_setup(int spf) {
    alac_reset();
    /* Parameters from the ALAC magic cookie AirPlay uses: 44100 Hz, 16 bit, stereo. */
    g_alac = alac_create(16, 2);
    if (!g_alac) return;
    g_alac->setinfo_max_samples_per_frame = spf > 0 ? spf : 352;
    g_alac->setinfo_7a = 0;
    g_alac->setinfo_sample_size = 16;
    g_alac->setinfo_rice_historymult = 40;
    g_alac->setinfo_rice_initialhistory = 10;
    g_alac->setinfo_rice_kmodifier = 14;
    g_alac->setinfo_7f = 2;
    g_alac->setinfo_80 = 255;
    g_alac->setinfo_82 = 0;
    g_alac->setinfo_86 = 0;
    g_alac->setinfo_8a_rate = 44100;
    alac_allocate_buffers(g_alac);
}

/* ---- raop callbacks ----------------------------------------------------------------- */

static void cb_conn_init(void *cls) {
    (void) cls;
    pthread_mutex_lock(&g_count_lock);
    int n = ++g_connections;
    pthread_mutex_unlock(&g_count_lock);
    call_void(m_onConnections, (jint) n);
}

static void cb_conn_destroy(void *cls) {
    (void) cls;
    pthread_mutex_lock(&g_count_lock);
    if (g_connections > 0) g_connections--;
    int n = g_connections;
    pthread_mutex_unlock(&g_count_lock);
    call_void(m_onConnections, (jint) n);
}

static void cb_conn_reset(void *cls, int reason) {
    (void) cls;
    LOGI("conn_reset reason=%d", reason);
    call_void(m_onVideoReset, (jint) -1);
}

static void cb_conn_feedback(void *cls) { (void) cls; }

static void cb_video_reset(void *cls, reset_type_t type) {
    (void) cls;
    LOGI("video_reset type=%d", (int) type);
    call_void(m_onVideoReset, (jint) type);
}

static int cb_video_set_codec_and_size(void *cls, video_codec_t codec, unsigned short ws, unsigned short hs,
                                       unsigned short xo, unsigned short yo, unsigned short w, unsigned short h) {
    (void) cls; (void) xo; (void) yo;
    LOGI("video codec=%d source=%ux%u visible=%ux%u", (int) codec, ws, hs, w, h);
    call_void(m_onVideoFormat, (jboolean) (codec == VIDEO_CODEC_H265), (jint) (w ? w : ws), (jint) (h ? h : hs));
    return 0;
}

static void cb_video_process(void *cls, raop_ntp_t *ntp, video_decode_struct *data) {
    (void) cls; (void) ntp;
    send_bytes(m_onVideoFrame, data->data, data->data_len, ntp_to_us(data->ntp_time_remote));
}

static void cb_video_flush(void *cls) { (void) cls; call_void(m_onVideoFlush); }
static void cb_video_pause(void *cls) { (void) cls; }
static void cb_video_resume(void *cls) { (void) cls; }

static void cb_audio_get_format(void *cls, unsigned char *ct, unsigned short *spf, bool *using_screen,
                                bool *is_media, uint64_t *format) {
    (void) cls;
    LOGI("audio ct=%d spf=%d screen=%d media=%d format=0x%llx", *ct, *spf, *using_screen, *is_media,
         (unsigned long long) *format);
    g_audio_ct = *ct;
    if (*ct == 2) {
        alac_setup(*spf);
    } else {
        alac_reset();
    }
    call_void(m_onAudioFormat, (jint) *ct, (jint) *spf);
}

static void cb_audio_process(void *cls, raop_ntp_t *ntp, audio_decode_struct *data) {
    (void) cls; (void) ntp;
    if (data->data_len <= 0) return;
    jlong pts = ntp_to_us(data->ntp_time_remote);
    /* When the sender wants this sample out of the speaker, from AirPlay's clock sync. */
    jlong play_at = realtime_ns_to_monotonic_us(data->ntp_time_local);
    switch (data->ct) {
    case 2: /* ALAC: decode here, hand PCM to the app */
        if (!g_alac || data->data[0] != 0x20) return;
        {
            int out = sizeof(g_pcm);
            alac_decode_frame(g_alac, data->data, g_pcm, &out);
            if (out > 0) send_audio(m_onAudioPcm, g_pcm, out, pts, play_at);
        }
        break;
    case 4: /* AAC-LC */
    case 8: /* AAC-ELD */
        send_audio(m_onAudioCompressed, data->data, data->data_len, pts, play_at);
        break;
    default: /* PCM */
        send_audio(m_onAudioPcm, data->data, data->data_len, pts, play_at);
        break;
    }
}

static void cb_audio_flush(void *cls) { (void) cls; call_void(m_onAudioFlush); }

static void cb_audio_set_volume(void *cls, float db) {
    (void) cls;
    float gain;
    if (db <= -144.0f) gain = 0.0f;              /* mute */
    else if (db < -30.0f) gain = 0.0f;
    else if (db > 0.0f) gain = 1.0f;
    else gain = powf(10.0f, db / 20.0f);
    call_void(m_onVolume, (jfloat) gain);
}

static double cb_audio_set_client_volume(void *cls) { (void) cls; return 0.0; }
static void send_array(jmethodID m, const void *data, int len) {
    jobject l = listener();
    if (!l) return;
    JNIEnv *env = env_for_thread();
    if (!env) return;
    jbyteArray arr = (*env)->NewByteArray(env, len > 0 ? len : 0);
    if (!arr) { check_exception(env); return; }
    if (len > 0) (*env)->SetByteArrayRegion(env, arr, 0, len, (const jbyte *) data);
    (*env)->CallVoidMethod(env, l, m, arr);
    (*env)->DeleteLocalRef(env, arr);
    check_exception(env);
}

/* DMAP "now playing" listing; parsed in Kotlin. */
static void cb_audio_set_metadata(void *cls, const void *b, int l) { (void) cls; send_array(m_onMetadata, b, l); }
static void cb_audio_set_coverart(void *cls, const void *b, int l) { (void) cls; send_array(m_onCoverArt, b, l); }
static void cb_audio_stop_coverart(void *cls) { (void) cls; send_array(m_onCoverArt, NULL, 0); }
static void cb_audio_remote_control_id(void *cls, const char *a, const char *b) { (void) cls; (void) a; (void) b; }
static void cb_audio_set_progress(void *cls, uint32_t *s, uint32_t *c, uint32_t *e) { (void) cls; (void) s; (void) c; (void) e; }
static void cb_mirror_video_running(void *cls, bool running) { (void) cls; (void) running; }
static void cb_export_dacp(void *cls, const char *a, const char *b) { (void) cls; (void) a; (void) b; }
static void cb_display_pin(void *cls, char *pin) {
    (void) cls;
    jobject l = listener();
    if (!l) return;
    JNIEnv *env = env_for_thread();
    if (!env) return;
    jstring jp = (*env)->NewStringUTF(env, pin ? pin : "");
    (*env)->CallVoidMethod(env, l, m_onPin, jp);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jp);
}
static void cb_register_client(void *cls, const char *d, const char *pk, const char *n) { (void) cls; (void) d; (void) pk; (void) n; }
static bool cb_check_register(void *cls, const char *pk) { (void) cls; (void) pk; return true; }
static const char *cb_passwd(void *cls, int *len) {
    (void) cls;
    *len = g_pin_mode ? -2 /* PIN instead of a password */ : 0 /* no authentication */;
    return NULL;
}

/* ---- AirPlay video casting (HLS): played by the app's ExoPlayer ------------------- */

static void cb_on_video_play(void *cls, const char *location, const float start) {
    (void) cls;
    jobject l = listener();
    if (!l) return;
    JNIEnv *env = env_for_thread();
    if (!env) return;
    jstring jl = (*env)->NewStringUTF(env, location ? location : "");
    (*env)->CallVoidMethod(env, l, m_onVideoPlay, jl, (jfloat) start);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jl);
}

static void cb_on_video_scrub(void *cls, const float position) { (void) cls; call_void(m_onVideoScrub, (jfloat) position); }
static void cb_on_video_rate(void *cls, const float rate) { (void) cls; call_void(m_onVideoRate, (jfloat) rate); }
static void cb_on_video_stop(void *cls) { (void) cls; call_void(m_onVideoStop); }

static float cb_on_video_playlist_remove(void *cls) {
    (void) cls;
    jobject l = listener();
    JNIEnv *env = l ? env_for_thread() : NULL;
    if (!env) return 0.0f;
    jfloat pos = (*env)->CallFloatMethod(env, l, m_onPlaylistRemove);
    check_exception(env);
    return (float) pos;
}

/* Kotlin returns [duration, position, seekStart, seekDuration, rate, bufferEmpty, bufferFull],
   or null when nothing is known yet. duration < 0 means playback has finished. */
static void cb_on_video_acquire_playback_info(void *cls, playback_info_t *info) {
    (void) cls;
    info->position = -1.0;
    info->duration = 0.0;
    info->seek_start = 0.0;
    info->seek_duration = 0.0;
    info->rate = 0.0f;
    info->playback_buffer_empty = false;
    info->playback_buffer_full = true;
    info->ready_to_play = true;
    info->playback_likely_to_keep_up = true;
    jobject l = listener();
    JNIEnv *env = l ? env_for_thread() : NULL;
    if (!env) return;
    jdoubleArray arr = (jdoubleArray) (*env)->CallObjectMethod(env, l, m_playbackInfo);
    check_exception(env);
    if (!arr) return;
    jdouble v[7] = {0};
    if ((*env)->GetArrayLength(env, arr) >= 7) {
        (*env)->GetDoubleArrayRegion(env, arr, 0, 7, v);
        if (v[0] < 0) {
            info->duration = -1.0;
            info->position = -1.0;
        } else {
            info->duration = v[0];
            info->position = v[1];
            info->seek_start = v[2];
            info->seek_duration = v[3];
            info->rate = (float) v[4];
            info->playback_buffer_empty = v[5] != 0;
            info->playback_buffer_full = v[6] != 0;
        }
    }
    (*env)->DeleteLocalRef(env, arr);
}
static void cb_get_custom_profile(void *cls, const char **p) { (void) cls; *p = NULL; }

static void cb_report_client_request(void *cls, char *deviceid, char *model, char *name, bool *admit) {
    (void) cls;
    *admit = true;
    jobject l = listener();
    if (!l) return;
    JNIEnv *env = env_for_thread();
    if (!env) return;
    jstring jn = (*env)->NewStringUTF(env, name ? name : "");
    jstring jm = (*env)->NewStringUTF(env, model ? model : "");
    jstring jd = (*env)->NewStringUTF(env, deviceid ? deviceid : "");
    (*env)->CallVoidMethod(env, l, m_onClient, jn, jm, jd);
    check_exception(env);
    (*env)->DeleteLocalRef(env, jn);
    (*env)->DeleteLocalRef(env, jm);
    (*env)->DeleteLocalRef(env, jd);
}

static void cb_log(void *cls, int level, const char *msg) {
    (void) cls;
    int prio = level <= LOGGER_ERR ? ANDROID_LOG_ERROR
             : level <= LOGGER_WARNING ? ANDROID_LOG_WARN
             : level <= LOGGER_INFO ? ANDROID_LOG_INFO : ANDROID_LOG_DEBUG;
    __android_log_print(prio, "UxPlay", "%s", msg);
}

/* ---- lifecycle ---------------------------------------------------------------------- */

static void stop_locked(JNIEnv *env) {
    if (g_dnssd) {
        dnssd_unregister_raop(g_dnssd);
        dnssd_unregister_airplay(g_dnssd);
    }
    if (g_raop) {
        raop_destroy(g_raop);
        g_raop = NULL;
    }
    if (g_dnssd) {
        dnssd_destroy(g_dnssd);
        g_dnssd = NULL;
    }
    alac_reset();
    g_connections = 0;
    if (g_listener) {
        (*env)->DeleteGlobalRef(env, g_listener);
        g_listener = NULL;
    }
}

static int bind_listener(JNIEnv *env, jobject l) {
    jclass c = (*env)->GetObjectClass(env, l);
#define M(var, name, sig) var = (*env)->GetMethodID(env, c, name, sig); if (!var) return -1;
    M(m_onLog, "onLog", "(ILjava/lang/String;)V")
    M(m_onConnections, "onConnections", "(I)V")
    M(m_onVideoFormat, "onVideoFormat", "(ZII)V")
    M(m_onVideoFrame, "onVideoFrame", "([BJ)V")
    M(m_onVideoReset, "onVideoReset", "(I)V")
    M(m_onVideoFlush, "onVideoFlush", "()V")
    M(m_onAudioFormat, "onAudioFormat", "(II)V")
    M(m_onAudioCompressed, "onAudioCompressed", "([BJJ)V")
    M(m_onAudioPcm, "onAudioPcm", "([BJJ)V")
    M(m_onAudioFlush, "onAudioFlush", "()V")
    M(m_onVolume, "onVolume", "(F)V")
    M(m_onClient, "onClient", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V")
    M(m_onPin, "onPin", "(Ljava/lang/String;)V")
    M(m_onVideoPlay, "onVideoPlay", "(Ljava/lang/String;F)V")
    M(m_onVideoScrub, "onVideoScrub", "(F)V")
    M(m_onVideoRate, "onVideoRate", "(F)V")
    M(m_onVideoStop, "onVideoStop", "()V")
    M(m_onPlaylistRemove, "onPlaylistRemove", "()F")
    M(m_playbackInfo, "playbackInfo", "()[D")
    M(m_onMetadata, "onMetadata", "([B)V")
    M(m_onCoverArt, "onCoverArt", "([B)V")
#undef M
    g_listener = (*env)->NewGlobalRef(env, l);
    return 0;
}

static void set_features(dnssd_t *d, int h265, int hls, int pin) {
    /* Same feature set UxPlay advertises by default (mirroring + audio, no HLS). */
    static const int on[] = {1, 2, 5, 6, 7, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 25, 28, 30};
    static const int off[] = {0, 3, 4, 8, 23, 24, 26, 27, 29, 31};
    for (size_t i = 0; i < sizeof(on) / sizeof(on[0]); i++) dnssd_set_airplay_features(d, on[i], 1);
    for (size_t i = 0; i < sizeof(off) / sizeof(off[0]); i++) dnssd_set_airplay_features(d, off[i], 0);
    dnssd_set_airplay_features(d, 42, h265 ? 1 : 0);
    /* video casting (HLS): AirPlay video + HTTP live streaming */
    dnssd_set_airplay_features(d, 0, hls ? 1 : 0);
    dnssd_set_airplay_features(d, 4, hls ? 1 : 0);
    /* bit 27: legacy pairing, which the on-screen PIN needs */
    dnssd_set_airplay_features(d, 27, pin ? 1 : 0);
}

JNIEXPORT jint JNICALL
Java_com_targettriangle_airplaytv_NativeReceiver_nativeStart(JNIEnv *env, jclass clazz, jstring jname,
        jstring jdevice_id, jbyteArray jhw, jstring jkeyfile, jint width, jint height, jint fps,
        jboolean h265, jint pin_mode, jboolean hls, jstring jlang, jobject jlistener) {
    (void) clazz;
    pthread_mutex_lock(&g_lock);
    stop_locked(env);
    if (bind_listener(env, jlistener)) {
        pthread_mutex_unlock(&g_lock);
        return -1;
    }

    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    const char *device_id = (*env)->GetStringUTFChars(env, jdevice_id, NULL);
    const char *keyfile = (*env)->GetStringUTFChars(env, jkeyfile, NULL);
    const char *lang = (*env)->GetStringUTFChars(env, jlang, NULL);
    snprintf(g_lang, sizeof(g_lang), "%s", lang && *lang ? lang : "en");
    (*env)->ReleaseStringUTFChars(env, jlang, lang);
    g_pin_mode = pin_mode;
    jsize hw_len = (*env)->GetArrayLength(env, jhw);
    jbyte *hw = (*env)->GetByteArrayElements(env, jhw, NULL);

    int rc = 0, err = 0;
    unsigned short port = 0;

    g_dnssd = dnssd_init(name, (int) strlen(name), (const char *) hw, hw_len, (unsigned char) (pin_mode ? 1 : 0), &err);
    if (err || !g_dnssd) { LOGE("dnssd_init failed: %d", err); rc = -2; goto done; }
    set_features(g_dnssd, h265, hls, pin_mode);

    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.audio_process = cb_audio_process;
    cbs.video_process = cb_video_process;
    cbs.video_pause = cb_video_pause;
    cbs.video_resume = cb_video_resume;
    cbs.conn_feedback = cb_conn_feedback;
    cbs.conn_reset = cb_conn_reset;
    cbs.video_reset = cb_video_reset;
    cbs.video_set_codec_and_size = cb_video_set_codec_and_size;
    cbs.conn_init = cb_conn_init;
    cbs.conn_destroy = cb_conn_destroy;
    cbs.audio_flush = cb_audio_flush;
    cbs.video_flush = cb_video_flush;
    cbs.audio_set_client_volume = cb_audio_set_client_volume;
    cbs.audio_set_volume = cb_audio_set_volume;
    cbs.audio_set_metadata = cb_audio_set_metadata;
    cbs.audio_set_coverart = cb_audio_set_coverart;
    cbs.audio_stop_coverart_rendering = cb_audio_stop_coverart;
    cbs.audio_remote_control_id = cb_audio_remote_control_id;
    cbs.audio_set_progress = cb_audio_set_progress;
    cbs.audio_get_format = cb_audio_get_format;
    cbs.mirror_video_running = cb_mirror_video_running;
    cbs.report_client_request = cb_report_client_request;
    cbs.display_pin = cb_display_pin;
    cbs.register_client = cb_register_client;
    cbs.check_register = cb_check_register;
    cbs.passwd = cb_passwd;
    cbs.export_dacp = cb_export_dacp;
    cbs.get_custom_profile = cb_get_custom_profile;
    cbs.on_video_play = cb_on_video_play;
    cbs.on_video_scrub = cb_on_video_scrub;
    cbs.on_video_rate = cb_on_video_rate;
    cbs.on_video_stop = cb_on_video_stop;
    cbs.on_video_playlist_remove = cb_on_video_playlist_remove;
    cbs.on_video_acquire_playback_info = cb_on_video_acquire_playback_info;

    g_raop = raop_init(&cbs);
    if (!g_raop) { LOGE("raop_init failed"); rc = -3; goto done; }
    raop_set_log_callback(g_raop, cb_log, NULL);
    raop_set_log_level(g_raop, g_debug ? LOGGER_INFO : LOGGER_WARNING);
    if (raop_init2(g_raop, 1 /* nohold: a new client takes over */, device_id, keyfile)) {
        LOGE("raop_init2 failed");
        free(g_raop);
        g_raop = NULL;
        rc = -4;
        goto done;
    }
    raop_set_plist(g_raop, "width", width);
    raop_set_plist(g_raop, "height", height);
    raop_set_plist(g_raop, "refreshRate", 60);
    raop_set_plist(g_raop, "maxFPS", fps);
    if (hls) raop_set_plist(g_raop, "hls", 1);
    /* pin_mode 1: a random PIN is shown for each new device; it pairs once and is remembered */

    unsigned short tcp[2] = {0, 0}, udp[3] = {0, 0, 0};
    raop_set_tcp_ports(g_raop, tcp);
    raop_set_udp_ports(g_raop, udp);
    port = raop_get_port(g_raop);
    if (raop_start_httpd(g_raop, &port) < 0) { LOGE("raop_start_httpd failed"); rc = -5; goto done; }
    raop_set_port(g_raop, port);
    raop_set_dnssd(g_raop, g_dnssd);
    if (hls) raop_set_lang(g_raop, g_lang, g_lang, g_lang);

    if ((err = dnssd_register_raop(g_dnssd, port))) { LOGE("register raop failed: %d", err); rc = -6; goto done; }
    if ((err = dnssd_register_airplay(g_dnssd, port))) { LOGE("register airplay failed: %d", err); rc = -7; goto done; }
    LOGI("AirPlay receiver \"%s\" listening on port %u", name, port);

done:
    (*env)->ReleaseByteArrayElements(env, jhw, hw, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, jname, name);
    (*env)->ReleaseStringUTFChars(env, jdevice_id, device_id);
    (*env)->ReleaseStringUTFChars(env, jkeyfile, keyfile);
    if (rc) stop_locked(env);
    pthread_mutex_unlock(&g_lock);
    return rc ? rc : (jint) port;
}

JNIEXPORT void JNICALL
Java_com_targettriangle_airplaytv_NativeReceiver_nativeStop(JNIEnv *env, jclass clazz) {
    (void) clazz;
    pthread_mutex_lock(&g_lock);
    stop_locked(env);
    pthread_mutex_unlock(&g_lock);
}

/* Drop every connected sender (Back on the remote). */
JNIEXPORT void JNICALL
Java_com_targettriangle_airplaytv_NativeReceiver_nativeDisconnect(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    pthread_mutex_lock(&g_lock);
    if (g_raop) {
        raop_remove_hls_connections(g_raop);
        raop_remove_known_connections(g_raop);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_com_targettriangle_airplaytv_NativeReceiver_nativeSetDebug(JNIEnv *env, jclass clazz, jboolean debug) {
    (void) env; (void) clazz;
    g_debug = debug ? 1 : 0;
}
