#include <jni.h>
#include <oboe/Oboe.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <vector>

namespace {

constexpr const char* kTag = "RoomSenseOboe";
// Power-of-two lock-free SPSC ring buffer (~0.68 s at 48 kHz mono, ~0.34 s stereo).
constexpr uint32_t kRingCapacity = 32768;
constexpr uint32_t kRingMask = kRingCapacity - 1;

class SpscRingBuffer {
public:
    void reset() {
        readIdx_.store(0, std::memory_order_relaxed);
        writeIdx_.store(0, std::memory_order_relaxed);
    }

    // Called exclusively from the real-time Oboe input callback (no locks, no allocations).
    uint32_t write(const int16_t* src, uint32_t count) {
        const uint32_t w = writeIdx_.load(std::memory_order_relaxed);
        const uint32_t r = readIdx_.load(std::memory_order_acquire);
        const uint32_t freeSpace = kRingCapacity - (w - r);
        const uint32_t toWrite = std::min(count, freeSpace);
        if (toWrite == 0) return 0;

        const uint32_t first = std::min(toWrite, kRingCapacity - (w & kRingMask));
        std::memcpy(&data_[w & kRingMask], src, first * sizeof(int16_t));
        const uint32_t second = toWrite - first;
        if (second > 0) {
            std::memcpy(&data_[0], src + first, second * sizeof(int16_t));
        }
        writeIdx_.store(w + toWrite, std::memory_order_release);
        return toWrite;
    }

    // Called exclusively from the DSP consumer thread.
    uint32_t read(int16_t* dst, uint32_t maxCount) {
        const uint32_t r = readIdx_.load(std::memory_order_relaxed);
        const uint32_t w = writeIdx_.load(std::memory_order_acquire);
        const uint32_t avail = w - r;
        const uint32_t toRead = std::min(maxCount, avail);
        if (toRead == 0) return 0;

        const uint32_t first = std::min(toRead, kRingCapacity - (r & kRingMask));
        std::memcpy(dst, &data_[r & kRingMask], first * sizeof(int16_t));
        const uint32_t second = toRead - first;
        if (second > 0) {
            std::memcpy(dst + first, &data_[0], second * sizeof(int16_t));
        }
        readIdx_.store(r + toRead, std::memory_order_release);
        return toRead;
    }

private:
    int16_t data_[kRingCapacity]{};
    std::atomic<uint32_t> readIdx_{0};
    std::atomic<uint32_t> writeIdx_{0};
};

class OboeSonarEngine final {
public:
    ~OboeSonarEngine() { stop(); }

    int32_t start(const int16_t* txPcm, int32_t txLen, int32_t sampleRate,
                  bool wantStereo, bool useUnprocessed) {
        stop();
        if (!txPcm || txLen <= 0 || sampleRate <= 0) return -1;

        txBuffer_.assign(txPcm, txPcm + txLen);
        txCursor_.store(0, std::memory_order_relaxed);
        ring_.reset();

        oboe::AudioStreamBuilder outBuilder;
        outBuilder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::I16)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setSampleRate(sampleRate)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Sonification)
            ->setDataCallback(&outCallback_);

        oboe::Result outRes = outBuilder.openStream(outStream_);
        if (outRes != oboe::Result::OK || !outStream_) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "Output open failed: %s",
                                oboe::convertToText(outRes));
            return -2;
        }
        const int32_t actualRate = outStream_->getSampleRate();

        const int32_t channelPlans[2] = {wantStereo ? 2 : 1, 1};
        const int32_t planCount = wantStereo ? 2 : 1;
        const oboe::InputPreset presets[2] = {
            useUnprocessed ? oboe::InputPreset::Unprocessed : oboe::InputPreset::VoiceRecognition,
            oboe::InputPreset::VoiceRecognition,
        };

        bool inputOpened = false;
        for (int c = 0; c < planCount && !inputOpened; ++c) {
            for (int p = 0; p < 2 && !inputOpened; ++p) {
                oboe::AudioStreamBuilder inBuilder;
                inBuilder.setDirection(oboe::Direction::Input)
                    ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                    ->setSharingMode(oboe::SharingMode::Exclusive)
                    ->setFormat(oboe::AudioFormat::I16)
                    ->setChannelCount(channelPlans[c])
                    ->setSampleRate(actualRate)
                    ->setInputPreset(presets[p])
                    ->setDataCallback(&inCallback_);
                if (inBuilder.openStream(inStream_) == oboe::Result::OK && inStream_) {
                    actualChannels_ = inStream_->getChannelCount();
                    usedUnprocessed_ = (presets[p] == oboe::InputPreset::Unprocessed);
                    inputOpened = true;
                }
            }
        }
        if (!inputOpened) {
            stop();
            return -3;
        }

        if (inStream_->requestStart() != oboe::Result::OK ||
            outStream_->requestStart() != oboe::Result::OK) {
            stop();
            return -4;
        }
        return actualRate;
    }

    void stop() {
        if (outStream_) {
            outStream_->requestStop();
            outStream_->close();
            outStream_.reset();
        }
        if (inStream_) {
            inStream_->requestStop();
            inStream_->close();
            inStream_.reset();
        }
        ring_.reset();
    }

    int32_t readSamples(int16_t* dst, int32_t maxSamples) {
        if (!inStream_ || maxSamples <= 0) return 0;
        return static_cast<int32_t>(ring_.read(dst, static_cast<uint32_t>(maxSamples)));
    }

    int32_t actualChannels() const { return actualChannels_; }
    bool usedUnprocessed() const { return usedUnprocessed_; }

private:
    class OutputCallback final : public oboe::AudioStreamDataCallback {
    public:
        explicit OutputCallback(OboeSonarEngine& owner) : owner_(owner) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData,
                                              int32_t numFrames) override {
            auto* out = static_cast<int16_t*>(audioData);
            const int32_t ch = std::max(1, stream->getChannelCount());
            const auto& buf = owner_.txBuffer_;
            const size_t total = buf.size();
            if (total == 0) {
                std::memset(out, 0, static_cast<size_t>(numFrames) * static_cast<size_t>(ch) * sizeof(int16_t));
                return oboe::DataCallbackResult::Continue;
            }
            size_t cursor = owner_.txCursor_.load(std::memory_order_relaxed);
            for (int32_t i = 0; i < numFrames; ++i) {
                const int16_t sample = buf[cursor];
                for (int32_t c = 0; c < ch; ++c) {
                    out[i * ch + c] = sample;
                }
                if (++cursor >= total) cursor = 0;
            }
            owner_.txCursor_.store(cursor, std::memory_order_relaxed);
            return oboe::DataCallbackResult::Continue;
        }
    private:
        OboeSonarEngine& owner_;
    };

    class InputCallback final : public oboe::AudioStreamDataCallback {
    public:
        explicit InputCallback(OboeSonarEngine& owner) : owner_(owner) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData,
                                              int32_t numFrames) override {
            const auto* in = static_cast<const int16_t*>(audioData);
            const uint32_t samples = static_cast<uint32_t>(numFrames * stream->getChannelCount());
            owner_.ring_.write(in, samples);
            return oboe::DataCallbackResult::Continue;
        }
    private:
        OboeSonarEngine& owner_;
    };

    OutputCallback outCallback_{*this};
    InputCallback inCallback_{*this};
    std::shared_ptr<oboe::AudioStream> outStream_;
    std::shared_ptr<oboe::AudioStream> inStream_;
    std::vector<int16_t> txBuffer_;
    std::atomic<size_t> txCursor_{0};
    SpscRingBuffer ring_;
    int32_t actualChannels_{1};
    bool usedUnprocessed_{false};
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_roomsense_sensor_acoustic_OboeAudioEngineBridge_nativeCreate(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new (std::nothrow) OboeSonarEngine());
}

JNIEXPORT jint JNICALL
Java_com_roomsense_sensor_acoustic_OboeAudioEngineBridge_nativeStart(
    JNIEnv* env, jobject, jlong handle, jshortArray txPcm,
    jint sampleRateHz, jboolean wantStereo, jboolean useUnprocessed) {
    auto* engine = reinterpret_cast<OboeSonarEngine*>(handle);
    if (!engine || !txPcm) return -1;
    const jsize len = env->GetArrayLength(txPcm);
    std::vector<int16_t> copy(static_cast<size_t>(len));
    env->GetShortArrayRegion(txPcm, 0, len, copy.data());
    return engine->start(copy.data(), len, sampleRateHz,
                         wantStereo == JNI_TRUE, useUnprocessed == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_com_roomsense_sensor_acoustic_OboeAudioEngineBridge_nativeGetActualChannels(
    JNIEnv*, jobject, jlong handle) {
    auto* engine = reinterpret_cast<OboeSonarEngine*>(handle);
    return engine ? engine->actualChannels() : 1;
}

JNIEXPORT jboolean JNICALL
Java_com_roomsense_sensor_acoustic_OboeAudioEngineBridge_nativeUsedUnprocessed(
    JNIEnv*, jobject, jlong handle) {
    auto* engine = reinterpret_cast<OboeSonarEngine*>(handle);
    return (engine && engine->usedUnprocessed()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_roomsense_sensor_acoustic_OboeAudioEngineBridge_nativeReadChunk(
    JNIEnv* env, jobject, jlong handle, jshortArray outInterleaved, jint offset, jint maxSamples) {
    auto* engine = reinterpret_cast<OboeSonarEngine*>(handle);
    if (!engine || !outInterleaved || maxSamples <= 0 || offset < 0) return -1;
    const jsize arrLen = env->GetArrayLength(outInterleaved);
    if (offset > arrLen || maxSamples > arrLen - offset) return -1;
    std::vector<int16_t> scratch(static_cast<size_t>(maxSamples));
    const int32_t read = engine->readSamples(scratch.data(), maxSamples);
    if (read > 0) {
        env->SetShortArrayRegion(outInterleaved, offset, read, scratch.data());
    }
    return read;
}

JNIEXPORT void JNICALL
Java_com_roomsense_sensor_acoustic_OboeAudioEngineBridge_nativeStop(JNIEnv*, jobject, jlong handle) {
    if (auto* engine = reinterpret_cast<OboeSonarEngine*>(handle)) engine->stop();
}

JNIEXPORT void JNICALL
Java_com_roomsense_sensor_acoustic_OboeAudioEngineBridge_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<OboeSonarEngine*>(handle);
}

} // extern "C"
