#include <jni.h>
#include <atomic>
#include <limits>
#include "api/crypto/frame_encryptor_interface.h"
#include "api/crypto/frame_decryptor_interface.h"

namespace {
class Env {
public:
    explicit Env(JavaVM* vm) : vm_(vm) {
        if (vm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_EDETACHED)
            attached_ = vm_->AttachCurrentThread(&env, nullptr) == JNI_OK;
    }
    ~Env() { if (attached_) vm_->DetachCurrentThread(); }
    JNIEnv* env = nullptr;
private:
    JavaVM* vm_;
    bool attached_ = false;
};

template<class Interface>
class Transform : public Interface {
public:
    Transform(JavaVM* vm, jobject callback, jmethodID method) : vm_(vm), callback_(callback), method_(method) {}
    void AddRef() const override { refs_.fetch_add(1, std::memory_order_relaxed); }
    webrtc::RefCountReleaseStatus Release() const override {
        if (refs_.fetch_sub(1, std::memory_order_acq_rel) != 1)
            return webrtc::RefCountReleaseStatus::kOtherRefsRemained;
        delete this;
        return webrtc::RefCountReleaseStatus::kDroppedLastRef;
    }
protected:
    ~Transform() override {
        Env context(vm_);
        if (context.env) context.env->DeleteGlobalRef(callback_);
    }
    size_t apply(std::span<const uint8_t> in, std::span<uint8_t> out) {
        if (in.empty() || in.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) return 0;
        Env context(vm_);
        auto env = context.env;
        if (!env || env->PushLocalFrame(3) != JNI_OK) {
            if (env && env->ExceptionCheck()) env->ExceptionClear();
            return 0;
        }
        size_t written = 0;
        auto input = env->NewByteArray(static_cast<jsize>(in.size()));
        if (input) env->SetByteArrayRegion(input, 0, static_cast<jsize>(in.size()), reinterpret_cast<const jbyte*>(in.data()));
        if (input && !env->ExceptionCheck()) {
            auto result = static_cast<jbyteArray>(env->CallObjectMethod(callback_, method_, input));
            if (result && !env->ExceptionCheck()) {
                const auto n = env->GetArrayLength(result);
                if (n > 0 && static_cast<size_t>(n) <= out.size()) {
                    env->GetByteArrayRegion(result, 0, n, reinterpret_cast<jbyte*>(out.data()));
                    if (!env->ExceptionCheck()) written = n;
                }
            }
        }
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->PopLocalFrame(nullptr);
        return written;
    }
private:
    JavaVM* vm_;
    jobject callback_;
    jmethodID method_;
    mutable std::atomic<int> refs_{1};
};

class Sender final : public Transform<webrtc::FrameEncryptorInterface> {
public:
    using Transform::Transform;
    int Encrypt(webrtc::MediaType, uint32_t, std::span<const uint8_t>, std::span<const uint8_t> input,
                std::span<uint8_t> output, size_t* written) override {
        *written = apply(input,output);
        return *written ? 0 : -1;
    }
    size_t GetMaxCiphertextByteSize(webrtc::MediaType, size_t size) override { return size + 33; }
};

class Receiver final : public Transform<webrtc::FrameDecryptorInterface> {
public:
    using Transform::Transform;
    Result Decrypt(webrtc::MediaType, const std::vector<uint32_t>&, std::span<const uint8_t>,
                   std::span<const uint8_t> input, std::span<uint8_t> output) override {
        auto n = apply(input,output);
        return {n ? Status::kOk : Status::kRecoverable, n};
    }
    size_t GetMaxPlaintextByteSize(webrtc::MediaType, size_t size) override { return size; }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_debs_kalog_feature_chat_presentation_media_AndroidFrameTransform_create(JNIEnv* env, jobject self, jboolean sending) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) return 0;
    auto method = env->GetMethodID(env->GetObjectClass(self), "apply", "([B)[B");
    if (!method) return 0;
    auto callback = env->NewGlobalRef(self);
    if (!callback) return 0;
    webrtc::RefCountInterface* frame = sending ? static_cast<webrtc::RefCountInterface*>(new Sender(vm,callback,method))
                                               : static_cast<webrtc::RefCountInterface*>(new Receiver(vm,callback,method));
    return reinterpret_cast<jlong>(frame);
}

extern "C" JNIEXPORT void JNICALL
Java_org_debs_kalog_feature_chat_presentation_media_AndroidFrameTransform_release(JNIEnv*, jobject, jlong address) {
    reinterpret_cast<webrtc::RefCountInterface*>(address)->Release();
}
