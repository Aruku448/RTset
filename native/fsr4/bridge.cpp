#include "fsr411.h"
#include <jni.h>

extern "C" JNIEXPORT jlong JNICALL Java_com_rtest_client_fsr_LinuxFsr4_create(
    JNIEnv* env, jclass, jlong physical, jlong device, jstring path) {
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (!chars) return 0;
    jlong result = 0;
    try {
        result = reinterpret_cast<jlong>(new Fsr411::Upscaler(
            reinterpret_cast<VkPhysicalDevice>(physical), reinterpret_cast<VkDevice>(device), chars, false));
    } catch (...) {
        // Java falls back when the runtime cannot be initialized.
    }
    env->ReleaseStringUTFChars(path, chars);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_rtest_client_fsr_LinuxFsr4_record(
    JNIEnv* env, jclass, jlong handle, jlong cmd, jlongArray images,
    jint rw, jint rh, jint ow, jint oh, jfloat jitterX, jfloat jitterY,
    jboolean ultra, jboolean reset) {
    jlong resources[8];
    env->GetLongArrayRegion(images, 0, 8, resources);
    if (env->ExceptionCheck()) return nullptr;
    Fsr411::Frame frame{};
    frame.cmdbuf = reinterpret_cast<VkCommandBuffer>(cmd);
    auto image = [&](int offset, jint width, jint height) {
        return Fsr411::Image{reinterpret_cast<VkImage>(resources[offset]),
            reinterpret_cast<VkImageView>(resources[offset + 1]), uint32_t(width), uint32_t(height)};
    };
    frame.color = image(0, rw, rh);
    frame.depth = image(2, rw, rh);
    frame.motion = image(4, rw, rh);
    frame.output = image(6, ow, oh);
    frame.render_width = rw;
    frame.render_height = rh;
    frame.motion_scale[0] = float(rw);
    frame.motion_scale[1] = float(rh);
    frame.jitter[0] = jitterX;
    frame.jitter[1] = jitterY;
    frame.ultra_performance = ultra;
    frame.reset = reset;
    try {
        auto& upscaler = *reinterpret_cast<Fsr411::Upscaler*>(handle);
        return upscaler.Record(frame) ? nullptr : env->NewStringUTF(upscaler.Error().c_str());
    } catch (...) {
        return env->NewStringUTF("FSR 4 native dispatch failed");
    }
}

extern "C" JNIEXPORT void JNICALL Java_com_rtest_client_fsr_LinuxFsr4_destroy(
    JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<Fsr411::Upscaler*>(handle);
}
