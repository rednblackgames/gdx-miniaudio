package games.rednblack.miniaudio;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.utils.Disposable;
import com.badlogic.gdx.utils.LongMap;
import com.badlogic.gdx.utils.Null;
import com.badlogic.gdx.utils.ObjectIntMap;
import com.badlogic.gdx.utils.ObjectMap;
import com.badlogic.gdx.jnigen.loader.SharedLibraryLoader;
import games.rednblack.miniaudio.config.MAContextConfiguration;
import games.rednblack.miniaudio.config.MAEngineConfiguration;
import games.rednblack.miniaudio.config.MASoundConfiguration;
import games.rednblack.miniaudio.mix.MAVisualizerNode;

import java.io.File;
import java.net.URI;
import java.net.URL;

/**
 * Main Audio Engine interface that handle calls with native library.
 *
 * @author fgnm
 */
public class MiniAudio implements Disposable {
    public static final String TAG = "GdxMiniAudio";

    static {
        new SharedLibraryLoader().load("gdx-miniaudio");
    }

    public static final int MA_ENGINE_MAX_LISTENERS = 4;
    public static final String MA_ANDROID_STORAGE_EXTERNAL_PREFIX = "external:";
    public static final String MA_JAR_VFS_PREFIX = "jar:";

    // Desktop classpath resolution, guarded by resolvedPaths lock
    private final ObjectMap<String, String> resolvedPaths = new ObjectMap<>();
    private final ObjectIntMap<String> registeredJars = new ObjectIntMap<>();

    /*JNI
        #define MA_AAUDIO_MIN_ANDROID_SDK_VERSION 31
        #define MINIAUDIO_IMPLEMENTATION
        #include "miniaudio.h"

        #include "ma_reverb_node.c"
        #include "ma_channel_separator_node.c"
        #include "ma_channel_combiner_node.c"
        #include "ma_ltrim_node.c"
        #include "ma_encoder_node.c"
        #include "ma_chorus_node.c"
        #include "ma_flanger_node.c"
        #include "ma_phaser_node.c"
        #include "ma_compressor_node.c"
        #include "ma_limiter_node.c"
        #include "ma_visualizer_node.c"

        #include "miniaudio_libopus.c"
        #include "miniaudio_libvorbis.c"

        #include <stdio.h>
        #include <queue.h>

        #if defined(MA_EMSCRIPTEN)
        #include <emscripten.h>
        #endif

        #ifdef MA_ANDROID
        #include <android/asset_manager_jni.h>
        #include <android/log.h>
        #include "miniaudio_android_assets.h"
        ma_android_vfs* androidVFS;
        static jobject assetManagerGlobalRef;
        #endif

        #if !defined(MA_ANDROID) && !defined(MA_APPLE_MOBILE) && !defined(MA_EMSCRIPTEN)
        #define MA_JAR_VFS_ENABLED
        #include "miniaudio_jar_vfs.h"
        ma_jar_vfs* jarVFS;
        #endif
        ma_resource_manager resourceManager;
        // True between a successful resource manager init and the engine dispose
        ma_bool32 resourceManagerInitialized = MA_FALSE;

        #ifndef MA_ANDROID_LOG_TAG
        #define MA_ANDROID_LOG_TAG  "miniaudio"
        #endif

        ma_context context;
        ma_device_config deviceConfig;
        ma_engine_config engineConfig;
        ma_device device;
        ma_engine engine;
        ma_log maLog;
        ma_log_callback pLogCallback;
        ma_audio_buffer_ref inputBufferData;

        #if !defined(MA_EMSCRIPTEN)
            // NewStringUTF expects Modified UTF-8: standard UTF-8 4-byte sequences (e.g. emoji in device names)
            // or truncated sequences make some VMs (RoboVM) throw NegativeArraySizeException.
            // Decode standard UTF-8 to UTF-16 manually, replacing invalid sequences with U+FFFD.
            static jstring newJavaStringFromUTF8(JNIEnv* env, const char* utf8) {
                if (utf8 == NULL) return NULL;

                const unsigned char* p = (const unsigned char*) utf8;
                size_t byteCount = strlen(utf8);
                // UTF-16 length never exceeds the UTF-8 byte count, +1 avoids a zero-sized allocation
                jchar* chars = (jchar*) ma_malloc((byteCount + 1) * sizeof(jchar), NULL);
                if (chars == NULL) return NULL;

                jsize length = 0;
                size_t i = 0;
                while (i < byteCount) {
                    unsigned char c = p[i];
                    ma_uint32 codePoint;
                    size_t extraBytes;
                    if (c < 0x80) {
                        codePoint = c;
                        extraBytes = 0;
                    } else if ((c & 0xE0) == 0xC0) {
                        codePoint = c & 0x1F;
                        extraBytes = 1;
                    } else if ((c & 0xF0) == 0xE0) {
                        codePoint = c & 0x0F;
                        extraBytes = 2;
                    } else if ((c & 0xF8) == 0xF0) {
                        codePoint = c & 0x07;
                        extraBytes = 3;
                    } else {
                        chars[length++] = 0xFFFD;
                        i++;
                        continue;
                    }

                    size_t j = 1;
                    for (; j <= extraBytes; j++) {
                        if (i + j >= byteCount || (p[i + j] & 0xC0) != 0x80) break;
                        codePoint = (codePoint << 6) | (p[i + j] & 0x3F);
                    }
                    if (j <= extraBytes) {
                        // Truncated sequence, resume from the first byte that is not a continuation
                        chars[length++] = 0xFFFD;
                        i += j;
                        continue;
                    }
                    i += extraBytes + 1;

                    // Overlong encodings are invalid, except C0 80 (Modified UTF-8 NUL). Encoded surrogates are
                    // passed through so Modified UTF-8 surrogate pairs (from GetStringUTFChars) still decode correctly.
                    if ((extraBytes == 1 && codePoint < 0x80 && codePoint != 0) || (extraBytes == 2 && codePoint < 0x800) ||
                        (extraBytes == 3 && codePoint < 0x10000) || codePoint > 0x10FFFF) {
                        chars[length++] = 0xFFFD;
                    } else if (codePoint >= 0x10000) {
                        codePoint -= 0x10000;
                        chars[length++] = (jchar) (0xD800 + (codePoint >> 10));
                        chars[length++] = (jchar) (0xDC00 + (codePoint & 0x3FF));
                    } else {
                        chars[length++] = (jchar) codePoint;
                    }
                }

                jstring result = env->NewString(chars, length);
                ma_free(chars, NULL);
                return result;
            }
        #endif

        #ifdef MA_APPLE_MOBILE
            #include <string>
            std::string getBundlePath(const char* fileName) {
                NSString* fileNameString = [NSString stringWithUTF8String: fileName];
                NSString* filePath = [[NSBundle mainBundle] pathForResource:fileNameString ofType:nil];
                if (filePath != nil) {
                    return [filePath UTF8String];
                } else {
                    return "";
                }
            }
        #endif

        #ifdef MA_WIN32
            MA_API ma_result ma_engine_play_sound_ex_w(ma_engine* pEngine, const wchar_t* pFilePath, ma_node* pNode, ma_uint32 nodeInputBusIndex)
            {
                ma_result result = MA_SUCCESS;
                ma_sound_inlined* pSound = NULL;
                ma_sound_inlined* pNextSound = NULL;

                if (pEngine == NULL || pFilePath == NULL) {
                    return MA_INVALID_ARGS;
                }

                if (pNode == NULL) {
                    pNode = ma_node_graph_get_endpoint(&pEngine->nodeGraph);
                    nodeInputBusIndex = 0;
                }

                ma_spinlock_lock(&pEngine->inlinedSoundLock);
                {
                    ma_uint32 soundFlags = 0;

                    for (pNextSound = pEngine->pInlinedSoundHead; pNextSound != NULL; pNextSound = pNextSound->pNext) {
                        if (ma_sound_at_end(&pNextSound->sound)) {
                            pSound = pNextSound;
                            ma_atomic_fetch_sub_32(&pEngine->inlinedSoundCount, 1);
                            break;
                        }
                    }

                    if (pSound != NULL) {
                        if (pEngine->pInlinedSoundHead == pSound) {
                            pEngine->pInlinedSoundHead =  pSound->pNext;
                        }

                        if (pSound->pPrev != NULL) {
                            pSound->pPrev->pNext = pSound->pNext;
                        }
                        if (pSound->pNext != NULL) {
                            pSound->pNext->pPrev = pSound->pPrev;
                        }

                        ma_sound_uninit(&pNextSound->sound);
                    } else {
                        pSound = (ma_sound_inlined*)ma_malloc(sizeof(*pSound), &pEngine->allocationCallbacks);
                    }

                    if (pSound != NULL) {
                        soundFlags |= MA_SOUND_FLAG_ASYNC;
                        soundFlags |= MA_SOUND_FLAG_NO_DEFAULT_ATTACHMENT;
                        soundFlags |= MA_SOUND_FLAG_NO_PITCH;
                        soundFlags |= MA_SOUND_FLAG_NO_SPATIALIZATION;

                        result = ma_sound_init_from_file_w(pEngine, pFilePath, soundFlags, NULL, NULL, &pSound->sound);
                        if (result == MA_SUCCESS) {
                            result = ma_node_attach_output_bus(pSound, 0, pNode, nodeInputBusIndex);
                            if (result == MA_SUCCESS) {

                                pSound->pNext = pEngine->pInlinedSoundHead;
                                pSound->pPrev = NULL;

                                pEngine->pInlinedSoundHead = pSound;
                                if (pSound->pNext != NULL) {
                                    pSound->pNext->pPrev = pSound;
                                }
                            } else {
                                ma_free(pSound, &pEngine->allocationCallbacks);
                            }
                        } else {
                            ma_free(pSound, &pEngine->allocationCallbacks);
                        }
                    } else {
                        result = MA_OUT_OF_MEMORY;
                    }
                }
                ma_spinlock_unlock(&pEngine->inlinedSoundLock);

                if (result != MA_SUCCESS) {
                    return result;
                }

                result = ma_sound_start(&pSound->sound);
                if (result != MA_SUCCESS) {
                    ma_atomic_exchange_32(&pSound->sound.atEnd, MA_TRUE);
                    return result;
                }

                ma_atomic_fetch_add_32(&pEngine->inlinedSoundCount, 1);
                return result;
            }

            MA_API ma_result ma_engine_play_sound_w(ma_engine* pEngine, const wchar_t* pFilePath, ma_sound_group* pGroup)
            {
                return ma_engine_play_sound_ex_w(pEngine, pFilePath, pGroup, 0);
            }
        #endif

        void data_callback(ma_device* pDevice, void* pOutput, const void* pInput, ma_uint32 frameCount) {
            ma_audio_buffer_ref_set_data(&inputBufferData, pInput, frameCount);
            ma_engine_read_pcm_frames(&engine, pOutput, frameCount, NULL);
        }

        static LockFreeQueue* lock_free_queue;

        #if !defined(MA_EMSCRIPTEN)
        static JavaVM* jvm = 0;
        static jobject jMiniAudio;
        static jmethodID jon_native_sound_end;
        static jmethodID jon_native_log;
        static jmethodID jon_native_notification;
        static jmethodID jon_native_visualizer;
        static jfloatArray jVisualizerBuffer = NULL;
        static ma_uint32 jVisualizerBufferSize = 0;
        static ma_thread* callback_thread;
        static int running_callback_thread = 1;

        // Helper macro for platform-specific thread attachment
        #ifdef MA_ANDROID
        #define THREAD_ATTACH_MACRO jvm->AttachCurrentThread(&env, NULL);
        #else
        #define THREAD_ATTACH_MACRO jvm->AttachCurrentThread((void**)&env, NULL);
        #endif

        // Attaches a valid JNIEnv instance for the current thread.
        #define ATTACH_ENV()                                                     \
            bool _hadToAttach = false;                                           \
            JNIEnv* env;                                                         \
            if (jvm->GetEnv((void**)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {   \
                THREAD_ATTACH_MACRO                                              \
                _hadToAttach = true;                                             \
            }

        // Detaches JNIEnv instance.
        #define DETACH_ENV()                \
            if (_hadToAttach) {             \
                jvm->DetachCurrentThread(); \
            }
        #endif // !MA_EMSCRIPTEN

        #if defined(MA_EMSCRIPTEN)
        // EM_JS dispatch functions — call JavaScript callbacks registered on Module._maCallbacks.
        // All wrapped in try-catch so a crash in one callback (e.g. during init) doesn't
        // kill the requestAnimationFrame loop permanently.
        EM_JS(void, em_dispatch_sound_end, (intptr_t soundAddr), {
            try {
                if (Module._maCallbacks && Module._maCallbacks.onSoundEnd)
                    Module._maCallbacks.onSoundEnd(soundAddr);
            } catch(e) { if (Module._maDebug) console.warn("ma: onSoundEnd error:", e); }
        });

        EM_JS(void, em_dispatch_log, (int level, const char* message), {
            try {
                if (Module._maCallbacks && Module._maCallbacks.onLog)
                    Module._maCallbacks.onLog(level, UTF8ToString(message));
            } catch(e) { if (Module._maDebug) console.warn("ma: onLog error:", e); }
        });

        EM_JS(void, em_dispatch_notification, (int type), {
            try {
                if (Module._maCallbacks && Module._maCallbacks.onNotification)
                    Module._maCallbacks.onNotification(type);
            } catch(e) { if (Module._maDebug) console.warn("ma: onNotification error:", e); }
        });

        EM_JS(void, em_dispatch_visualizer, (intptr_t nodeAddr, float* pcmData, int totalSamples, int channels), {
            try {
                if (Module._maCallbacks && Module._maCallbacks.onVisualizer) {
                    var floatView = Module.HEAPF32.subarray(pcmData >> 2, (pcmData >> 2) + totalSamples);
                    Module._maCallbacks.onVisualizer(nodeAddr, floatView, totalSamples, channels);
                }
            } catch(e) { if (Module._maDebug) console.warn("ma: onVisualizer error:", e); }
        });

        static int em_auto_dispatch_active = 0;

        EM_JS(int, em_has_callbacks, (), {
            return Module._maCallbacks ? 1 : 0;
        });

        extern "C" EMSCRIPTEN_KEEPALIVE void ma_em_process_events() {
            // Don't consume events if no JS callbacks are registered.
            // This preserves them for pollEvents() to handle.
            if (!em_has_callbacks()) return;

            Event* event;
            while (dequeue(lock_free_queue, &event) == 0) {
                switch (event->type) {
                    case 0:
                        em_dispatch_sound_end((intptr_t)event->sound);
                        break;
                    case 1:
                        em_dispatch_log(event->level, event->message);
                        break;
                    case 2:
                        em_dispatch_notification(event->notificationType);
                        break;
                    case 3: {
                        ma_uint32 total = event->frameCount * event->channels;
                        em_dispatch_visualizer((intptr_t)event->nodeAddress,
                            event->pcmData, total, event->channels);
                        break;
                    }
                }
                ma_free(event, NULL);
            }
        }

        EM_JS(void, em_start_auto_dispatch, (), {
            if (Module._maAutoDispatchId) return;
            function loop() {
                try { Module._ma_em_process_events(); } catch(e) { console.error("ma: process error:", e); }
                Module._maAutoDispatchId = requestAnimationFrame(loop);
            }
            Module._maAutoDispatchId = requestAnimationFrame(loop);
        });

        EM_JS(void, em_stop_auto_dispatch, (), {
            if (Module._maAutoDispatchId) {
                cancelAnimationFrame(Module._maAutoDispatchId);
                Module._maAutoDispatchId = 0;
            }
        });
        #endif // MA_EMSCRIPTEN

        void sound_end_callback(void* pUserData, ma_sound* pSound) {
            Event* event = (Event*) ma_malloc(sizeof(Event), NULL);
            event->type = 0;
            event->sound = pSound;
            #if defined(MA_EMSCRIPTEN)
            if (enqueue(lock_free_queue, event) == -1) {
                ma_free(event, NULL);
            }
            #else
            while (enqueue(lock_free_queue, event) == -1) {
                ma_sleep(10);
            }
            #endif
        }

        void ma_log_callback_jni(void* pUserData, ma_uint32 level, const char* pMessage) {
            if (pMessage == NULL || lock_free_queue == NULL) {
                return;
            }

            size_t len = strlen(pMessage);
            size_t new_len = len;
            if (len > 0 && pMessage[len - 1] == '\n') {
                new_len = len - 1;
            }

            // Event and message in one block, ma_free(event) frees both
            Event* event = (Event*) ma_malloc(sizeof(Event) + new_len + 1, NULL);
            if (event == NULL) {
                return;
            }

            event->message = (char*) (event + 1);
            memcpy(event->message, pMessage, new_len);
            event->message[new_len] = '\0';
            event->type = 1;
            event->level = level;

            #if defined(MA_EMSCRIPTEN)
            if (enqueue(lock_free_queue, event) == -1) {
                ma_free(event, NULL);
            }
            #else
            while (enqueue(lock_free_queue, event) == -1) {
                ma_sleep(10);
            }
            #endif
        }

        void notification_callback_jni(const ma_device_notification* pNotification) {
            Event* event = (Event*) ma_malloc(sizeof(Event), NULL);
            event->type = 2;
            event->notificationType = pNotification->type;
            #if defined(MA_EMSCRIPTEN)
            if (enqueue(lock_free_queue, event) == -1) {
                ma_free(event, NULL);
            }
            #else
            while (enqueue(lock_free_queue, event) == -1) {
                ma_sleep(10);
            }
            #endif
        }

        void visualizer_pcm_callback_jni(const float* pFrames, ma_uint32 frameCount,
                                          ma_uint32 channels, void* pUserData) {
            ma_uint32 totalSamples = frameCount * channels;
            // Event and PCM data in one block, ma_free(event) frees both.
            // sizeof(Event) is a multiple of the pointer alignment, so floats right after it are aligned.
            Event* event = (Event*) ma_malloc(sizeof(Event) + totalSamples * sizeof(float), NULL);
            if (event == NULL) return;
            event->pcmData = (float*) (event + 1);
            memcpy(event->pcmData, pFrames, totalSamples * sizeof(float));
            event->type = 3;
            event->frameCount = frameCount;
            event->channels = channels;
            event->nodeAddress = pUserData;
            if (enqueue(lock_free_queue, event) == -1) {
                ma_free(event, NULL);
            }
        }

        #if !defined(MA_EMSCRIPTEN)
        void process_single_event(JNIEnv* env, Event* event) {
            if (event->type == 0) {
                env->CallVoidMethod(jMiniAudio, jon_native_sound_end, (jlong) event->sound);
            } else if (event->type == 1) {
                jstring javaMessage = newJavaStringFromUTF8(env, event->message);
                env->CallVoidMethod(jMiniAudio, jon_native_log, event->level, javaMessage);
                env->DeleteLocalRef(javaMessage);
            } else if (event->type == 2) {
                env->CallVoidMethod(jMiniAudio, jon_native_notification, event->notificationType);
            } else if (event->type == 3) {
                ma_uint32 totalSamples = event->frameCount * event->channels;
                if (jVisualizerBuffer == NULL || totalSamples > jVisualizerBufferSize) {
                    if (jVisualizerBuffer != NULL) {
                        env->DeleteGlobalRef(jVisualizerBuffer);
                    }
                    jfloatArray localArray = env->NewFloatArray(totalSamples);
                    jVisualizerBuffer = (jfloatArray) env->NewGlobalRef(localArray);
                    env->DeleteLocalRef(localArray);
                    jVisualizerBufferSize = totalSamples;
                }
                env->SetFloatArrayRegion(jVisualizerBuffer, 0, totalSamples, event->pcmData);
                env->CallVoidMethod(jMiniAudio, jon_native_visualizer,
                    (jlong) event->nodeAddress, jVisualizerBuffer, (jint) totalSamples, (jint) event->channels);
            }
            ma_free(event, NULL);
        }

        static ma_thread_result MA_THREADCALL post_event_to_jni(void* pUserData) {
            ATTACH_ENV()
            Event* event;
            while (running_callback_thread) {
                //Wait semaphore
                ma_semaphore_wait(&lock_free_queue->sem);

                if (!running_callback_thread) break;

                while (dequeue(lock_free_queue, &event) == 0) {
                    process_single_event(env, event);
                }
            }

            //Drain queue before exit
            while (dequeue(lock_free_queue, &event) == 0) {
                process_single_event(env, event);
            }

            env->DeleteGlobalRef(jMiniAudio);
            DETACH_ENV()

            return (ma_thread_result) 0;
        }
        #endif // !MA_EMSCRIPTEN
     */

    private long engineAddress = 0;
    private final boolean isEmscripten;
    private final MASound endCallbackSound;
    private MASoundEndListener endListener;
    private MALogCallback logCallback;
    private MADeviceNotificationListener deviceNotificationListener;
    private MADeviceInfo[] hardwareDevices;
    private float[] visualizerBuffer;
    private final LongMap<MAVisualizerNode> visualizerNodes = new LongMap<>();

    /**
     * Create a new MiniAudio Engine Instance
     *
     */
    public MiniAudio() {
        this(new MAContextConfiguration(), new MAEngineConfiguration());
    }

    /**
     * Create a new MiniAudio Engine Instance
     *
     * @param contextConfiguration configuration for the audio context
     * @param engineConfiguration configuration for engine,
     *                            or null if more customization is needed before engine initialization
     */
    public MiniAudio(MAContextConfiguration contextConfiguration, @Null MAEngineConfiguration engineConfiguration) {
        if (contextConfiguration == null)
            throw new IllegalArgumentException("contextConfiguration cannot be null");

        this.logCallback = contextConfiguration.logCallback;
        this.isEmscripten = jniIsEmscripten();

        int result = jniInitContext(contextConfiguration.iOSSessionCategory.code, contextConfiguration.iOSSessionCategoryOptions, contextConfiguration.androidUseAAudio);
        if (result != MAResult.MA_SUCCESS) {
            throw new MiniAudioException("Unable to init MiniAudio Context", result);
        }

        //Enumerate devices just once, this will ensure validity of native pointers
        if (isEmscripten) {
            enumerateDevicesEmscripten();
        } else {
            hardwareDevices = jniEnumerateDevices(MADeviceInfo.class, MADeviceInfo.MADeviceNativeDataFormat.class);
        }

        if (engineConfiguration != null)
            initEngine(engineConfiguration);

        endCallbackSound = new MASound(this);
    }

    /**
     * Initialize MiniAudio Engine
     *
     * @param engineConfiguration configuration for engine
     */
    public void initEngine(MAEngineConfiguration engineConfiguration) {
        if (engineAddress != 0) throw new IllegalStateException("A MiniAudio Engine is already initialized.");

        if (engineConfiguration == null)
            throw new IllegalArgumentException("engineConfiguration cannot be null.");

        if (engineConfiguration.listenerCount < 1 || engineConfiguration.listenerCount > MA_ENGINE_MAX_LISTENERS)
            throw new IllegalArgumentException("Listeners must be between 1 and MA_ENGINE_MAX_LISTENERS");

        int result = jniInitEngine(
                engineConfiguration.listenerCount,
                engineConfiguration.playbackId,
                engineConfiguration.captureId,
                engineConfiguration.channels,
                engineConfiguration.bufferPeriodMillis,
                engineConfiguration.bufferPeriodFrames,
                engineConfiguration.sampleRate,
                engineConfiguration.formatType.code,
                engineConfiguration.fullDuplex,
                engineConfiguration.exclusive,
                engineConfiguration.lowLatency
        );
        if (result != MAResult.MA_SUCCESS) {
            throw new MiniAudioException("Unable to init MiniAudio Engine", result);
        }
        engineAddress = jniEngineAddress();
        startEngine();
    }

    private native int jniInitContext(int iOSSessionCategory, short iOSSessionCategoryOptions, boolean enableAAudioBackend);/*
        lock_free_queue = (LockFreeQueue*) ma_malloc(sizeof(LockFreeQueue), NULL);
        init_queue(lock_free_queue);

        #if !defined(MA_EMSCRIPTEN)
        env->GetJavaVM(&jvm);
        jMiniAudio = env->NewGlobalRef(object);
        jclass handlerClass = env->GetObjectClass(jMiniAudio);
        jon_native_sound_end = env->GetMethodID(handlerClass, "on_native_sound_end", "(J)V");
        jon_native_log = env->GetMethodID(handlerClass, "on_native_log", "(ILjava/lang/String;)V");
        jon_native_notification = env->GetMethodID(handlerClass, "on_native_notification", "(I)V");
        jon_native_visualizer = env->GetMethodID(handlerClass, "on_native_visualizer", "(J[FII)V");

        callback_thread = (ma_thread*) ma_malloc(sizeof(ma_thread), NULL);
        running_callback_thread = 1;
        ma_result thread_res = ma_thread_create(callback_thread, ma_thread_priority_normal, 0, post_event_to_jni, NULL, NULL);
        if (thread_res != MA_SUCCESS) return thread_res;
        #endif

        ma_log_init(NULL, &maLog);
        pLogCallback = ma_log_callback_init(ma_log_callback_jni, NULL);
        ma_log_register_callback(&maLog, pLogCallback);

        ma_context_config config = ma_context_config_init();
        config.pLog = &maLog;

        #if defined(MA_EMSCRIPTEN)
        ma_backend webBackends[] = {
            ma_backend_webaudio,
            ma_backend_null
        };
        ma_result res = ma_context_init(webBackends, sizeof(webBackends) / sizeof(webBackends[0]), &config, &context);
        #else
        config.coreaudio.sessionCategory = (ma_ios_session_category) iOSSessionCategory;
        config.coreaudio.sessionCategoryOptions = iOSSessionCategoryOptions;

        ma_backend fullBackends[] = {
            ma_backend_wasapi,
            ma_backend_dsound,
            ma_backend_winmm,
            ma_backend_coreaudio,
            ma_backend_sndio,
            ma_backend_audio4,
            ma_backend_oss,
            ma_backend_pulseaudio,
            ma_backend_alsa,
            ma_backend_jack,
            ma_backend_aaudio,
            ma_backend_opensl,
            ma_backend_webaudio,
            ma_backend_null
        };

        ma_backend noAAudioBackends[] = {
            ma_backend_wasapi,
            ma_backend_dsound,
            ma_backend_winmm,
            ma_backend_coreaudio,
            ma_backend_sndio,
            ma_backend_audio4,
            ma_backend_oss,
            ma_backend_pulseaudio,
            ma_backend_alsa,
            ma_backend_jack,
            ma_backend_opensl,
            ma_backend_webaudio,
            ma_backend_null
        };

        ma_result res = enableAAudioBackend ?
                            ma_context_init(fullBackends, sizeof(fullBackends) / sizeof(fullBackends[0]), &config, &context)
                            :
                            ma_context_init(noAAudioBackends, sizeof(noAAudioBackends) / sizeof(noAAudioBackends[0]), &config, &context);
        #endif
        if (res != MA_SUCCESS) return res;

        return MA_SUCCESS;
    */

    /**
     * Enumerate every hardware available to the device with their capabilities,
     * check devices before {@link #initEngine(MAEngineConfiguration)}
     *
     * @return array of devices information
     */
    public MADeviceInfo[] getAvailableDevices() {
        return hardwareDevices;
    }

    /**
     * Rescan the system for hardware changes.
     *
     * IMPORTANT NOTE: Any devices list previously cached must be discarded.
     * Get the new list using {@link MiniAudio#getAvailableDevices()}
     */
    public void refreshAvailableDevices() {
        if (isEmscripten) {
            enumerateDevicesEmscripten();
        } else {
            hardwareDevices = jniEnumerateDevices(MADeviceInfo.class, MADeviceInfo.MADeviceNativeDataFormat.class);
        }
    }

    private native MADeviceInfo[] jniEnumerateDevices(Class infoClass, Class nativeFormatClass);/*
        #if defined(MA_EMSCRIPTEN)
        // Device enumeration not available in browsers — return empty array
        return NULL;
        #else
        ma_device_info* pPlaybackInfos;
        ma_uint32 playbackCount;
        ma_device_info* pCaptureInfos;
        ma_uint32 captureCount;

        ma_result res = ma_context_get_devices(&context, &pPlaybackInfos, &playbackCount, &pCaptureInfos, &captureCount);
        if (res != MA_SUCCESS) return NULL;

        jclass formatTypeClass = env->FindClass("games/rednblack/miniaudio/MAFormatType");

        jmethodID constructor = env->GetMethodID(infoClass, "<init>", "()V");
        jmethodID constructorFormat = env->GetMethodID(nativeFormatClass, "<init>", "()V");

        jfieldID fFormatUNKNOWN = env->GetStaticFieldID(formatTypeClass, "UNKNOWN", "Lgames/rednblack/miniaudio/MAFormatType;");
        jfieldID fFormatU8 = env->GetStaticFieldID(formatTypeClass, "U8", "Lgames/rednblack/miniaudio/MAFormatType;");
        jfieldID fFormatS16 = env->GetStaticFieldID(formatTypeClass, "S16", "Lgames/rednblack/miniaudio/MAFormatType;");
        jfieldID fFormatS24 = env->GetStaticFieldID(formatTypeClass, "S24", "Lgames/rednblack/miniaudio/MAFormatType;");
        jfieldID fFormatS32 = env->GetStaticFieldID(formatTypeClass, "S32", "Lgames/rednblack/miniaudio/MAFormatType;");
        jfieldID fFormatF32 = env->GetStaticFieldID(formatTypeClass, "F32", "Lgames/rednblack/miniaudio/MAFormatType;");

        jfieldID fName = env->GetFieldID(infoClass, "name", "Ljava/lang/String;");
        jfieldID fIsCapture = env->GetFieldID(infoClass, "isCapture", "Z");
        jfieldID fIdAddress = env->GetFieldID(infoClass, "idAddress", "J");
        jfieldID fIsDefault = env->GetFieldID(infoClass, "isDefault", "Z");
        jfieldID fNativeDataFormats = env->GetFieldID(infoClass, "nativeDataFormats", "[Lgames/rednblack/miniaudio/MADeviceInfo$MADeviceNativeDataFormat;");

        jfieldID fFormat =  env->GetFieldID(nativeFormatClass, "format", "Lgames/rednblack/miniaudio/MAFormatType;");
        jfieldID fChannels = env->GetFieldID(nativeFormatClass, "channels", "I");
        jfieldID fSampleRate = env->GetFieldID(nativeFormatClass, "sampleRate", "I");
        jfieldID fFlags = env->GetFieldID(nativeFormatClass, "flags", "I");

        jobjectArray ret = env->NewObjectArray(playbackCount + captureCount, infoClass, NULL);

        if (ret) {
            ma_uint32 iDevice = 0;
            for (; iDevice < playbackCount; iDevice += 1) {
                jobject obj = env->NewObject(infoClass, constructor);
                if(obj) {
                    ma_context_get_device_info(&context, ma_device_type_playback, &pPlaybackInfos[iDevice].id, &pPlaybackInfos[iDevice]);
                    env->SetBooleanField(obj, fIsCapture, 0);
                    env->SetLongField(obj, fIdAddress, (jlong) &pPlaybackInfos[iDevice].id);
                    env->SetBooleanField(obj, fIsDefault, pPlaybackInfos[iDevice].isDefault);
                    jstring buffer = newJavaStringFromUTF8(env, pPlaybackInfos[iDevice].name);
                    env->SetObjectField(obj, fName, buffer);

                    jobjectArray formats = env->NewObjectArray(pPlaybackInfos[iDevice].nativeDataFormatCount, nativeFormatClass, NULL);
                    if (formats) {
                        for (ma_uint32 i = 0; i < pPlaybackInfos[iDevice].nativeDataFormatCount; i++) {
                            jobject objInfo = env->NewObject(nativeFormatClass, constructorFormat);

                            if (objInfo) {
                                switch(pPlaybackInfos[iDevice].nativeDataFormats[i].format) {
                                    case ma_format_unknown:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatUNKNOWN));
                                        break;
                                    case ma_format_u8:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatU8));
                                        break;
                                    case ma_format_s16:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatS16));
                                        break;
                                    case ma_format_s24:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatS24));
                                        break;
                                    case ma_format_s32:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatS32));
                                        break;
                                    case ma_format_f32:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatF32));
                                        break;
                                    default:
                                        break;
                                }
                                env->SetIntField(objInfo, fChannels, pPlaybackInfos[iDevice].nativeDataFormats[i].channels);
                                env->SetIntField(objInfo, fSampleRate, pPlaybackInfos[iDevice].nativeDataFormats[i].sampleRate);
                                env->SetIntField(objInfo, fFlags, pPlaybackInfos[iDevice].nativeDataFormats[i].flags);

                                env->SetObjectArrayElement(formats, i, objInfo);
                            }
                        }
                        env->SetObjectField(obj, fNativeDataFormats, formats);
                    }

                    env->SetObjectArrayElement(ret, iDevice, obj);
                }
            }

            for (ma_uint32 i2 = 0; i2 < captureCount; i2 += 1, iDevice += 1) {
                jobject obj = env->NewObject(infoClass, constructor);
                if(obj) {
                    ma_context_get_device_info(&context, ma_device_type_capture, &pCaptureInfos[i2].id, &pCaptureInfos[i2]);

                    env->SetBooleanField(obj, fIsCapture, 1);
                    env->SetLongField(obj, fIdAddress, (jlong) &pCaptureInfos[i2].id);
                    env->SetBooleanField(obj, fIsDefault, pCaptureInfos[i2].isDefault);
                    jstring buffer = newJavaStringFromUTF8(env, pCaptureInfos[i2].name);
                    env->SetObjectField(obj, fName, buffer);

                    jobjectArray formats = env->NewObjectArray(pCaptureInfos[i2].nativeDataFormatCount, nativeFormatClass, NULL);
                    if (formats) {
                        for (ma_uint32 i = 0; i < pCaptureInfos[i2].nativeDataFormatCount; i++) {
                            jobject objInfo = env->NewObject(nativeFormatClass, constructorFormat);

                            if (objInfo) {
                                switch(pCaptureInfos[i2].nativeDataFormats[i].format) {
                                    case ma_format_unknown:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatUNKNOWN));
                                        break;
                                    case ma_format_u8:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatU8));
                                        break;
                                    case ma_format_s16:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatS16));
                                        break;
                                    case ma_format_s24:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatS24));
                                        break;
                                    case ma_format_s32:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatS32));
                                        break;
                                    case ma_format_f32:
                                        env->SetObjectField(objInfo, fFormat, env->GetStaticObjectField(formatTypeClass, fFormatF32));
                                        break;
                                    default:
                                        break;
                                }
                                env->SetIntField(objInfo, fChannels, pCaptureInfos[i2].nativeDataFormats[i].channels);
                                env->SetIntField(objInfo, fSampleRate, pCaptureInfos[i2].nativeDataFormats[i].sampleRate);
                                env->SetIntField(objInfo, fFlags, pCaptureInfos[i2].nativeDataFormats[i].flags);

                                env->SetObjectArrayElement(formats, i, objInfo);
                            }
                        }
                        env->SetObjectField(obj, fNativeDataFormats, formats);
                    }

                    env->SetObjectArrayElement(ret, iDevice, obj);
                }
            }
        }

        return ret;
        #endif // !MA_EMSCRIPTEN
    */

    private native boolean jniIsEmscripten();/*
        #if defined(MA_EMSCRIPTEN)
        return 1;
        #else
        return 0;
        #endif
    */

    /*JNI
        #if defined(MA_EMSCRIPTEN)
        static ma_device_info* em_playback_infos = NULL;
        static ma_uint32 em_playback_count = 0;
        static ma_device_info* em_capture_infos = NULL;
        static ma_uint32 em_capture_count = 0;
        #endif
    */

    private native int jniEnumerateDevicesEmscripten();/*
        #if defined(MA_EMSCRIPTEN)
        ma_result res = ma_context_get_devices(&context,
            &em_playback_infos, &em_playback_count,
            &em_capture_infos, &em_capture_count);
        if (res != MA_SUCCESS) return -1;
        return (jint)(em_playback_count + em_capture_count);
        #else
        return -1;
        #endif
    */

    private native int jniGetDeviceNameLength(int index);/*
        #if defined(MA_EMSCRIPTEN)
        const char* name;
        if (index < (int)em_playback_count)
            name = em_playback_infos[index].name;
        else
            name = em_capture_infos[index - em_playback_count].name;
        return (jint) strlen(name);
        #else
        return 0;
        #endif
    */

    private native int jniGetDeviceNameByte(int index, int byteIndex);/*
        #if defined(MA_EMSCRIPTEN)
        const char* name;
        if (index < (int)em_playback_count)
            name = em_playback_infos[index].name;
        else
            name = em_capture_infos[index - em_playback_count].name;
        return (jint)(unsigned char) name[byteIndex];
        #else
        return 0;
        #endif
    */

    private native boolean jniGetDeviceIsCapture(int index);/*
        #if defined(MA_EMSCRIPTEN)
        return index >= (int)em_playback_count;
        #else
        return 0;
        #endif
    */

    private native boolean jniGetDeviceIsDefault(int index);/*
        #if defined(MA_EMSCRIPTEN)
        if (index < (int)em_playback_count)
            return em_playback_infos[index].isDefault;
        return em_capture_infos[index - em_playback_count].isDefault;
        #else
        return 0;
        #endif
    */

    private native int jniGetDeviceFormatCount(int index);/*
        #if defined(MA_EMSCRIPTEN)
        if (index < (int)em_playback_count)
            return em_playback_infos[index].nativeDataFormatCount;
        return em_capture_infos[index - em_playback_count].nativeDataFormatCount;
        #else
        return 0;
        #endif
    */

    private native int jniGetDeviceFormat(int deviceIndex, int formatIndex);/*
        #if defined(MA_EMSCRIPTEN)
        ma_device_info* info = (deviceIndex < (int)em_playback_count)
            ? &em_playback_infos[deviceIndex]
            : &em_capture_infos[deviceIndex - em_playback_count];
        return info->nativeDataFormats[formatIndex].format;
        #else
        return 0;
        #endif
    */

    private native int jniGetDeviceFormatChannels(int deviceIndex, int formatIndex);/*
        #if defined(MA_EMSCRIPTEN)
        ma_device_info* info = (deviceIndex < (int)em_playback_count)
            ? &em_playback_infos[deviceIndex]
            : &em_capture_infos[deviceIndex - em_playback_count];
        return info->nativeDataFormats[formatIndex].channels;
        #else
        return 0;
        #endif
    */

    private native int jniGetDeviceFormatSampleRate(int deviceIndex, int formatIndex);/*
        #if defined(MA_EMSCRIPTEN)
        ma_device_info* info = (deviceIndex < (int)em_playback_count)
            ? &em_playback_infos[deviceIndex]
            : &em_capture_infos[deviceIndex - em_playback_count];
        return info->nativeDataFormats[formatIndex].sampleRate;
        #else
        return 0;
        #endif
    */

    private native int jniGetDeviceFormatFlags(int deviceIndex, int formatIndex);/*
        #if defined(MA_EMSCRIPTEN)
        ma_device_info* info = (deviceIndex < (int)em_playback_count)
            ? &em_playback_infos[deviceIndex]
            : &em_capture_infos[deviceIndex - em_playback_count];
        return info->nativeDataFormats[formatIndex].flags;
        #else
        return 0;
        #endif
    */

    private String readEmscriptenString(int deviceIndex) {
        int nameLen = jniGetDeviceNameLength(deviceIndex);
        byte[] nameBuf = new byte[nameLen];
        for (int b = 0; b < nameLen; b++) {
            nameBuf[b] = (byte) jniGetDeviceNameByte(deviceIndex, b);
        }
        try {
            return new String(nameBuf, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return new String(nameBuf);
        }
    }

    private void enumerateDevicesEmscripten() {
        int count = jniEnumerateDevicesEmscripten();
        if (count <= 0) {
            hardwareDevices = new MADeviceInfo[0];
            return;
        }
        hardwareDevices = new MADeviceInfo[count];
        for (int i = 0; i < count; i++) {
            MADeviceInfo info = new MADeviceInfo();
            info.name = readEmscriptenString(i);
            info.isCapture = jniGetDeviceIsCapture(i);
            info.isDefault = jniGetDeviceIsDefault(i);
            info.idAddress = 0;
            int fmtCount = jniGetDeviceFormatCount(i);
            info.nativeDataFormats = new MADeviceInfo.MADeviceNativeDataFormat[fmtCount];
            for (int f = 0; f < fmtCount; f++) {
                MADeviceInfo.MADeviceNativeDataFormat fmt = new MADeviceInfo.MADeviceNativeDataFormat();
                fmt.format = decodeFormatType(jniGetDeviceFormat(i, f));
                fmt.channels = jniGetDeviceFormatChannels(i, f);
                fmt.sampleRate = jniGetDeviceFormatSampleRate(i, f);
                fmt.flags = jniGetDeviceFormatFlags(i, f);
                info.nativeDataFormats[f] = fmt;
            }
            hardwareDevices[i] = info;
        }
    }

    private static MAFormatType decodeFormatType(int code) {
        switch (code) {
            case 1: return MAFormatType.U8;
            case 2: return MAFormatType.S16;
            case 3: return MAFormatType.S24;
            case 4: return MAFormatType.S32;
            case 5: return MAFormatType.F32;
            default: return MAFormatType.UNKNOWN;
        }
    }

    private native int jniInitEngine(int listenerCount, long playbackId, long captureId, int channels, int bufferPeriodMillis, int bufferPeriodFrames, int sampleRate, int format, boolean fullDuplex, boolean exclusive, boolean lowLatency);/*
        ma_result res;

        deviceConfig = ma_device_config_init(fullDuplex ? ma_device_type_duplex : ma_device_type_playback);
        deviceConfig.capture.pDeviceID  = captureId == -1 ? NULL : (ma_device_id*) captureId;
        deviceConfig.capture.format     = (ma_format) format;
        deviceConfig.capture.channels   = channels;
        deviceConfig.capture.shareMode  = exclusive ? ma_share_mode_exclusive : ma_share_mode_shared;
        deviceConfig.playback.pDeviceID = playbackId == -1 ? NULL : (ma_device_id*) playbackId;
        deviceConfig.playback.format    = (ma_format) format;
        deviceConfig.playback.channels  = channels;
        deviceConfig.sampleRate         = sampleRate;
        deviceConfig.dataCallback       = data_callback;
        deviceConfig.notificationCallback = notification_callback_jni;
        deviceConfig.performanceProfile = lowLatency ? ma_performance_profile_low_latency : ma_performance_profile_conservative;
        deviceConfig.periodSizeInFrames = bufferPeriodFrames;
        deviceConfig.periodSizeInMilliseconds = bufferPeriodMillis;
        deviceConfig.wasapi.noAutoConvertSRC = true;
        deviceConfig.coreaudio.allowNominalSampleRateChange = true;
        deviceConfig.noPreSilencedOutputBuffer = MA_TRUE;
        deviceConfig.noClip                    = MA_TRUE;

        res = ma_device_init(&context, &deviceConfig, &device);
        if (res != MA_SUCCESS) return res;

        res = ma_audio_buffer_ref_init(device.capture.format, device.capture.channels, NULL, 0, &inputBufferData);
        if (res != MA_SUCCESS) return res;

        engineConfig = ma_engine_config_init();
        engineConfig.noDevice = MA_TRUE;
        engineConfig.listenerCount = listenerCount;
        engineConfig.channels = device.playback.channels;
        engineConfig.sampleRate = device.sampleRate;
        engineConfig.periodSizeInFrames = ma_device__get_processing_size_in_frames(&device);

        ma_resource_manager_config resourceManagerConfig;
        resourceManagerConfig = ma_resource_manager_config_init();
        resourceManagerConfig.decodedFormat     = ma_format_f32;
        resourceManagerConfig.decodedSampleRate = device.sampleRate;

        ma_decoding_backend_vtable* pCustomBackendVTables[] =
            {
                ma_decoding_backend_libvorbis,
                ma_decoding_backend_libopus
            };
        resourceManagerConfig.ppCustomDecodingBackendVTables = pCustomBackendVTables;
        resourceManagerConfig.customDecodingBackendCount     = sizeof(pCustomBackendVTables) / sizeof(pCustomBackendVTables[0]);
        resourceManagerConfig.pCustomDecodingBackendUserData = NULL;

        #if defined(MA_EMSCRIPTEN) && !defined(__EMSCRIPTEN_PTHREADS__)
        resourceManagerConfig.jobThreadCount = 0;
        resourceManagerConfig.flags |= MA_RESOURCE_MANAGER_FLAG_NO_THREADING;
        #endif

        #if defined(MA_ANDROID)
        androidVFS = (ma_android_vfs*) ma_malloc(sizeof(ma_android_vfs), NULL);
        res = ma_android_vfs_init(androidVFS, NULL);
        androidVFS->pLog = &maLog;
        if (res != MA_SUCCESS) return res;
        resourceManagerConfig.pVFS = androidVFS;
        #endif

        #if defined(MA_JAR_VFS_ENABLED)
        jarVFS = (ma_jar_vfs*) ma_malloc(sizeof(ma_jar_vfs), NULL);
        res = ma_jar_vfs_init(jarVFS, NULL);
        jarVFS->pLog = &maLog;
        if (res != MA_SUCCESS) return res;
        resourceManagerConfig.pVFS = jarVFS;
        #endif

        res = ma_resource_manager_init(&resourceManagerConfig, &resourceManager);
        if (res != MA_SUCCESS) return res;
        resourceManagerInitialized = MA_TRUE;

        engineConfig.pResourceManager = &resourceManager;

        res = ma_engine_init(&engineConfig, &engine);
        if (res != MA_SUCCESS) {
            // Stop the resource manager job threads, initEngine can be called again
            ma_resource_manager_uninit(&resourceManager);
            resourceManagerInitialized = MA_FALSE;
        }
        return res;
	*/

    private native long jniEngineAddress();/*
        return (jlong) &engine;
    */

    /**
     * Get engine native address
     *
     * @return the engine native address
     */
    public long getEngineAddress() {
        return engineAddress;
    }

    /**
     * Get the engine sample rate. Buffers created with {@link #decodeBytes(byte[], int)} use this sample rate.
     *
     * @return engine sample rate in Hz
     */
    public int getSampleRate() {
        return jniGetSampleRate();
    }

    private native int jniGetSampleRate();/*
        return (jint) ma_engine_get_sample_rate(&engine);
    */

    /**
     * Change playback or capture hardware device at runtime. Pass null to use system default.
     * To obtain a list of available devices use {@link MiniAudio#getAvailableDevices()}.
     *
     * @param outputDevice selected output device or null for default
     * @param inputDevice selected input device or null for default
     */
    public void changeDevice(@Null MADeviceInfo outputDevice, @Null MADeviceInfo inputDevice) {
        if (outputDevice != null && outputDevice.isCapture)
            throw new IllegalArgumentException("outputDevice cannot be a capture device.");

        if (inputDevice != null && !inputDevice.isCapture)
            throw new IllegalArgumentException("inputDevice must be a capture device.");

        int result = jniChangeDevice(
                outputDevice != null ? outputDevice.idAddress : -1,
                inputDevice != null ? inputDevice.idAddress : -1
        );

        if (result != MAResult.MA_SUCCESS) {
            throw new MiniAudioException("Unable to change Audio device", result);
        }

        //Device must be started here
        startEngine();
    }

    private native int jniChangeDevice(long playbackId, long captureId);/*
        ma_device_uninit(&device);

        deviceConfig.capture.pDeviceID  = captureId == -1 ? NULL : (ma_device_id*) captureId;
        deviceConfig.playback.pDeviceID = playbackId == -1 ? NULL : (ma_device_id*) playbackId;
        deviceConfig.playback.channels  = engineConfig.channels;
        deviceConfig.capture.channels   = engineConfig.channels;
        deviceConfig.sampleRate         = engineConfig.sampleRate;

        return ma_device_init(&context, &deviceConfig, &device);
    */

    /**
     * Android native implementation needs the AssetManager reference from Java code.
     * Call this only in Android Applications and passing `Context#getAssets()` object.
     *
     * @param assetManager Android's Native AssetManager
     */
    public void setupAndroid(Object assetManager) {
        jniSetupAndroid(assetManager);
    }

    private native void jniSetupAndroid(Object assetManager);/*
        #if defined(MA_ANDROID)
        assetManagerGlobalRef = env->NewGlobalRef(assetManager);
        androidVFS->asset_manager = AAssetManager_fromJava(env, assetManager);
        #endif
    */

    /**
     * Emergency recovery function. AAudio backend appears to be buggy on many Android versions.
     * When the device fails to restart calling this function will likely bring back engine to a working state.
     * <a href="https://github.com/rednblackgames/gdx-miniaudio/issues/1">...</a>
     */
    public void resetAudioDevice() {
        int result = jniResetAudioDevice();
        if (result != MAResult.MA_SUCCESS) {
            throw new MiniAudioException("Unable to reset Audio device", result);
        }
    }

    private native int jniResetAudioDevice();/*
        ma_device_uninit(&device);
        return ma_device_init(&context, &deviceConfig, &device);
    */

    /**
     * Dispose Engine resources
     */
    @Override
    public void dispose() {
        stopAutoDispatch();
        jniDispose();
    }

    private native void jniDispose();/*
        ma_engine_uninit(&engine);
        if (resourceManagerInitialized) {
            ma_resource_manager_uninit(&resourceManager);
            resourceManagerInitialized = MA_FALSE;
        }

        #if defined(MA_JAR_VFS_ENABLED)
        ma_jar_vfs_uninit(jarVFS);
        ma_free(jarVFS, NULL);
        jarVFS = NULL;
        #endif
        ma_device_uninit(&device);
        ma_audio_buffer_ref_uninit(&inputBufferData);

        // Context uninit can post log messages (e.g. on iOS "Failed to deactivate audio session." when
        // AVAudioSession refuses to deactivate), so it must run while the event queue is still alive.
        // Unregister the log callback right after so nothing can enqueue into the freed queue below.
        ma_context_uninit(&context);
        ma_log_unregister_callback(&maLog, pLogCallback);

        #if !defined(MA_EMSCRIPTEN)
        running_callback_thread = 0;
        ma_semaphore_release(&lock_free_queue->sem);

        ma_thread_wait(callback_thread);

        if (jVisualizerBuffer != NULL) {
            env->DeleteGlobalRef(jVisualizerBuffer);
            jVisualizerBuffer = NULL;
            jVisualizerBufferSize = 0;
        }

        ma_free(callback_thread, NULL);
        #endif

        // Drain any remaining events on Emscripten (no JNI dispatch, just free memory)
        {
            Event* event;
            while (dequeue(lock_free_queue, &event) == 0) {
                ma_free(event, NULL);
            }
        }

        uninit_queue(lock_free_queue);
        ma_free(lock_free_queue, NULL);
        lock_free_queue = NULL;

        ma_log_uninit(&maLog);

        #if defined(MA_ANDROID)
        ma_free(androidVFS, NULL);
        env->DeleteGlobalRef(assetManagerGlobalRef);
        #endif
    */

    /**
     * Set engine in play mode. Does nothing if Engine is already started.
     */
    public void startEngine() {
        int result = jniStartEngine();
        //If a generic error occurred during engine start try to recover the state without crashing by resetting audio device
        if (result == MAResult.MA_ERROR) {
            resetAudioDevice();
            result = jniStartEngine();
        }

        if (result != MAResult.MA_SUCCESS) {
            throw new MiniAudioException("Unable to start MiniAudio Engine", result);
        }
    }

    private native int jniStartEngine();/*
        ma_result res = ma_device_start(&device);
        if (res != MA_SUCCESS) return res;
        return MA_SUCCESS;
    */

    /**
     * Stop audio processing and pause the Engine. Does nothing if Engine is already paused.
     */
    public void stopEngine() {
        int result = jniStopEngine();
        if (result != MAResult.MA_SUCCESS) {
            throw new MiniAudioException("Unable to stop MiniAudio Engine", result);
        }
    }

    private native int jniStopEngine();/*
        ma_result res = ma_device_stop(&device);
        if (res != MA_SUCCESS) return res;
        return MA_SUCCESS;
    */

    /**
     * Set master volume of the engine.
     *
     * @param volume float value where 0 is silence and 1 the base volume.
     */
    public void setMasterVolume(float volume) {
        int result = jniSetMasterVolume(volume);
        if (result != MAResult.MA_SUCCESS) {
            throw new MiniAudioException("Unable to set MiniAudio master volume", result);
        }
    }

    private native int jniSetMasterVolume(float volume);/*
        ma_result res = ma_engine_set_volume(&engine, volume);
        if (res != MA_SUCCESS) return res;
        return MA_SUCCESS;
    */

    /**
     * Used for 3D Spatialization, set the position of the current listener in world coordinates.
     *
     * @param x position
     * @param y position
     * @param z position
     */
    public void setListenerPosition(float x, float y, float z) {
        setListenerPosition(0, x, y, z);
    }

    /**
     * Used for 3D Spatialization, set the position of the current listener in world coordinates.
     *
     * @param listenerIndex index of the listener
     * @param x position
     * @param y position
     * @param z position
     */
    public void setListenerPosition(int listenerIndex, float x, float y, float z) {
        jniSetListenerPosition(listenerIndex, x, y, z);
    }

    private native void jniSetListenerPosition(int listenerIndex, float x, float y, float z);/*
        ma_engine_listener_set_position(&engine, listenerIndex, x, y, z);
    */

    /**
     * The direction of the listener represents it's forward vector.
     *
     * @param forwardX direction
     * @param forwardY direction
     * @param forwardZ direction
     */
    public void setListenerDirection(float forwardX, float forwardY, float forwardZ) {
        setListenerDirection(0, forwardX, forwardY, forwardZ);
    }

    /**
     * The direction of the listener represents it's forward vector.
     *
     * @param listenerIndex index of the listener
     * @param forwardX direction
     * @param forwardY direction
     * @param forwardZ direction
     */
    public void setListenerDirection(int listenerIndex, float forwardX, float forwardY, float forwardZ) {
        jniSetListenerDirection(listenerIndex, forwardX, forwardY, forwardZ);
    }

    private native void jniSetListenerDirection(int listenerIndex, float forwardX, float forwardY, float forwardZ);/*
        ma_engine_listener_set_direction(&engine, listenerIndex, forwardX, forwardY, forwardZ);
    */

    /**
     * The listener's up vector can also be specified and defaults to +1 on the Y axis.
     * Default 0, 1, 0.
     *
     * @param x normal
     * @param y normal
     * @param z normal
     */
    public void setListenerWorldUp(float x, float y, float z) {
        setListenerWorldUp(0, x, y, z);
    }

    /**
     * The listener's up vector can also be specified and defaults to +1 on the Y axis.
     * Default 0, 1, 0.
     *
     * @param listenerIndex index of the listener
     * @param x normal
     * @param y normal
     * @param z normal
     */
    public void setListenerWorldUp(int listenerIndex, float x, float y, float z) {
        jniSetListenerWorldUp(listenerIndex, x, y, z);
    }

    private native void jniSetListenerWorldUp(int listenerIndex, float x, float y, float z);/*
        ma_engine_listener_set_world_up(&engine, listenerIndex, x, y, z);
    */

    public void setListenerVelocity(float x, float y, float z) {
        setListenerVelocity(0, x, y, z);
    }

    /**
     * The listener's velocity vector can also be specified to be used with spatialization
     * for the Doppler effect.
     * Default 0, 0, 0.
     *
     * @param listenerIndex index of the listener
     * @param x velocity
     * @param y velocity
     * @param z velocity
     */
    public void setListenerVelocity(int listenerIndex, float x, float y, float z) {
        jniSetListenerVelocity(listenerIndex, x, y, z);
    }

    private native void jniSetListenerVelocity(int listenerIndex, float x, float y, float z);/*
        ma_engine_listener_set_velocity(&engine, listenerIndex, x, y, z);
    */

    /**
     * The engine supports directional attenuation. The listener can have a cone the controls how sound is
     * attenuated based on the listener's direction. When a sound is between the inner and outer cones, it
     * will be attenuated between 1 and the cone's outer gain
     *
     * @param innerAngleInRadians inner angle in radiance
     * @param outerAngleInRadians outer angle in radiance
     * @param outerGain outer gain
     */
    public void setListenerCone(float innerAngleInRadians, float outerAngleInRadians, float outerGain) {
        setListenerCone(0, innerAngleInRadians, outerAngleInRadians, outerGain);
    }

    /**
     * The engine supports directional attenuation. The listener can have a cone the controls how sound is
     * attenuated based on the listener's direction. When a sound is between the inner and outer cones, it
     * will be attenuated between 1 and the cone's outer gain
     *
     * @param listenerIndex index of the listener
     * @param innerAngleInRadians inner angle in radiance
     * @param outerAngleInRadians outer angle in radiance
     * @param outerGain outer gain
     */
    public void setListenerCone(int listenerIndex, float innerAngleInRadians, float outerAngleInRadians, float outerGain) {
        jniSetListenerCone(listenerIndex, innerAngleInRadians, outerAngleInRadians, outerGain);
    }

    private native void jniSetListenerCone(int listenerIndex, float innerAngleInRadians, float outerAngleInRadians, float outerGain);/*
        ma_engine_listener_set_cone(&engine, listenerIndex, innerAngleInRadians, outerAngleInRadians, outerGain);
    */

    /**
     * Play sound with "fire and forget"
     *
     * @param fileName path of the file relative to assets folder
     * @return status check {@link MAResult}
     */
    public int playSound(String fileName) {
        return playSound(fileName, false);
    }

    /**
     * Play sound with "fire and forget"
     *
     * @param fileName path of the file relative to assets folder
     * @param external true if file needs to be read outside the `assets` directory (only for Android and iOS)
     * @return status check {@link MAResult}
     */
    public int playSound(String fileName, boolean external) {
        if (external && Gdx.app.getType() == Application.ApplicationType.Android)
            fileName = MA_ANDROID_STORAGE_EXTERNAL_PREFIX + fileName;
        fileName = resolveDesktopPath(fileName, external);
        return jniPlaySound(fileName, external);
    }

    private native int jniPlaySound(String fileName, boolean external);/*
        #if defined(MA_APPLE_MOBILE)
            std::string cppStr = getBundlePath(fileName);
            char* cFileName = const_cast<char*>(cppStr.c_str());
            return ma_engine_play_sound(&engine, external ? fileName : cFileName, NULL);
        #elif defined(MA_WIN32)
            const jchar* pFileNameW = env->GetStringChars(obj_fileName, NULL);
            ma_result result = ma_engine_play_sound_w(&engine, (const wchar_t*)pFileNameW, NULL);
            env->ReleaseStringChars(obj_fileName, pFileNameW);
            return result;
        #else
            return ma_engine_play_sound(&engine, fileName, NULL);
        #endif
    */

    /**
     * Load a new {@link MASound} object and upload sound data into memory. Each {@link MASound} object
     * represents a single instance of the sound. If you want to play the same sound multiple times at the same time,
     * you need to initialize a separate {@link MASound} object.
     *
     * @param fileName path of the file relative to assets folder
     * @return {@link MASound} object.
     */
    public MASound createSound(String fileName) {
        return createSound(fileName, (short) 0, null);
    }

    /**
     * Load a new {@link MASound} object and upload sound data into memory. Each {@link MASound} object
     * represents a single instance of the sound. If you want to play the same sound multiple times at the same time,
     * you need to initialize a separate {@link MASound} object.
     *
     * {@link MASound.Flags} are useful to customize sound loading and managing
     *
     * @param fileName path of the file relative to assets folder
     * @param flags flags for audio loading
     * @param group where sound should be attached, can be null
     * @return {@link MASound} object.
     */
    public MASound createSound(String fileName, short flags, MAGroup group) {
        return createSound(fileName, flags, group, false);
    }

    /**
     * Load a new {@link MASound} object and upload sound data into memory. Each {@link MASound} object
     * represents a single instance of the sound. If you want to play the same sound multiple times at the same time,
     * you need to initialize a separate {@link MASound} object.
     *
     * {@link MASound.Flags} are useful to customize sound loading and managing
     *
     * @param fileName path of the file relative to assets folder
     * @param flags flags for audio loading
     * @param group where sound should be attached, can be null
     * @param external true if file needs to be read outside the `assets` directory (only for Android and iOS)
     * @return {@link MASound} object.
     */
    public MASound createSound(String fileName, short flags, MAGroup group, boolean external) {
        if (external && Gdx.app.getType() == Application.ApplicationType.Android)
            fileName = MA_ANDROID_STORAGE_EXTERNAL_PREFIX + fileName;
        fileName = resolveDesktopPath(fileName, external);
        return new MASound(jniCreateSound(fileName, flags, group == null ? -1 : group.address, external), this);
    }

    private native long jniCreateSound(String fileName, short flags, long group, boolean external); /*
        ma_sound_group* pGroup = group == -1 ? NULL : (ma_sound_group*) group;
        ma_sound* sound = (ma_sound*) ma_malloc(sizeof(ma_sound), NULL);

        #if defined(MA_APPLE_MOBILE)
            std::string cppStr = getBundlePath(fileName);
            char* cFileName = const_cast<char*>(cppStr.c_str());
            ma_result result = ma_sound_init_from_file(&engine, external ? fileName : cFileName, flags, pGroup, NULL, sound);
        #elif defined(MA_WIN32)
            const jchar* pFileNameW = env->GetStringChars(obj_fileName, NULL);
            ma_result result = ma_sound_init_from_file_w(&engine, (const wchar_t*)pFileNameW, flags, pGroup, NULL, sound);
            env->ReleaseStringChars(obj_fileName, pFileNameW);
        #else
            ma_result result = ma_sound_init_from_file(&engine, fileName, flags, pGroup, NULL, sound);
        #endif

        if (result != MA_SUCCESS) {
            ma_free(sound, NULL);
            return (jlong) result;
        }

        ma_sound_set_end_callback(sound, sound_end_callback, NULL);
        return (jlong) sound;
    */

    /**
     * Load a new {@link MASound} object and upload sound data into memory.
     * The loaded {@link MASound} will also follow the configuration in {@link MASoundConfiguration}.
     * Each {@link MASound} object represents a single instance of the sound.
     * If you want to play the same sound multiple times at the same time,
     * you need to initialize a separate {@link MASound} object.
     *
     * @param fileName path of the file relative to assets folder
     * @param config object containing other configuration options, such as flags.
     * @return {@link MASound} object.
     */
    public MASound createSound(String fileName, MASoundConfiguration config) {
        return createSound(fileName, config, null);
    }

    /**
     * Load a new {@link MASound} object and upload sound data into memory.
     * The loaded {@link MASound} will also follow the configuration in {@link MASoundConfiguration}.
     * Each {@link MASound} object represents a single instance of the sound.
     * If you want to play the same sound multiple times at the same time,
     * you need to initialize a separate {@link MASound} object.
     *
     * @param fileName path of the file relative to assets folder
     * @param config object containing other configuration options, such as flags.
     * @param group where sound should be attached, can be null
     * @return {@link MASound} object.
     */
    public MASound createSound(String fileName, MASoundConfiguration config, MAGroup group) {
        return createSound(fileName, config, group, false);
    }

    /**
     * Load a new {@link MASound} object and upload sound data into memory.
     * The loaded {@link MASound} will also follow the configuration in {@link MASoundConfiguration}.
     * Each {@link MASound} object represents a single instance of the sound.
     * If you want to play the same sound multiple times at the same time,
     * you need to initialize a separate {@link MASound} object.
     *
     * @param fileName path of the file relative to assets folder
     * @param config object containing other configuration options, such as flags.
     * @param group where sound should be attached, can be null
     * @param external true if file needs to be read outside the `assets` directory (only for Android and iOS)
     * @return {@link MASound} object.
     */
    public MASound createSound(String fileName, MASoundConfiguration config, MAGroup group, boolean external){
        if (external && Gdx.app.getType() == Application.ApplicationType.Android)
            fileName = MA_ANDROID_STORAGE_EXTERNAL_PREFIX + fileName;
        fileName = resolveDesktopPath(fileName, external);
        long address = jniCreateSound(fileName, group == null ? -1 : group.address, external,
                config.flags,
                config.volumeSmoothTimeInPCMFrames,
                config.initialSeekPointInPCMFrames,
                config.rangeBegInPCMFrames,
                config.rangeEndInPCMFrames,
                config.loopPointBegInPCMFrames,
                config.loopPointEndInPCMFrames);
        return new MASound(address, this);
    }

    private native long jniCreateSound(String fileName, long group, boolean external,
                                       short flags,
                                       short volumeSmoothTimeInPCMFrames,
                                       long initialSeekPointInPCMFrames,
                                       long rangeBegInPCMFrames,
                                       long rangeEndInPCMFrames,
                                       long loopPointBegInPCMFrames,
                                       long loopPointEndInPCMFrames
                                       ); /*
        ma_sound_group* pGroup = group == -1 ? NULL : (ma_sound_group*) group;
        ma_sound* sound = (ma_sound*) ma_malloc(sizeof(ma_sound), NULL);
        ma_sound_config soundConfig = ma_sound_group_config_init();
        soundConfig.pInitialAttachment = pGroup;
        soundConfig.pDoneFence = NULL;
        soundConfig.flags = flags;
        soundConfig.volumeSmoothTimeInPCMFrames = volumeSmoothTimeInPCMFrames;
        soundConfig.initialSeekPointInPCMFrames = initialSeekPointInPCMFrames;
        soundConfig.rangeBegInPCMFrames = rangeBegInPCMFrames;
        soundConfig.rangeEndInPCMFrames = rangeEndInPCMFrames;
        soundConfig.loopPointBegInPCMFrames = loopPointBegInPCMFrames;
        soundConfig.loopPointEndInPCMFrames = loopPointEndInPCMFrames;

        #if defined(MA_APPLE_MOBILE)
            std::string cppStr = getBundlePath(fileName);
            char* cFileName = const_cast<char*>(cppStr.c_str());
            soundConfig.pFilePath = external ? fileName : cFileName;
        #elif defined(MA_WIN32)
            const jchar* pFileNameW = env->GetStringChars(obj_fileName, NULL);
            soundConfig.pFilePathW = (const wchar_t*)pFileNameW;
            env->ReleaseStringChars(obj_fileName, pFileNameW);
        #else
            soundConfig.pFilePath = fileName;
        #endif
        ma_result result = ma_sound_init_ex(&engine, &soundConfig, sound);

        if (result != MA_SUCCESS) {
            ma_free(sound, NULL);
            return (jlong) result;
        }

        ma_sound_set_end_callback(sound, sound_end_callback, NULL);
        return (jlong) sound;
    */

    /**
     * Duplicates an existing {@link MASound} into a new {@link MASound} object and upload sound data into memory.
     * Warning! The duplicated sound does not inherit any configuration of the original, if it has one!
     *
     * @param existingSound sound to clone
     * @return {@link MASound} object.
     */
    public MASound cloneSound(MASound existingSound) {
        return cloneSound(existingSound, (short) 0, null);
    }

    /**
     * Duplicates an existing {@link MASound} into a new {@link MASound} object and upload sound data into memory.
     * Warning! The duplicated sound does not inherit any configuration of the original, if it has one!
     *
     * {@link MASound.Flags} are useful to customize sound loading and managing
     *
     * @param existingSound sound to clone
     * @param flags flags for audio loading
     * @param group where sound should be attached, can be null
     * @return {@link MASound} object.
     */
    public MASound cloneSound(MASound existingSound, short flags, MAGroup group) {
        return new MASound(jniCloneSound(existingSound.address, flags, group == null ? -1 : group.address), this);
    }

    private native long jniCloneSound(long existingSound, short flags, long group); /*

        ma_sound_group* pGroup = group == -1 ? NULL : (ma_sound_group*) group;
        ma_sound* sound = (ma_sound*) ma_malloc(sizeof(ma_sound), NULL);
        ma_result result = ma_sound_init_copy(&engine, (ma_sound*)existingSound, flags, pGroup, sound);

        if (result != MA_SUCCESS) {
            ma_free(sound, NULL);
            return (jlong) result;
        }

        ma_sound_set_end_callback(sound, sound_end_callback, NULL);
        return (jlong) sound;
    */

    /**
     * Desktop only: files that are not on disk are looked up in the classpath, so assets packed inside
     * jar archives are read by the native engine without being extracted.
     * Results are cached, so only the first load of each file does the lookup.
     *
     * @param fileName path of the file relative to assets folder
     * @param external true if file is outside the `assets` directory
     * @return path to pass to the native engine
     */
    private String resolveDesktopPath(String fileName, boolean external) {
        if (external || Gdx.app == null) return fileName;
        Application.ApplicationType type = Gdx.app.getType();
        if (type != Application.ApplicationType.Desktop && type != Application.ApplicationType.HeadlessDesktop) return fileName;

        synchronized (resolvedPaths) {
            String resolved = resolvedPaths.get(fileName);
            if (resolved == null) {
                resolved = lookupDesktopPath(fileName);
                // Files not found anywhere are not cached, they could be created later
                if (resolved == null) return fileName;
                resolvedPaths.put(fileName, resolved);
            }
            return resolved;
        }
    }

    /**
     * @return path to pass to the native engine, null if file does not exist
     */
    private String lookupDesktopPath(String fileName) {
        if (new File(fileName).exists()) return fileName;

        String entry = fileName.replace('\\', '/');
        while (entry.startsWith("/")) entry = entry.substring(1);
        URL url = MiniAudio.class.getResource("/" + entry);
        if (url == null) return null;

        try {
            // Classpath directory, e.g. resources folder when running from IDE
            if ("file".equals(url.getProtocol())) return new File(url.toURI()).getAbsolutePath();
            if (!"jar".equals(url.getProtocol())) return fileName;

            // jar:file:/path/to/game.jar!/entry, nested jars (e.g. Spring Boot) are not supported
            String spec = url.getPath();
            int separator = spec.indexOf("!/");
            if (separator < 0 || separator != spec.lastIndexOf("!/") || !spec.startsWith("file:")) return fileName;

            String jarPath = new File(new URI(spec.substring(0, separator))).getAbsolutePath();
            int index = registerJar(jarPath);
            if (index < 0) return fileName;
            return MA_JAR_VFS_PREFIX + index + ":" + entry;
        } catch (Exception e) {
            Gdx.app.error(TAG, "Unable to resolve classpath file " + fileName, e);
            return fileName;
        }
    }

    private int registerJar(String jarPath) {
        int index = registeredJars.get(jarPath, Integer.MIN_VALUE);
        if (index == Integer.MIN_VALUE) {
            index = jniRegisterJar(jarPath);
            if (index < 0) {
                Gdx.app.error(TAG, "Unable to open jar archive " + jarPath + ", error code " + index);
                index = -1;
            }
            registeredJars.put(jarPath, index);
        }
        return index;
    }

    private native int jniRegisterJar(String jarPath);/*
        #if defined(MA_JAR_VFS_ENABLED)
            ma_uint32 index;
            ma_result result;
            #if defined(MA_WIN32)
                // GetStringChars is not guaranteed to be null terminated
                jsize length = env->GetStringLength(obj_jarPath);
                wchar_t* pPathW = (wchar_t*) ma_malloc((length + 1) * sizeof(wchar_t), NULL);
                if (pPathW == NULL) return MA_OUT_OF_MEMORY;
                env->GetStringRegion(obj_jarPath, 0, length, (jchar*) pPathW);
                pPathW[length] = L'\0';
                result = ma_jar_vfs_register_archive(jarVFS, NULL, pPathW, &index);
                ma_free(pPathW, NULL);
            #else
                result = ma_jar_vfs_register_archive(jarVFS, jarPath, NULL, &index);
            #endif
            return result == MA_SUCCESS ? (jint) index : (jint) result;
        #else
            return MA_NOT_IMPLEMENTED;
        #endif
    */

    public MASound createInputSound(short flags, MAGroup group) {
        return new MASound(jniCreateInputSound(flags, group == null ? -1 : group.address), this);
    }

    private native long jniCreateInputSound(short flags, long group); /*
        ma_sound_group* pGroup = group == -1 ? NULL : (ma_sound_group*) group;
        ma_sound* sound = (ma_sound*) ma_malloc(sizeof(ma_sound), NULL);
        ma_result result = ma_sound_init_from_data_source(&engine, &inputBufferData, flags, pGroup, sound);
        if (result != MA_SUCCESS) {
            ma_free(sound, NULL);
            return (jlong) result;
        }
        return (jlong) sound;
    */

    /**
     * Free sound memory. Use when not needed.
     *
     * @param soundAddress native address to sound object
     */
    public void disposeSound(long soundAddress) {
        jniDisposeSound(soundAddress);
    }

    private native void jniDisposeSound(long soundAddress); /*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_uninit(sound);
        ma_free(sound, NULL);
    */

    /**
     * Get the data source associated to a sound.
     *
     * @param soundAddress native address of the sound
     * @return native address of data source
     */
    public long getSoundDataSource(long soundAddress) {
        return jniGetSoundDataSource(soundAddress);
    }

    private native long jniGetSoundDataSource(long soundAddress);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        return (jlong) sound->pDataSource;
     */

    /**
     * Chain two data sources to be played gapless, loop of data sources can also be created.
     *
     * @param dataSource first data source
     * @param nextDataSource next data source played at the end of the first one
     */
    public void chainDataSources(MADataSource dataSource, MADataSource nextDataSource) {
        int result = jniChainDataSources(dataSource.address, nextDataSource.address);
        if (result != MAResult.MA_SUCCESS) {
            throw new MiniAudioException("Error while chaining data sources", result);
        }
    }

    private native int jniChainDataSources(long dataSource, long nextDataSource);/*
        return ma_data_source_set_next((ma_data_source*) dataSource, (ma_data_source*) nextDataSource);
    */

    /**
     * Play or resume sound.
     *
     * @param soundAddress native address to sound object
     */
    public void playSound(long soundAddress) {
        jniPlaySound(soundAddress);
    }

    private native void jniPlaySound(long soundAddress); /*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_start(sound);
    */

    /**
     * Pause sound.
     *
     * @param soundAddress native address to sound object
     */
    public void pauseSound(long soundAddress) {
        jniPauseSound(soundAddress);
    }

    private native void jniPauseSound(long soundAddress); /*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_stop(sound);
    */

    /**
     * Stop the sound. Loop, if any, will be disabled.
     *
     * @param soundAddress native address to sound object
     */
    public void stopSound(long soundAddress) {
        jniStopSound(soundAddress);
    }

    private native void jniStopSound(long soundAddress); /*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_looping(sound, MA_FALSE);
        ma_sound_stop(sound);
        ma_sound_seek_to_pcm_frame(sound, 0);
    */

    /**
     * Stop with a fade effect. Loop, if any, will be disabled.
     *
     * @param soundAddress native address to sound object
     */
    public void stopSound(long soundAddress, int milliseconds) {
        jniStopSoundWithFade(soundAddress, milliseconds);
    }

    private native void jniStopSoundWithFade(long soundAddress, int milliseconds); /*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_looping(sound, MA_FALSE);
        ma_sound_stop_with_fade_in_milliseconds(sound, milliseconds);
    */

    /**
     * Check if a sound is playing
     *
     * @param soundAddress native address to sound object
     * @return true if sound is playing false otherwise
     */
    public boolean isSoundPlaying(long soundAddress) {
        return jniIsSoundPlaying(soundAddress);
    }

    private native boolean jniIsSoundPlaying(long soundAddress);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        return (jboolean) ma_sound_is_playing(sound);
    */

    /**
     * Check if a sound is at the end
     *
     * @param soundAddress native address to sound object
     * @return true if sound is at the end false otherwise
     */
    public boolean isSoundEnd(long soundAddress) {
        return jniIsSoundEnd(soundAddress);
    }

    private native boolean jniIsSoundEnd(long soundAddress);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        return (jboolean) ma_sound_at_end(sound);
    */

    /**
     * Check if a sound is looping
     *
     * @param soundAddress native address to sound object
     * @return true if sound is looping false otherwise
     */
    public boolean isSoundLooping(long soundAddress) {
        return jniIsSoundLooping(soundAddress);
    }

    private native boolean jniIsSoundLooping(long soundAddress);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        return (jboolean) ma_sound_is_looping(sound);
    */

    /**
     * Set where the sound should loop
     *
     * @param datasourceAddress native address to sound object
     * @param loopStart start of the loop, in PCM frames
     * @param loopEnd end of the loop, in PCM frames
     */
    public void setLoopInPCMFrames(long datasourceAddress, long loopStart, long loopEnd) {
        jniSetLoopInPCMFrames(datasourceAddress, loopStart, loopEnd);
    }

    private native void jniSetLoopInPCMFrames(long datasourceAddress, long loopStart, long loopEnd);/*
        ma_data_source* datasource = (ma_data_source*) datasourceAddress;
        ma_data_source_set_loop_point_in_pcm_frames(datasource, loopStart, loopEnd);
    */

    /**
     * Set if the sound should loop or not
     *
     * @param soundAddress native address to sound object
     * @param looping true if sound should loop
     */
    public void setSoundLooping(long soundAddress, boolean looping) {
        jniSetSoundLooping(soundAddress, looping);
    }

    private native void jniSetSoundLooping(long soundAddress, boolean looping);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_looping(sound, looping ? MA_TRUE : MA_FALSE);
    */

    /**
     * By default sounds will be spatialized based on the closest listener. If a sound should always be spatialized
     * relative to a specific listener it can be pinned to one
     *
     * @param soundAddress native address to sound object
     * @param listenerIndex index of the pinned listener
     */
    public void setSoundPinnedListenerIndex(long soundAddress, int listenerIndex) {
        jniSetSoundPinnedListenerIndex(soundAddress, listenerIndex);
    }

    private native void jniSetSoundPinnedListenerIndex(long soundAddress, int listenerIndex);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_pinned_listener_index(sound, listenerIndex);
    */

    /**
     * Set sound volume.
     *
     * @param soundAddress native address to sound object
     * @param volume 0 for silence, 1 for default volume, greater than 1 lauder
     */
    public void setSoundVolume(long soundAddress, float volume) {
        jniSetSoundVolume(soundAddress, volume);
    }

    private native void jniSetSoundVolume(long soundAddress, float volume);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_volume(sound, volume);
    */

    /**
     * Get sound volume.
     *
     * @param soundAddress native address to sound object
     */
    public float getSoundVolume(long soundAddress) {
        return jniGetSoundVolume(soundAddress);
    }

    private native float jniGetSoundVolume(long soundAddress);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        return ma_sound_get_volume(sound);
    */

    /**
     * Get sound fade volume.
     *
     * @param soundAddress native address to sound object
     */
    public float getSoundFadeVolume(long soundAddress) {
        return jniGetSoundFadeVolume(soundAddress);
    }

    private native float jniGetSoundFadeVolume(long soundAddress);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        return ma_sound_get_current_fade_volume(sound);
    */

    /**
     * Control Sound Pitch A larger value will result in a higher pitch. The pitch must be greater than 0.
     *
     * @param soundAddress native address to sound object
     * @param pitch value, 1 default
     */
    public void setSoundPitch(long soundAddress, float pitch) {
        if (pitch <= 0) throw new IllegalArgumentException("Pitch must be > 0");
        jniSetSoundPitch(soundAddress, pitch);
    }

    private native void jniSetSoundPitch(long soundAddress, float pitch);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_pitch(sound, pitch);
    */

    /**
     * Setting the pan to 0 will result in an unpanned sound. Setting it to -1 will shift everything to the left, whereas
     * +1 will shift it to the right.
     *
     * @param soundAddress native address to sound object
     * @param pan value in the range [-1, 1]
     */
    public void setSoundPan(long soundAddress, float pan) {
        jniSetSoundPan(soundAddress, pan);
    }

    private native void jniSetSoundPan(long soundAddress, float pan);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_pan(sound, pan);
    */

    /**
     * Enable or disable sound spatialization effects.
     *
     * @param soundAddress native address to sound object
     * @param spatial true by default
     */
    public void setSoundSpatialization(long soundAddress, boolean spatial) {
        jniSetSoundSpatialization(soundAddress, spatial);
    }

    private native void jniSetSoundSpatialization(long soundAddress, boolean spatial);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_spatialization_enabled(sound, spatial ? MA_TRUE : MA_FALSE);
    */

    /**
     * Sounds have a position for 3D Spatialization. By default, the position of a sound is in absolute space or
     * relative to its listener see {@link #setSoundPositioning(long, MAPositioning)}
     *
     * @param soundAddress soundAddress native address to sound object
     * @param x position
     * @param y position
     * @param z position
     */
    public void setSoundPosition(long soundAddress, float x, float y, float z) {
        jniSetSoundPosition(soundAddress, x, y, z);
    }

    private native void jniSetSoundPosition(long soundAddress, float x, float y, float z);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_position(sound, x, y, z);
    */

    /**
     * Sounds have a direction for 3D Spatialization.
     *
     * @param soundAddress soundAddress native address to sound object
     * @param forwardX direction
     * @param forwardY direction
     * @param forwardZ direction
     */
    public void setSoundDirection(long soundAddress, float forwardX, float forwardY, float forwardZ) {
        jniSetSoundDirection(soundAddress, forwardX, forwardY, forwardZ);
    }

    private native void jniSetSoundDirection(long soundAddress, float forwardX, float forwardY, float forwardZ);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_direction(sound, forwardX, forwardY, forwardZ);
    */

    /**
     * Sound's also have a cone for controlling directional attenuation. This works exactly the same as
     * listeners
     *
     * @param soundAddress soundAddress native address to sound object
     * @param innerAngleInRadians inner angle in radiance
     * @param outerAngleInRadians outer angle in radiance
     * @param outerGain outer gain
     */
    public void setSoundCone(long soundAddress, float innerAngleInRadians, float outerAngleInRadians, float outerGain) {
        jniSetSoundCone(soundAddress, innerAngleInRadians, outerAngleInRadians, outerGain);
    }

    private native void jniSetSoundCone(long soundAddress, float innerAngleInRadians, float outerAngleInRadians, float outerGain);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_cone(sound, innerAngleInRadians, outerAngleInRadians, outerGain);
    */

    /**
     * The velocity of a sound is used for doppler effect.
     *
     * @param soundAddress soundAddress native address to sound object
     * @param velocityX doppler velocity on x-axis
     * @param velocityY doppler velocity on y-axis
     * @param velocityZ doppler velocity on z-axis
     */
    public void setSoundVelocity(long soundAddress, float velocityX, float velocityY, float velocityZ) {
        jniSetSoundVelocity(soundAddress, velocityX, velocityY, velocityZ);
    }

    private native void jniSetSoundVelocity(long soundAddress, float velocityX, float velocityY, float velocityZ);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_velocity(sound, velocityX, velocityY, velocityZ);
    */

    /**
     * The engine supports different attenuation models which can be configured on a per-sound basis.
     *
     * @param soundAddress soundAddress native address to sound object
     * @param maAttenuationModel set pre defined attenuation model
     */
    public void setSoundAttenuationModel(long soundAddress, MAAttenuationModel maAttenuationModel) {
        jniSetSoundAttenuationModel(soundAddress, maAttenuationModel.code);
    }

    private native void jniSetSoundAttenuationModel(long soundAddress, int maAttenuationModel);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        switch (maAttenuationModel) {
            case 0:
                ma_sound_set_attenuation_model(sound, ma_attenuation_model_none);
                break;
            case 1:
                ma_sound_set_attenuation_model(sound, ma_attenuation_model_inverse);
                break;
            case 2:
                ma_sound_set_attenuation_model(sound, ma_attenuation_model_linear);
                break;
            case 3:
                ma_sound_set_attenuation_model(sound, ma_attenuation_model_exponential);
                break;
        }
    */

    /**
     * Sounds have a position. By default, the position of a sound is in absolute space,
     * but it can be changed to be relative to a listener.
     *
     * @param soundAddress soundAddress native address to sound object
     * @param maPositioning type of coordinates position
     */
    public void setSoundPositioning(long soundAddress, MAPositioning maPositioning) {
        jniSetSoundPositioning(soundAddress, maPositioning.code);
    }

    private native void jniSetSoundPositioning(long soundAddress, int maPositioning);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        switch (maPositioning) {
            case 0:
                ma_sound_set_positioning(sound, ma_positioning_absolute);
                break;
            case 1:
                ma_sound_set_positioning(sound, ma_positioning_relative);
                break;
        }
    */

    /**
     * To control how quickly a sound rolls off as it moves away from the listener, rolloff needs to be configured
     *
     * @param soundAddress soundAddress native address to sound object
     * @param rolloff value of the rolloff effect
     */
    public void setSoundRolloff(long soundAddress, float rolloff) {
        jniSetSoundRolloff(soundAddress, rolloff);
    }

    private native void jniSetSoundRolloff(long soundAddress, float rolloff);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_rolloff(sound, rolloff);
    */

    /**
     * Set the minimum and maximum gain to apply from spatialization.
     *
     * @param soundAddress soundAddress native address to sound object
     * @param minGain minimum gain to apply
     * @param maxGain maximum gain to apply
     */
    public void setSoundGainRange(long soundAddress, float minGain, float maxGain) {
        jniSetSoundGainRange(soundAddress, minGain, maxGain);
    }

    private native void jniSetSoundGainRange(long soundAddress, float minGain, float maxGain);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_min_gain(sound, minGain);
        ma_sound_set_max_gain(sound, maxGain);
    */

    /**
     * Likewise, in the calculation of attenuation, you can control the minimum and maximum distances for
     * the attenuation calculation. This is useful if you want to ensure sounds don't drop below a certain
     * volume after the listener moves further away and to have sounds play a maximum volume when the
     * listener is within a certain distance.
     *
     * @param soundAddress soundAddress native address to sound object
     * @param minDistance minimum distance
     * @param maxDistance maximum distance
     */
    public void setSoundDistanceRange(long soundAddress, float minDistance, float maxDistance) {
        jniSetSoundDistanceRange(soundAddress, minDistance, maxDistance);
    }

    private native void jniSetSoundDistanceRange(long soundAddress, float minDistance, float maxDistance);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_min_distance(sound, minDistance);
        ma_sound_set_max_distance(sound, maxDistance);
    */

    /**
     * The engine's spatialization system supports doppler effect. The doppler factor can be configure on
     * a per-sound basis
     *
     * @param soundAddress soundAddress native address to sound object
     * @param dopplerFactor doppler factor
     */
    public void setSoundDopplerFactor(long soundAddress, float dopplerFactor) {
        jniSetSoundDopplerFactor(soundAddress, dopplerFactor);
    }

    private native void jniSetSoundDopplerFactor(long soundAddress, float dopplerFactor);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_doppler_factor(sound, dopplerFactor);
    */

    /**
     * Set current audio playing position in seconds.
     *
     * @param soundAddress soundAddress native address to sound object
     * @param seconds to seek the audio track
     */
    public void seekSoundTo(long soundAddress, float seconds) {
        jniSeekSoundTo(soundAddress, seconds);
    }

    private native void jniSeekSoundTo(long soundAddress, float seconds);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_seek_to_second(sound, seconds);
    */

    /**
     * Smoothly fade audio volume between two values.
     *
     * @param soundAddress soundAddress native address to sound object
     * @param start starting volume (use -1 for current volume)
     * @param end ending volume (use -1 for current volume)
     * @param milliseconds fade duration in milliseconds
     */
    public void soundFade(long soundAddress, float start, float end, float milliseconds) {
        jniSoundFade(soundAddress, start, end, milliseconds);
    }

    private native void jniSoundFade(long soundAddress, float start, float end, float milliseconds);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_sound_set_fade_in_milliseconds(sound, start, end, milliseconds);
    */

    /**
     * Get current sound cursor position.
     *
     * @param soundAddress soundAddress native address to sound object
     * @return cursor position in seconds
     */
    public float getSoundCursorPosition(long soundAddress) {
        float position = jniGetSoundCursorPosition(soundAddress);
        if (MAResult.checkErrors(position)) {
            throw new MiniAudioException("Error while getting sound position", (int) position);
        }
        return position;
    }

    private native float jniGetSoundCursorPosition(long soundAddress);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        float cursor = 0;
        ma_result res = ma_sound_get_cursor_in_seconds(sound, &cursor);
        if (res != MA_SUCCESS) return res;
        return cursor;
    */

    /**
     * Get current sound cursor position.
     *
     * @param soundAddress soundAddress native address to sound object
     * @return cursor position in PCM frames
     */
    public int getSoundCursorPCMPosition(long soundAddress) {
        int position = jniGetSoundCursorPCMPosition(soundAddress);
        if (MAResult.checkErrors(position)) {
            throw new MiniAudioException("Error while getting sound PCM position", (int) position);
        }
        return position;
    }

    private native int jniGetSoundCursorPCMPosition(long soundAddress);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        ma_uint64 cursor = 0;
        ma_result res = ma_sound_get_cursor_in_pcm_frames(sound, &cursor);
        if (res != MA_SUCCESS) return res;
        return cursor;
    */

    /**
     * Get total length of the sound.
     *
     * @param soundAddress soundAddress native address to sound object
     * @return sound length in seconds
     */
    public float getSoundLength(long soundAddress) {
        float length = jniGetSoundLength(soundAddress);
        if (MAResult.checkErrors(length)) {
            throw new MiniAudioException("Error while getting sound length", (int) length);
        }
        return length;
    }

    private native float jniGetSoundLength(long soundAddress);/*
        ma_sound* sound = (ma_sound*) soundAddress;
        float length = 0;
        ma_result res = ma_sound_get_length_in_seconds(sound, &length);
        if (res != MA_SUCCESS) return res;
        return length;
     */

    private native long jniGetOutputEndpoint(long graphAddress);/*
        ma_engine* g_engine = (ma_engine*) graphAddress;
        return (jlong) ma_engine_get_endpoint(g_engine);
    */

    /**
     * Connect two nodes into the graph node effects system.
     *
     * @param firstNode left node of the link
     * @param busIndex output bus index of the left node
     * @param secondNode right node of the link
     * @param secondBusIndex input bus index of the right node
     */
    public void attachOutputBus(MANode firstNode, int busIndex, MANode secondNode, int secondBusIndex) {
        int res = jniAttachOutputBus(firstNode.address, busIndex, secondNode.address, secondBusIndex);
        if (res != MAResult.MA_SUCCESS)
            throw new MiniAudioException("Could not attach nodes", res);
    }

    private native int jniAttachOutputBus(long firstNode, int busIndex, long secondNode, int secondBusIndex);/*
        ma_node* pNode = (ma_node*) firstNode;
        ma_node* pOtherNode = (ma_node*) secondNode;
        return ma_node_attach_output_bus(pNode, busIndex, pOtherNode, secondBusIndex);
    */

    /**
     * Detach a specific output bus from the node in effects graph. If you want to just move the output bus from
     * one attachment to another, you do not need to detach first. You can just call {@link #attachOutputBus} and it'll
     * deal with it for you.
     *
     * @param node node to be detached
     * @param busIndex output bus index of the node
     */
    public void detachOutputBus(MANode node, int busIndex) {
        int res = jniDetachOutputBus(node.address, busIndex);
        if (res != MAResult.MA_SUCCESS)
            throw new MiniAudioException("Could not detach node", res);
    }

    private native int jniDetachOutputBus(long node, int busIndex);/*
        ma_node* pNode = (ma_node*) node;
        return ma_node_detach_output_bus(pNode, busIndex);
    */

    /**
     * The volume of an output bus can be configured on a per-bus basis.
     *
     * @param node node to be modified
     * @param busIndex output bus index of the node
     * @param volume of the bus
     */
    public void setOutputBusVolume(MANode node, int busIndex, float volume) {
        int res = jniSetOutputBusVolume(node.address, busIndex, volume);
        if (res != MAResult.MA_SUCCESS)
            throw new MiniAudioException("Could not set output bus volume", res);
    }

    private native int jniSetOutputBusVolume(long node, int busIndex, float volume);/*
        ma_node* pNode = (ma_node*) node;
        return ma_node_set_output_bus_volume(pNode, busIndex, volume);
    */

    /**
     * Attach a node graph to the main engine audio output.
     *
     * @param node to be attached to the engine output
     * @param busIndex index of the input Node
     */
    public void attachToEngineOutput(MANode node, int busIndex) {
        if (busIndex >= node.getSupportedOutputs())
            throw new IllegalArgumentException("Wrong output bus number, the node support up to " + node.getSupportedOutputs() + " buses.");

        int res = jniAttachOutputBus(node.address, busIndex, jniGetOutputEndpoint(engineAddress), 0);
        if (res != MAResult.MA_SUCCESS)
            throw new MiniAudioException("Could not attach node to graph output", res);
    }

    /*JNI
        // An audio buffer is a single ma_malloc block: the ma_audio_buffer struct followed by its interleaved float
        // PCM data (buffer + 1), so ma_free(buffer) releases everything. sizeof(ma_audio_buffer) is a multiple of the
        // struct alignment, so floats right after it are aligned.

        // Max frames of an audio buffer: Java indexes samples with int and the whole block must fit in size_t
        static ma_uint64 jni_audio_buffer_max_frames(ma_uint32 channels) {
            ma_uint64 maxSamples = 0x7FFFFFFF;
            ma_uint64 maxBytes = (ma_uint64) MA_SIZE_MAX - sizeof(ma_audio_buffer);
            if (maxSamples > maxBytes / sizeof(float)) maxSamples = maxBytes / sizeof(float);
            return maxSamples / channels;
        }
    */

    /**
     * Create a new Audio Buffer with a zeroed data buffer to store raw PCM data (interleaved 32-bit float).
     *
     * @param frameCount buffer length in PCM frames
     * @param channels how many channels
     * @return {@link MAAudioBuffer} that can be used for create a new Sound with {@link #createSound(MADataSource)}
     */
    public MAAudioBuffer createAudioBuffer(int frameCount, int channels) {
        if (frameCount <= 0 || channels <= 0)
            throw new IllegalArgumentException("Invalid audio buffer: frameCount " + frameCount + ", channels " + channels + ".");
        return new MAAudioBuffer(jniCreateAudioBuffer(frameCount, channels), this);
    }

    private native long jniCreateAudioBuffer(int frameCount, int channels);/*
        if ((ma_uint64) frameCount > jni_audio_buffer_max_frames((ma_uint32) channels)) return MA_TOO_BIG;

        // Fits in size_t, checked above
        size_t dataSize = (size_t) frameCount * (size_t) channels * sizeof(float);
        ma_audio_buffer* buffer = (ma_audio_buffer*) ma_malloc(sizeof(ma_audio_buffer) + dataSize, NULL);
        if (buffer == NULL) return MA_OUT_OF_MEMORY;
        memset(buffer + 1, 0, dataSize);

        ma_audio_buffer_config config = ma_audio_buffer_config_init(ma_format_f32, (ma_uint32) channels, (ma_uint64) frameCount, buffer + 1, NULL);
        ma_result result = ma_audio_buffer_init(&config, buffer);
        if (result != MA_SUCCESS) {
            ma_free(buffer, NULL);
            return (jlong) result;
        }

        return (jlong) buffer;
    */

    /**
     * Create a new {@link MASound} from an arbitrary {@link MADataSource}.
     *
     * @param dataSource source of the audio data
     * @return {@link MASound} object ready to be used
     */
    public MASound createSound(MADataSource dataSource) {
        return createSound(dataSource, (short) 0, null);
    }

    /**
     * Create a new {@link MASound} from an arbitrary {@link MADataSource}.
     *
     * @param dataSource source of the audio data
     * @param flags flags for audio loading
     * @param group where sound should be attached, can be null
     * @return {@link MASound} object ready to be used
     */
    public MASound createSound(MADataSource dataSource, short flags, MAGroup group) {
        return new MASound(jniCreateSoundFromDataSource(dataSource.address, flags, group == null ? -1 : group.address), this);
    }

    private native long jniCreateSoundFromDataSource(long dataSource, short flags, long group);/*
        ma_sound_group* pGroup = group == -1 ? NULL : (ma_sound_group*) group;
        ma_data_source* source = (ma_data_source*) dataSource;
        ma_sound* sound = (ma_sound*) ma_malloc(sizeof(ma_sound), NULL);
        ma_result result = ma_sound_init_from_data_source(&engine, source, flags, pGroup, sound);
        if (result != MA_SUCCESS) {
            ma_free(sound, NULL);
            return (jlong) result;
        }
        return (jlong) sound;
    */

    /**
     * Create a new waveform object to generate Sine, Square, Triangle and Sawtooth waves
     *
     * @param channels number of channels, usually 2
     * @param type {@link MAWaveformType} of the wave
     * @param amplitude amplitude of the wave
     * @param frequency frequency of the wave
     * @return new {@link  MAWaveform} object
     */
    public MAWaveform createWaveform(int channels, MAWaveformType type, double amplitude, double frequency) {
        return new MAWaveform(jniCreateWaveform(channels, type.code, amplitude, frequency), this);
    }

    private native long jniCreateWaveform(int channels, int type, double amplitude, double frequency);/*
        ma_uint32 sampleRate = ma_engine_get_sample_rate(&engine);
        ma_waveform_type waveType;
        switch(type) {
            case 0:
                waveType = ma_waveform_type_sine;
                break;
            case 1:
                waveType = ma_waveform_type_square;
                break;
            case 2:
                waveType = ma_waveform_type_triangle;
                break;
            case 3:
                waveType = ma_waveform_type_sawtooth;
                break;
            default:
                waveType = ma_waveform_type_sine;
        }

        ma_waveform_config config = ma_waveform_config_init(ma_format_f32, channels, sampleRate, waveType, amplitude, frequency);

        ma_waveform* waveform = (ma_waveform*) ma_malloc(sizeof(ma_waveform), NULL);
        ma_result result = ma_waveform_init(&config, waveform);
        if (result != MA_SUCCESS) {
            free(waveform);
            return (jlong) result;
        }

        return (jlong) waveform;
    */

    /**
     * Change waveform amplitude dynamically.
     *
     * @param waveformAddress native address to waveform object
     * @param amplitude amplitude of the wave
     */
    public void setWaveformAmplitude(long waveformAddress, double amplitude) {
        jniSetWaveformAmplitude(waveformAddress, amplitude);
    }

    private native void jniSetWaveformAmplitude(long waveformAddress, double amplitude);/*
        ma_waveform* waveform = (ma_waveform*) waveformAddress;
        ma_waveform_set_amplitude(waveform, amplitude);
    */

    /**
     * Change waveform frequency dynamically.
     *
     * @param waveformAddress native address to waveform object
     * @param frequency frequency of the wave
     */
    public void setWaveformFrequency(long waveformAddress, double frequency) {
        jniSetWaveformFrequency(waveformAddress, frequency);
    }

    private native void jniSetWaveformFrequency(long waveformAddress, double frequency);/*
        ma_waveform* waveform = (ma_waveform*) waveformAddress;
        ma_waveform_set_frequency(waveform, frequency);
    */

    /**
     * Change waveform type dynamically.
     *
     * @param waveformAddress native address to waveform object
     * @param type {@link MAWaveformType} of the wave
     */
    public void setWaveformType(long waveformAddress, MAWaveformType type) {
        jniSetWaveformType(waveformAddress, type.code);
    }

    private native void jniSetWaveformType(long waveformAddress, int type);/*
        ma_waveform* waveform = (ma_waveform*) waveformAddress;
        ma_waveform_type waveType;
        switch(type) {
            case 0:
                waveType = ma_waveform_type_sine;
                break;
            case 1:
                waveType = ma_waveform_type_square;
                break;
            case 2:
                waveType = ma_waveform_type_triangle;
                break;
            case 3:
                waveType = ma_waveform_type_sawtooth;
                break;
            default:
                waveType = ma_waveform_type_sine;
        }
        ma_waveform_set_type(waveform, waveType);
    */

    /**
     * Free waveform memory. Use when not needed.
     *
     * @param waveformAddress native address to waveform object
     */
    public void disposeWaveform(long waveformAddress) {
        jniDisposeWaveform(waveformAddress);
    }

    private native void jniDisposeWaveform(long waveformAddress); /*
        ma_waveform* waveform = (ma_waveform*) waveformAddress;
        ma_waveform_uninit(waveform);
        ma_free(waveform, NULL);
    */

    /**
     * Creates a new Noise object. The noise API uses simple LCG random number generation. It supports a custom seed
     * which is useful for things like automated testing requiring reproducibility. Setting the seed to zero will
     * default to MA_DEFAULT_LCG_SEED.
     *
     * @param channels number of channels, usually 2
     * @param type {@link MANoiseType} of the wave
     * @param seed random seed or 0 for default LCG Seed
     * @param amplitude amplitude of the wave
     * @return new {@link  MANoise} object
     */
    public MANoise createNoise(int channels, MANoiseType type, int seed, double amplitude) {
        return new MANoise(jniCreateNoise(channels, type.code, seed, amplitude), this);
    }

    private native long jniCreateNoise(int channels, int type, int seed, double amplitude);/*
        ma_noise_type noiseType;
        switch(type) {
            case 0:
                noiseType = ma_noise_type_white;
                break;
            case 1:
                noiseType = ma_noise_type_pink;
                break;
            case 2:
                noiseType = ma_noise_type_brownian;
                break;
            default:
                noiseType = ma_noise_type_white;
        }

        ma_noise_config config = ma_noise_config_init(ma_format_f32, channels, noiseType, seed, amplitude);

        ma_noise* noise = (ma_noise*) ma_malloc(sizeof(ma_noise), NULL);
        ma_result result = ma_noise_init(&config, NULL, noise);
        if (result != MA_SUCCESS) {
            free(noise);
            return (jlong) result;
        }

        return (jlong) noise;
    */

    /**
     * Free noise memory. Use when not needed.
     *
     * @param noiseAddress native address to noise object
     */
    public void disposeNoise(long noiseAddress) {
        jniDisposeNoise(noiseAddress);
    }

    private native void jniDisposeNoise(long noiseAddress); /*
        ma_noise* noise = (ma_noise*) noiseAddress;
        ma_noise_uninit(noise, NULL);
        ma_free(noise, NULL);
    */

    /**
     * Create a new sound group to manage multiple sounds together.
     *
     * @return {@link MAGroup} object
     */
    public MAGroup createGroup() {
        return createGroup((short) 0, null);
    }

    /**
     * Create a new sound group to manage multiple sounds together.
     *
     * @param flags group customizations using {@link games.rednblack.miniaudio.MASound.Flags}
     * @param parentGroup parent group
     * @return {@link MAGroup} object
     */
    public MAGroup createGroup(short flags, MAGroup parentGroup) {
        return new MAGroup(jniCreateGroup(flags, parentGroup == null ? -1 : parentGroup.address), this);
    }

    private native long jniCreateGroup(short flags, long parentGroup);/*
        ma_sound_group* pParentGroup = parentGroup == -1 ? NULL : (ma_sound_group*) parentGroup;
        ma_sound_group* group = (ma_sound_group*) ma_malloc(sizeof(ma_sound_group), NULL);
        ma_result result = ma_sound_group_init(&engine, flags, pParentGroup, group);
        if (result != MA_SUCCESS) {
            free(group);
            return (jlong) result;
        }

        return (jlong) group;
    */

    /**
     * Free group memory. Use when not needed.
     *
     * @param groupAddress native address to group object
     */
    public void disposeGroup(long groupAddress) {
        jniDisposeGroup(groupAddress);
    }

    private native void jniDisposeGroup(long groupAddress); /*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_uninit(group);
        ma_free(group, NULL);
    */

    /**
     * Play or resume sound group.
     *
     * @param groupAddress native address to group object
     */
    public void playGroup(long groupAddress) {
        jniPlayGroup(groupAddress);
    }

    private native void jniPlayGroup(long groupAddress); /*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_start(group);
    */

    /**
     * Stop sound group.
     *
     * @param groupAddress native address to group object
     */
    public void stopGroup(long groupAddress) {
        jniStopGroup(groupAddress);
    }

    private native void jniStopGroup(long groupAddress); /*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_stop(group);
    */

    /**
     * Set sound group volume.
     *
     * @param groupAddress native address to group object
     * @param volume 0 for silence, 1 for default volume, greater than 1 lauder
     */
    public void setGroupVolume(long groupAddress, float volume) {
        jniSetGroupVolume(groupAddress, volume);
    }

    private native void jniSetGroupVolume(long groupAddress, float volume);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_volume(group, volume);
    */

    /**
     * Get sound group volume.
     *
     * @param groupAddress native address to group object
     */
    public float getSoundGroupVolume(long groupAddress) {
        return jniGetSoundGroupVolume(groupAddress);
    }

    private native float jniGetSoundGroupVolume(long groupAddress);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        return ma_sound_group_get_volume(group);
    */

    /**
     * Get sound group fade volume.
     *
     * @param groupAddress native address to group object
     */
    public float getSoundGroupFadeVolume(long groupAddress) {
        return jniGetSoundGroupFadeVolume(groupAddress);
    }

    private native float jniGetSoundGroupFadeVolume(long groupAddress);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        return ma_sound_group_get_current_fade_volume(group);
    */

    /**
     * Control Sound Group Pitch A larger value will result in a higher pitch. The pitch must be greater than 0.
     *
     * @param groupAddress native address to group object
     * @param pitch value, 1 default
     */
    public void setGroupPitch(long groupAddress, float pitch) {
        if (pitch <= 0) throw new IllegalArgumentException("Pitch must be > 0");
        jniSetGroupPitch(groupAddress, pitch);
    }

    private native void jniSetGroupPitch(long groupAddress, float pitch);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_pitch(group, pitch);
    */

    /**
     * Setting the pan to 0 will result in an unpanned sound. Setting it to -1 will shift everything to the left, whereas
     * +1 will shift it to the right.
     *
     * @param groupAddress native address to group object
     * @param pan value in the range [-1, 1]
     */
    public void setGroupPan(long groupAddress, float pan) {
        jniSetGroupPan(groupAddress, pan);
    }

    private native void jniSetGroupPan(long groupAddress, float pan);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_pan(group, pan);
    */

    /**
     * Enable or disable sound spatialization effects.
     *
     * @param groupAddress native address to group object
     * @param spatial true by default
     */
    public void setGroupSpatialization(long groupAddress, boolean spatial) {
        jniSetGroupSpatialization(groupAddress, spatial);
    }

    private native void jniSetGroupSpatialization(long groupAddress, boolean spatial);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_spatialization_enabled(group, spatial ? MA_TRUE : MA_FALSE);
    */

    /**
     * By default, groups will be spatialized based on the closest listener. If a group should always be spatialized
     * relative to a specific listener it can be pinned to one
     *
     * @param groupAddress native address to group object
     * @param listenerIndex index of the pinned listener
     */
    public void setGroupPinnedListenerIndex(long groupAddress, int listenerIndex) {
        jniSetGroupPinnedListenerIndex(groupAddress, listenerIndex);
    }

    private native void jniSetGroupPinnedListenerIndex(long groupAddress, int listenerIndex);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_pinned_listener_index(group, listenerIndex);
    */

    /**
     * Groups have a position for 3D Spatialization. By default, the position of a group is in absolute space or
     * relative to its listener see {@link #setGroupPositioning(long, MAPositioning)}.
     *
     * @param groupAddress native address to group object
     * @param x position
     * @param y position
     * @param z position
     */
    public void setGroupPosition(long groupAddress, float x, float y, float z) {
        jniSetGroupPosition(groupAddress, x, y, z);
    }

    private native void jniSetGroupPosition(long groupAddress, float x, float y, float z);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_position(group, x, y, z);
    */

    /**
     * Groups have a direction for 3D Spatialization.
     *
     * @param groupAddress native address to group object
     * @param forwardX direction
     * @param forwardY direction
     * @param forwardZ direction
     */
    public void setGroupDirection(long groupAddress, float forwardX, float forwardY, float forwardZ) {
        jniSetGroupDirection(groupAddress, forwardX, forwardY, forwardZ);
    }

    private native void jniSetGroupDirection(long groupAddress, float forwardX, float forwardY, float forwardZ);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_direction(group, forwardX, forwardY, forwardZ);
    */

    /**
     * The velocity of a group is used for doppler effect.
     *
     * @param groupAddress native address to group object
     * @param velocityX doppler velocity on x-axis
     * @param velocityY doppler velocity on y-axis
     * @param velocityZ doppler velocity on z-axis
     */
    public void setGroupVelocity(long groupAddress, float velocityX, float velocityY, float velocityZ) {
        jniSetGroupVelocity(groupAddress, velocityX, velocityY, velocityZ);
    }

    private native void jniSetGroupVelocity(long groupAddress, float velocityX, float velocityY, float velocityZ);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_velocity(group, velocityX, velocityY, velocityZ);
    */

    /**
     * The engine supports different attenuation models which can be configured on a per-sound basis.
     *
     * @param groupAddress native address to group object
     * @param maAttenuationModel set pre defined attenuation model
     */
    public void setGroupAttenuationModel(long groupAddress, MAAttenuationModel maAttenuationModel) {
        jniSetGroupAttenuationModel(groupAddress, maAttenuationModel.code);
    }

    private native void jniSetGroupAttenuationModel(long groupAddress, int maAttenuationModel);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        switch (maAttenuationModel) {
            case 0:
                ma_sound_group_set_attenuation_model(group, ma_attenuation_model_none);
                break;
            case 1:
                ma_sound_group_set_attenuation_model(group, ma_attenuation_model_inverse);
                break;
            case 2:
                ma_sound_group_set_attenuation_model(group, ma_attenuation_model_linear);
                break;
            case 3:
                ma_sound_group_set_attenuation_model(group, ma_attenuation_model_exponential);
                break;
        }
    */

    /**
     * Groups have a position. By default, the position of a sound is in absolute space,
     * but it can be changed to be relative to a listener.
     *
     * @param groupAddress native address to group object
     * @param maPositioning type of coordinates position
     */
    public void setGroupPositioning(long groupAddress, MAPositioning maPositioning) {
        jniSetGroupPositioning(groupAddress, maPositioning.code);
    }

    private native void jniSetGroupPositioning(long groupAddress, int maPositioning);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        switch (maPositioning) {
            case 0:
                ma_sound_group_set_positioning(group, ma_positioning_absolute);
                break;
            case 1:
                ma_sound_group_set_positioning(group, ma_positioning_relative);
                break;
        }
    */

    /**
     * To control how quickly a group rolls off as it moves away from the listener, rolloff needs to be configured
     *
     * @param groupAddress native address to group object
     * @param rolloff value of the rolloff effect
     */
    public void setGroupRolloff(long groupAddress, float rolloff) {
        jniSetGroupRolloff(groupAddress, rolloff);
    }

    private native void jniSetGroupRolloff(long groupAddress, float rolloff);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_rolloff(group, rolloff);
    */

    /**
     * Set the minimum and maximum gain to apply from spatialization.
     *
     * @param groupAddress native address to group object
     * @param minGain minimum gain to apply
     * @param maxGain maximum gain to apply
     */
    public void setGroupGainRange(long groupAddress, float minGain, float maxGain) {
        jniSetGroupGainRange(groupAddress, minGain, maxGain);
    }

    private native void jniSetGroupGainRange(long groupAddress, float minGain, float maxGain);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_min_gain(group, minGain);
        ma_sound_group_set_max_gain(group, maxGain);
    */

    /**
     * Likewise, in the calculation of attenuation, you can control the minimum and maximum distances for
     * the attenuation calculation. This is useful if you want to ensure sounds don't drop below a certain
     * volume after the listener moves further away and to have sounds play a maximum volume when the
     * listener is within a certain distance.
     *
     * @param groupAddress native address to group object
     * @param minDistance minimum distance
     * @param maxDistance maximum distance
     */
    public void setGroupDistanceRange(long groupAddress, float minDistance, float maxDistance) {
        jniSetGroupDistanceRange(groupAddress, minDistance, maxDistance);
    }

    private native void jniSetGroupDistanceRange(long groupAddress, float minDistance, float maxDistance);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_min_distance(group, minDistance);
        ma_sound_group_set_max_distance(group, maxDistance);
    */

    /**
     * Groups also have a cone for controlling directional attenuation. This works exactly the same as
     * listeners
     *
     * @param groupAddress native address to group object
     * @param innerAngleInRadians inner angle in radiance
     * @param outerAngleInRadians outer angle in radiance
     * @param outerGain outer gain
     */
    public void setGroupCone(long groupAddress, float innerAngleInRadians, float outerAngleInRadians, float outerGain) {
        jniSetGroupCone(groupAddress, innerAngleInRadians, outerAngleInRadians, outerGain);
    }

    private native void jniSetGroupCone(long groupAddress, float innerAngleInRadians, float outerAngleInRadians, float outerGain);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_cone(group, innerAngleInRadians, outerAngleInRadians, outerGain);
    */

    /**
     * The engine's spatialization system supports doppler effect. The doppler factor can be configured on
     * a per-sound basis
     *
     * @param groupAddress native address to group object
     * @param dopplerFactor doppler factor
     */
    public void setGroupDopplerFactor(long groupAddress, float dopplerFactor) {
        jniSetGroupDopplerFactor(groupAddress, dopplerFactor);
    }

    private native void jniSetGroupDopplerFactor(long groupAddress, float dopplerFactor);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_doppler_factor(group, dopplerFactor);
    */

    /**
     * Smoothly fade group's volume between two values.
     *
     * @param groupAddress native address to group object
     * @param start starting volume (use -1 for current volume)
     * @param end ending volume (use -1 for current volume)
     * @param milliseconds fade duration in milliseconds
     */
    public void groupFade(long groupAddress, float start, float end, float milliseconds) {
        jniGroupFade(groupAddress, start, end, milliseconds);
    }

    private native void jniGroupFade(long groupAddress, float start, float end, float milliseconds);/*
        ma_sound_group* group = (ma_sound_group*) groupAddress;
        ma_sound_group_set_fade_in_milliseconds(group, start, end, milliseconds);
    */

    /**
     * Attach a listener to be notified when a sound is finished playing.
     * MASound must be created with {@link #createSound(String)}.
     *
     * NOTE: Listener is called on MiniAudio thread.
     *
     * @param endListener {@link MASoundEndListener}
     */
    // ---- Emscripten Polling API ----
    // On Emscripten, there's no JNI callback thread. Instead, Java must poll
    // the native event queue each frame to dispatch callbacks.
    // We use a "current event" pattern: jniPollNextEvent() dequeues one event
    // into a static slot, then jniGetEventXxx() reads its fields.
    // All methods return primitives (no JNI array/object creation needed).

    /*JNI
        #if defined(MA_EMSCRIPTEN)
        static Event* current_poll_event = NULL;
        #endif
    */

    /**
     * Start automatic event dispatching on Emscripten.
     * Events from the native queue are automatically dequeued and dispatched each frame
     * via requestAnimationFrame to JavaScript callbacks registered on Module._maCallbacks.
     * <p>
     * Required callbacks on Module._maCallbacks:
     * <ul>
     *   <li>onSoundEnd(soundAddr) — sound end notification</li>
     *   <li>onLog(level, message) — log message (level: 1=error, 2=warning, 3=info, 4=debug)</li>
     *   <li>onNotification(type) — device notification</li>
     *   <li>onVisualizer(nodeAddr, floatView, totalSamples, channels) — PCM visualizer data</li>
     * </ul>
     * On desktop/mobile platforms, this is a no-op (events are dispatched via a dedicated native thread).
     */
    public void startAutoDispatch() {
        jniStartAutoDispatch();
    }

    /**
     * Stop automatic event dispatching on Emscripten.
     * Remaining events in the queue are processed before stopping.
     * On desktop/mobile, this is a no-op.
     */
    public void stopAutoDispatch() {
        jniStopAutoDispatch();
    }

    private native void jniStartAutoDispatch();/*
        #if defined(MA_EMSCRIPTEN)
        if (!em_auto_dispatch_active) {
            em_auto_dispatch_active = 1;
            em_start_auto_dispatch();
        }
        #endif
    */

    private native void jniStopAutoDispatch();/*
        #if defined(MA_EMSCRIPTEN)
        if (em_auto_dispatch_active) {
            em_auto_dispatch_active = 0;
            em_stop_auto_dispatch();
            // Drain remaining events
            ma_em_process_events();
        }
        #endif
    */

    /**
     * Poll and dispatch native events from the lock-free queue.
     * On web/Emscripten, this must be called every frame (e.g., from render loop)
     * to process sound end callbacks, log messages, device notifications, and visualizer data.
     * Not needed if {@link #startAutoDispatch()} is active.
     * On desktop/mobile platforms, this is a no-op as events are dispatched via a dedicated native thread.
     */
    public void pollEvents() {
        while (jniPollNextEvent()) {
            int type = jniGetEventType();
            switch (type) {
                case 0:
                    on_native_sound_end(jniGetEventSoundAddress());
                    break;
                case 1:
                    int msgLen = jniGetEventLogMessageLength();
                    byte[] msgBuf = new byte[msgLen];
                    for (int b = 0; b < msgLen; b++) {
                        msgBuf[b] = (byte) jniGetEventLogMessageByte(b);
                    }
                    String msg;
                    try {
                        msg = new String(msgBuf, "UTF-8");
                    } catch (java.io.UnsupportedEncodingException e) {
                        msg = new String(msgBuf);
                    }
                    on_native_log(jniGetEventLogLevel(), msg);
                    break;
                case 2:
                    on_native_notification(jniGetEventNotificationType());
                    break;
                case 3:
                    int frameCount = jniGetEventFrameCount();
                    int channels = jniGetEventChannels();
                    int totalSamples = frameCount * channels;
                    if (visualizerBuffer == null || visualizerBuffer.length < totalSamples) {
                        visualizerBuffer = new float[totalSamples];
                    }
                    jniGetEventPcmBulk(visualizerBuffer, totalSamples);
                    on_native_visualizer(jniGetEventNodeAddress(), visualizerBuffer, totalSamples, channels);
                    break;
            }
            jniFreeCurrentEvent();
        }
    }

    /**
     * Dequeue the next event from the native queue into a static slot.
     * @return true if an event was dequeued, false if queue is empty
     */
    private native boolean jniPollNextEvent();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL) {
            // Previous event not freed — free it now to avoid leak
            ma_free(current_poll_event, NULL);
            current_poll_event = NULL;
        }
        Event* event;
        if (dequeue(lock_free_queue, &event) == 0) {
            current_poll_event = event;
            return 1;
        }
        return 0;
        #else
        return 0;
        #endif
    */

    private native int jniGetEventType();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL) return current_poll_event->type;
        #endif
        return -1;
    */

    private native long jniGetEventSoundAddress();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL) return (jlong) current_poll_event->sound;
        #endif
        return 0;
    */

    private native int jniGetEventNotificationType();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL) return (jint) current_poll_event->notificationType;
        #endif
        return 0;
    */

    private native int jniGetEventLogMessageLength();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL && current_poll_event->message != NULL)
            return (jint) strlen(current_poll_event->message);
        #endif
        return 0;
    */

    private native int jniGetEventLogMessageByte(int byteIndex);/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL && current_poll_event->message != NULL)
            return (jint)(unsigned char) current_poll_event->message[byteIndex];
        #endif
        return 0;
    */

    private native int jniGetEventLogLevel();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL) return (jint) current_poll_event->level;
        #endif
        return 0;
    */

    private native void jniGetEventPcmBulk(float[] buffer, int totalSamples);/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL && current_poll_event->pcmData != NULL)
            memcpy(buffer, current_poll_event->pcmData, totalSamples * sizeof(float));
        #endif
    */

    private native int jniGetEventFrameCount();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL) return (jint) current_poll_event->frameCount;
        #endif
        return 0;
    */

    private native int jniGetEventChannels();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL) return (jint) current_poll_event->channels;
        #endif
        return 0;
    */

    private native long jniGetEventNodeAddress();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL) return (jlong)(intptr_t) current_poll_event->nodeAddress;
        #endif
        return 0;
    */

    private native void jniFreeCurrentEvent();/*
        #if defined(MA_EMSCRIPTEN)
        if (current_poll_event != NULL) {
            ma_free(current_poll_event, NULL);
            current_poll_event = NULL;
        }
        #endif
    */

    public void setEndListener(MASoundEndListener endListener) {
        this.endListener = endListener;
    }

    public void on_native_sound_end(long soundAddress) {
        if (endListener != null) {
            endCallbackSound.setAddress(soundAddress);
            endListener.onSoundEnd(endCallbackSound);
        }
    }

    /**
     * Set a custom log callback function. If null, default libGDX logging will be used.
     *
     * @param logCallback {@link MALogCallback} custom log callback
     */
    public void setLogCallback(MALogCallback logCallback) {
        this.logCallback = logCallback;
    }

    public void on_native_log(int level, String message) {
        if (logCallback != null) {
            logCallback.onLog(MALogLevel.decode(level), message);
            return;
        }

        if (Gdx.app == null) return;

        switch (level) {
            case 1:
            case 2:
                Gdx.app.error(TAG, message);
                break;
            case 3:
                Gdx.app.log(TAG, message);
                break;
            case 4:
                Gdx.app.debug(TAG, message);
                break;
        }
    }

    /**
     * Set a listener to be notified when the device change its state, i.e. when an interruption begins.
     *
     * @param deviceNotificationListener {@link MADeviceNotificationListener}
     */
    public void setDeviceNotificationListener(MADeviceNotificationListener deviceNotificationListener) {
        this.deviceNotificationListener = deviceNotificationListener;
    }

    public void on_native_notification(int type) {
        if (deviceNotificationListener != null) {
            deviceNotificationListener.onNotification(MADeviceNotificationType.decode(type));
        }
    }

    public void registerVisualizerNode(MAVisualizerNode node) {
        visualizerNodes.put(node.getAddress(), node);
    }

    public void unregisterVisualizerNode(MAVisualizerNode node) {
        visualizerNodes.remove(node.getAddress());
    }

    public void on_native_visualizer(long nodeAddress, float[] pcmData, int totalSamples, int channels) {
        MAVisualizerNode node = visualizerNodes.get(nodeAddress);
        if (node != null) {
            node.deliverPcmData(pcmData, totalSamples, channels);
        }
    }

    /*JNI
        // Decoders read files through the same VFS and decoding backends used by sounds
        static ma_decoder_config jni_decoder_config(jint channels, jint sampleRate) {
            ma_decoder_config config = ma_decoder_config_init(ma_format_f32, (ma_uint32) channels, (ma_uint32) sampleRate);
            config.ppCustomBackendVTables = resourceManager.config.ppCustomDecodingBackendVTables;
            config.customBackendCount     = resourceManager.config.customDecodingBackendCount;
            config.pCustomBackendUserData = resourceManager.config.pCustomDecodingBackendUserData;
            return config;
        }
    */

    /**
     * Decode a bytes array into a {@link MAAudioBuffer} using MiniAudio's decoder, useful when there's no direct access
     * to files. Data is decoded at the engine sample rate, see {@link #getSampleRate()}.
     *
     * @param data bytes array input data
     * @param outputChannels how many channels (usually 2)
     * @return {@link MAAudioBuffer} with decoded data inside
     */
    public MAAudioBuffer decodeBytes(byte[] data, int outputChannels) {
        if (data.length == 0)
            throw new IllegalArgumentException("Data cannot be empty.");
        if (outputChannels <= 0)
            throw new IllegalArgumentException("Invalid output channels: " + outputChannels + ".");

        long address = jniDecodeBytes(data, data.length, outputChannels);
        if (address == MAResult.MA_NO_DATA_AVAILABLE) {
            throw new MiniAudioException("Could not decode any frame from data", (int) address);
        }
        if (MAResult.checkErrors(address)) {
            throw new MiniAudioException("Error while decoding byte array", (int) address);
        }
        return new MAAudioBuffer(address, this);
    }

    private native long jniDecodeBytes(byte[] data, int length, int outputChannels);/*
        if (!resourceManagerInitialized) return MA_INVALID_OPERATION;

        ma_uint32 channels = (ma_uint32) outputChannels;
        ma_decoder_config config = jni_decoder_config(outputChannels, (jint) ma_engine_get_sample_rate(&engine));
        ma_decoder decoder;
        ma_result result = ma_decoder_init_memory(data, (size_t) length, &config, &decoder);
        if (result != MA_SUCCESS) return (jlong) result;

        // Decode straight into the PCM data of the audio buffer block, growing it when full. The length reported by
        // the decoder, when known, sizes the block so that usually it's allocated only once.
        size_t bytesPerFrame = channels * sizeof(float);
        ma_uint64 maxFrames = jni_audio_buffer_max_frames(channels);
        ma_uint64 capacity = 4096;
        ma_uint64 expectedLength = 0;
        if (ma_decoder_get_length_in_pcm_frames(&decoder, &expectedLength) == MA_SUCCESS && expectedLength > 0) {
            // Margin over the expected length (an estimate when resampling), so the end is reached without growing
            capacity = expectedLength + 4096;
        }
        if (capacity > maxFrames) capacity = maxFrames;

        ma_audio_buffer* buffer = (ma_audio_buffer*) ma_malloc(sizeof(ma_audio_buffer) + (size_t) (capacity * bytesPerFrame), NULL);
        if (buffer == NULL && capacity > 4096) {
            // The expected length can be wrong (e.g. a corrupted header), start small instead
            capacity = 4096;
            if (capacity > maxFrames) capacity = maxFrames;
            buffer = (ma_audio_buffer*) ma_malloc(sizeof(ma_audio_buffer) + (size_t) (capacity * bytesPerFrame), NULL);
        }
        if (buffer == NULL) {
            ma_decoder_uninit(&decoder);
            return MA_OUT_OF_MEMORY;
        }

        ma_uint64 frameCount = 0;
        for (;;) {
            ma_uint64 framesToRead = capacity - frameCount;
            ma_uint64 framesRead = 0;
            ma_uint8* pFrames = (ma_uint8*) (buffer + 1) + (size_t) (frameCount * bytesPerFrame);
            result = ma_decoder_read_pcm_frames(&decoder, pFrames, framesToRead, &framesRead);
            frameCount += framesRead;

            // Same end condition of ma_decode_memory: a decoding error keeps the frames read so far
            if (result != MA_SUCCESS || framesRead < framesToRead) {
                result = MA_SUCCESS;
                break;
            }

            // Block full, double it
            if (capacity == maxFrames) {
                result = MA_TOO_BIG;
                break;
            }
            ma_uint64 newCapacity = capacity * 2 < maxFrames ? capacity * 2 : maxFrames;
            ma_audio_buffer* newBuffer = (ma_audio_buffer*) ma_realloc(buffer, sizeof(ma_audio_buffer) + (size_t) (newCapacity * bytesPerFrame), NULL);
            if (newBuffer == NULL) {
                result = MA_OUT_OF_MEMORY;
                break;
            }
            buffer = newBuffer;
            capacity = newCapacity;
        }
        ma_decoder_uninit(&decoder);

        if (result == MA_SUCCESS && frameCount == 0) result = MA_NO_DATA_AVAILABLE;
        if (result != MA_SUCCESS) {
            ma_free(buffer, NULL);
            return (jlong) result;
        }

        // Shrink the block to the decoded frames. The audio buffer is initialized only now since it points to its
        // own data, and realloc can move the block
        if (frameCount < capacity) {
            ma_audio_buffer* shrunkBuffer = (ma_audio_buffer*) ma_realloc(buffer, sizeof(ma_audio_buffer) + (size_t) (frameCount * bytesPerFrame), NULL);
            // On failure the bigger block is still valid
            if (shrunkBuffer != NULL) buffer = shrunkBuffer;
        }

        ma_audio_buffer_config bufferConfig = ma_audio_buffer_config_init(ma_format_f32, channels, frameCount, buffer + 1, NULL);
        result = ma_audio_buffer_init(&bufferConfig, buffer);
        if (result != MA_SUCCESS) {
            ma_free(buffer, NULL);
            return (jlong) result;
        }

        return (jlong) buffer;
    */

    /**
     * Create a {@link MADecoder} to read PCM frames from a file without playing it. Output keeps the file's native
     * channel count and sample rate.
     *
     * @param fileName path of the file relative to assets folder
     * @return {@link MADecoder} positioned at the start of the file
     */
    public MADecoder createDecoder(String fileName) {
        return createDecoder(fileName, 0, 0, false);
    }

    /**
     * Create a {@link MADecoder} to read PCM frames from a file without playing it.
     *
     * @param fileName path of the file relative to assets folder
     * @param channels output channel count, 0 to keep the file's native one
     * @param sampleRate output sample rate in Hz, 0 to keep the file's native one
     * @param external true if file needs to be read outside the `assets` directory (only for Android and iOS)
     * @return {@link MADecoder} positioned at the start of the file
     */
    public MADecoder createDecoder(String fileName, int channels, int sampleRate, boolean external) {
        if (channels < 0 || sampleRate < 0)
            throw new IllegalArgumentException("Invalid output format: channels " + channels + ", sample rate " + sampleRate + ".");
        if (external && Gdx.app.getType() == Application.ApplicationType.Android)
            fileName = MA_ANDROID_STORAGE_EXTERNAL_PREFIX + fileName;
        fileName = resolveDesktopPath(fileName, external);
        return new MADecoder(jniCreateDecoder(fileName, channels, sampleRate, external));
    }

    /**
     * Create a {@link MADecoder} to read PCM frames from an encoded bytes array, useful when there's no direct
     * access to files. Data is copied, so the array can be reused. Output keeps the native channel count and
     * sample rate.
     *
     * @param data bytes array of an encoded audio file
     * @return {@link MADecoder} positioned at the start of the data
     */
    public MADecoder createDecoder(byte[] data) {
        return createDecoder(data, 0, 0);
    }

    /**
     * Create a {@link MADecoder} to read PCM frames from an encoded bytes array, useful when there's no direct
     * access to files. Data is copied, so the array can be reused.
     *
     * @param data bytes array of an encoded audio file
     * @param channels output channel count, 0 to keep the native one
     * @param sampleRate output sample rate in Hz, 0 to keep the native one
     * @return {@link MADecoder} positioned at the start of the data
     */
    public MADecoder createDecoder(byte[] data, int channels, int sampleRate) {
        if (data.length == 0)
            throw new IllegalArgumentException("Data cannot be empty.");
        if (channels < 0 || sampleRate < 0)
            throw new IllegalArgumentException("Invalid output format: channels " + channels + ", sample rate " + sampleRate + ".");
        return new MADecoder(jniCreateDecoderFromMemory(data, data.length, channels, sampleRate));
    }

    private native long jniCreateDecoder(String fileName, int channels, int sampleRate, boolean external);/*
        if (!resourceManagerInitialized) return MA_INVALID_OPERATION;

        ma_decoder_config config = jni_decoder_config(channels, sampleRate);
        ma_vfs* pVFS = resourceManager.config.pVFS;

        ma_decoder* decoder = (ma_decoder*) ma_malloc(sizeof(ma_decoder), NULL);
        if (decoder == NULL) return MA_OUT_OF_MEMORY;

        #if defined(MA_APPLE_MOBILE)
            std::string cppStr = getBundlePath(fileName);
            ma_result result = ma_decoder_init_vfs(pVFS, external ? fileName : cppStr.c_str(), &config, decoder);
        #elif defined(MA_WIN32)
            // GetStringChars is not guaranteed to be null terminated
            jsize length = env->GetStringLength(obj_fileName);
            wchar_t* pFileNameW = (wchar_t*) ma_malloc((length + 1) * sizeof(wchar_t), NULL);
            if (pFileNameW == NULL) {
                ma_free(decoder, NULL);
                return MA_OUT_OF_MEMORY;
            }
            env->GetStringRegion(obj_fileName, 0, length, (jchar*) pFileNameW);
            pFileNameW[length] = L'\0';
            ma_result result = ma_decoder_init_vfs_w(pVFS, pFileNameW, &config, decoder);
            ma_free(pFileNameW, NULL);
        #else
            ma_result result = ma_decoder_init_vfs(pVFS, fileName, &config, decoder);
        #endif

        if (result != MA_SUCCESS) {
            ma_free(decoder, NULL);
            return (jlong) result;
        }
        return (jlong) decoder;
    */

    private native long jniCreateDecoderFromMemory(byte[] data, int length, int channels, int sampleRate);/*
        if (!resourceManagerInitialized) return MA_INVALID_OPERATION;

        ma_decoder_config config = jni_decoder_config(channels, sampleRate);

        ma_decoder* decoder = (ma_decoder*) ma_malloc(sizeof(ma_decoder) + (size_t) length, NULL);
        if (decoder == NULL) return MA_OUT_OF_MEMORY;
        void* pData = (ma_uint8*) decoder + sizeof(ma_decoder);
        memcpy(pData, data, (size_t) length);

        ma_result result = ma_decoder_init_memory(pData, (size_t) length, &config, decoder);
        if (result != MA_SUCCESS) {
            ma_free(decoder, NULL);
            return (jlong) result;
        }
        return (jlong) decoder;
    */
}
