#include <jni.h>
#include <dvdnav/dvdnav.h>
#include <dvdread/dvd_reader.h>
#include <dvdread/ifo_read.h>
#include <dvdread/ifo_types.h>
#include <cstdlib>
#include <cstdio>
#include <cstdint>
#include <string>
#include <vector>
#include <algorithm>
#include <cstdarg>
#include <dlfcn.h>
#include <memory>
#include <mutex>
#include <condition_variable>
#include <chrono>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {

constexpr int kSectorSize = DVD_VIDEO_LB_LEN;
// Keep optical-drive bulk reads small. The M1887 stalls on larger READ(12)
// requests at title-set sectors even though earlier disc sectors succeed.
constexpr int kReadChunkSectors = 4;
// VLC's callback path can read hundreds of MiB before the DVD menu is ready.
// Use 128 KiB READ(12) requests there to reduce per-command USB/BOT overhead;
// retain the proven 4-sector granularity for DVD probing and staging.
constexpr int kPlaybackReadChunkSectors = 64;
void *g_vlcCssLibrary = nullptr;
using LibVlcLogSetFile = void (*)(void *, FILE *);
using LibVlcVideoSetCropGeometry = void (*)(void *, const char *);
std::mutex g_vlcLogMutex;
void *g_vlcLogInstance = nullptr;
FILE *g_vlcLogFile = nullptr;
JavaVM *g_javaVm = nullptr;

using VlcMediaOpenCallback = int (*)(void *, void **, uint64_t *);
using VlcMediaReadCallback = ssize_t (*)(void *, unsigned char *, size_t);
using VlcMediaSeekCallback = int (*)(void *, uint64_t);
using VlcMediaCloseCallback = void (*)(void *);
using VlcMediaNewCallbacks = void *(*)(void *, VlcMediaOpenCallback, VlcMediaReadCallback,
                                       VlcMediaSeekCallback, VlcMediaCloseCallback, void *);
using VlcMediaRelease = void (*)(void *);
using VlcMediaPlayerSetMedia = void (*)(void *, void *);
using VlcMediaAddOption = void (*)(void *, const char *);

struct NavigationSession {
    JavaVM *vm = nullptr;
    jobject source = nullptr;
    jmethodID readSectors = nullptr;
    uint64_t capacityBlocks = 0;
    uint64_t discPositionBytes = 0;
    dvdnav_t *navigation = nullptr;
    std::mutex mutex;
    std::condition_variable wake;
    std::atomic<bool> closed{false};
    bool userAction = false;
    bool skipStill = false;
    bool ended = false;
    int pendingStillLength = -1;
    uint8_t pendingSector[kSectorSize]{};
    size_t pendingOffset = 0;
    size_t pendingBytes = 0;
    uint64_t blockEvents = 0;
    uint64_t navPacketEvents = 0;
    uint64_t stillFrameEvents = 0;
    uint64_t highlightEvents = 0;
    uint64_t clutEvents = 0;
    uint64_t spuChangeEvents = 0;
    uint64_t audioChangeEvents = 0;
    uint64_t vtsChangeEvents = 0;
    uint64_t cellChangeEvents = 0;
    uint64_t waitEvents = 0;
    uint64_t hopEvents = 0;
    uint64_t otherEvents = 0;
    std::string lastError;
};

struct RawDiscSession {
    JavaVM *vm = nullptr;
    jobject source = nullptr;
    jmethodID readSectors = nullptr;
    uint64_t capacityBlocks = 0;
    uint64_t positionBytes = 0;
    uint64_t readCalls = 0;
    uint64_t seekCalls = 0;
    uint64_t bytesRead = 0;
    uint64_t largeReadFallbacks = 0;
    uint64_t openCalls = 0;
    uint64_t closeCalls = 0;
    uint64_t activeReaders = 0;
    uint64_t lastReadLba = 0;
    std::mutex mutex;
    std::atomic<bool> closed{false};
    std::string lastError;
};

// libvlc_media_new_callbacks() may open the same media more than once (for
// stream probing, navigation, and playback). The cursor belongs to each open
// stream, not to the DVD session shared by those opens.
struct RawDiscReader {
    RawDiscSession *session = nullptr;
    uint64_t positionBytes = 0;
    std::mutex mutex;
};

JNIEnv *getEnv(JavaVM *vm, bool *attached) {
    if (attached) *attached = false;
    if (!vm) return nullptr;
    JNIEnv *env = nullptr;
    const jint state = vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (state == JNI_OK) return env;
    if (state != JNI_EDETACHED || vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
    if (attached) *attached = true;
    return env;
}

bool readUsbSectors(JavaVM *vm, jobject source, jmethodID readSectors, uint64_t capacityBlocks,
                    uint64_t lba, int sectors,
                    uint8_t *destination, std::string *failure) {
    bool attached = false;
    JNIEnv *env = getEnv(vm, &attached);
    if (!vm || !source || !readSectors || !env || !destination || sectors <= 0) {
        if (failure) *failure = "could not attach USB DVD read thread to the Android runtime";
        return false;
    }
    if (lba > capacityBlocks || static_cast<uint64_t>(sectors) > capacityBlocks - lba) {
        if (failure) *failure = "USB DVD read is outside the reported disc capacity";
        if (attached) vm->DetachCurrentThread();
        return false;
    }
    auto data = static_cast<jbyteArray>(env->CallObjectMethod(
        source, readSectors, static_cast<jlong>(lba), static_cast<jint>(sectors)));
    if (env->ExceptionCheck()) {
        jthrowable exception = env->ExceptionOccurred();
        env->ExceptionClear();
        if (failure) *failure = "USB READ(12) callback threw an exception";
        if (exception) {
            jclass type = env->GetObjectClass(exception);
            jmethodID toString = type ? env->GetMethodID(type, "toString", "()Ljava/lang/String;") : nullptr;
            auto description = toString ? static_cast<jstring>(env->CallObjectMethod(exception, toString)) : nullptr;
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (description) {
                const char *text = env->GetStringUTFChars(description, nullptr);
                if (text && failure) *failure = text;
                if (text) env->ReleaseStringUTFChars(description, text);
                env->DeleteLocalRef(description);
            }
            if (type) env->DeleteLocalRef(type);
            env->DeleteLocalRef(exception);
        }
        if (attached) vm->DetachCurrentThread();
        return false;
    }
    const size_t expected = static_cast<size_t>(sectors) * kSectorSize;
    const jsize actual = data ? env->GetArrayLength(data) : 0;
    if (!data || static_cast<size_t>(actual) != expected) {
        if (failure) *failure = "USB READ(12) callback returned " + std::to_string(actual) +
                                " bytes; expected " + std::to_string(expected);
        if (data) env->DeleteLocalRef(data);
        if (attached) vm->DetachCurrentThread();
        return false;
    }
    env->GetByteArrayRegion(data, 0, actual, reinterpret_cast<jbyte *>(destination));
    env->DeleteLocalRef(data);
    const bool okay = !env->ExceptionCheck();
    if (!okay) {
        env->ExceptionClear();
        if (failure) *failure = "could not copy USB sector data into the DVD navigation buffer";
    }
    if (attached) vm->DetachCurrentThread();
    return okay;
}

int navigationStreamSeek(void *opaque, uint64_t bytePosition) {
    auto *session = static_cast<NavigationSession *>(opaque);
    if (!session || bytePosition > session->capacityBlocks * kSectorSize) return -1;
    if (session->closed) return -1;
    session->discPositionBytes = bytePosition;
    return 0;
}

int navigationStreamRead(void *opaque, void *buffer, int bytes) {
    auto *session = static_cast<NavigationSession *>(opaque);
    if (!session || !buffer || bytes < 0) return -1;
    if (bytes == 0) return 0;
    if (session->closed) return -1;
    auto *out = static_cast<uint8_t *>(buffer);
    int remaining = bytes;
    while (remaining > 0) {
        const uint64_t lba = session->discPositionBytes / kSectorSize;
        const int byteOffset = static_cast<int>(session->discPositionBytes % kSectorSize);
        if (lba >= session->capacityBlocks) break;
        const int requestedSectors = std::min(kReadChunkSectors,
            (byteOffset + remaining + kSectorSize - 1) / kSectorSize);
        const int sectors = static_cast<int>(std::min<uint64_t>(requestedSectors, session->capacityBlocks - lba));
        if (sectors <= 0) break;
        std::vector<uint8_t> raw(static_cast<size_t>(sectors) * kSectorSize);
        if (!readUsbSectors(session->vm, session->source, session->readSectors, session->capacityBlocks,
                            lba, sectors, raw.data(), &session->lastError)) return -1;
        const int amount = std::min(remaining, sectors * kSectorSize - byteOffset);
        std::memcpy(out, raw.data() + byteOffset, static_cast<size_t>(amount));
        out += amount;
        remaining -= amount;
        session->discPositionBytes += static_cast<uint64_t>(amount);
    }
    return bytes - remaining;
}

int callbackMediaOpen(void *opaque, void **data, uint64_t *size) {
    if (!opaque || !data || !size) return -1;
    *data = opaque;
    *size = 0; // DVD navigation is interactive and does not have a linear duration/size.
    return 0;
}

ssize_t callbackMediaRead(void *opaque, unsigned char *buffer, size_t capacity) {
    auto *session = static_cast<NavigationSession *>(opaque);
    if (!session || !buffer || capacity == 0) return -1;
    std::unique_lock<std::mutex> lock(session->mutex);
    if (session->closed) return -1;
    if (session->ended) return 0;
    size_t written = 0;
    auto processStill = [session, &lock](int length) {
        const bool timeoutSkip = length != 0xff;
        if (length == 0xff) {
            session->userAction = false;
            session->skipStill = false;
            session->wake.wait(lock, [session] { return session->closed || (session->userAction && session->skipStill); });
        } else if (length > 0) {
            session->userAction = false;
            session->skipStill = false;
            session->wake.wait_for(lock, std::chrono::seconds(length),
                                   [session] { return session->closed || (session->userAction && session->skipStill); });
        }
        if (session->closed) return false;
        if (session->skipStill || timeoutSkip) dvdnav_still_skip(session->navigation);
        session->skipStill = false;
        return true;
    };
    while (written < capacity) {
        if (session->pendingOffset < session->pendingBytes) {
            const size_t amount = std::min(capacity - written, session->pendingBytes - session->pendingOffset);
            std::memcpy(buffer + written, session->pendingSector + session->pendingOffset, amount);
            session->pendingOffset += amount;
            written += amount;
            continue;
        }
        if (session->pendingStillLength >= 0) {
            const int length = session->pendingStillLength;
            session->pendingStillLength = -1;
            if (!processStill(length)) return session->closed ? -1 : static_cast<ssize_t>(written);
            continue;
        }
        session->pendingOffset = 0;
        session->pendingBytes = 0;
        int event = 0;
        int length = 0;
        const dvdnav_status_t result = dvdnav_get_next_block(session->navigation, session->pendingSector, &event, &length);
        if (result != DVDNAV_STATUS_OK) {
            session->lastError = dvdnav_err_to_string(session->navigation);
            return written ? static_cast<ssize_t>(written) : -1;
        }
        switch (event) {
            case DVDNAV_BLOCK_OK: ++session->blockEvents; break;
            case DVDNAV_NAV_PACKET: ++session->navPacketEvents; break;
            case DVDNAV_STILL_FRAME: ++session->stillFrameEvents; break;
            case DVDNAV_HIGHLIGHT: ++session->highlightEvents; break;
            case DVDNAV_SPU_CLUT_CHANGE: ++session->clutEvents; break;
            case DVDNAV_SPU_STREAM_CHANGE: ++session->spuChangeEvents; break;
            case DVDNAV_AUDIO_STREAM_CHANGE: ++session->audioChangeEvents; break;
            case DVDNAV_VTS_CHANGE: ++session->vtsChangeEvents; break;
            case DVDNAV_CELL_CHANGE: ++session->cellChangeEvents; break;
            case DVDNAV_WAIT: ++session->waitEvents; break;
            case DVDNAV_HOP_CHANNEL: ++session->hopEvents; break;
            default: ++session->otherEvents; break;
        }
        if (event == DVDNAV_BLOCK_OK) {
            if (length != kSectorSize) {
                session->lastError = "libdvdnav returned an invalid DVD block length " + std::to_string(length);
                return written ? static_cast<ssize_t>(written) : -1;
            }
            session->pendingBytes = kSectorSize;
            continue;
        }
        if (event == DVDNAV_NAV_PACKET) {
            // VLC's upstream dvdnav demuxer sends NAV packets through its PS
            // demuxer too. Dropping them loses VOBU timing/discontinuity
            // information and can leave a menu stream decoding only briefly.
            if (length != kSectorSize) {
                session->lastError = "libdvdnav returned an invalid NAV packet length " + std::to_string(length);
                return written ? static_cast<ssize_t>(written) : -1;
            }
            session->pendingBytes = kSectorSize;
            continue;
        }
        if (event == DVDNAV_STOP) {
            session->ended = true;
            return static_cast<ssize_t>(written);
        }
        if (event == DVDNAV_WAIT) {
            dvdnav_wait_skip(session->navigation);
            continue;
        }
        if (event == DVDNAV_STILL_FRAME) {
            const auto *still = reinterpret_cast<const dvdnav_still_event_t *>(session->pendingSector);
            if (written > 0) {
                session->pendingStillLength = still->length;
                return static_cast<ssize_t>(written);
            }
            if (!processStill(still->length)) return session->closed ? -1 : 0;
            continue;
        }
        // libdvdnav reports NAV/highlight and stream-change events separately.
        // The corresponding MPEG sectors arrive as DVDNAV_BLOCK_OK data.
    }
    return static_cast<ssize_t>(written);
}

void callbackMediaClose(void *) { }

int rawDiscMediaOpen(void *opaque, void **data, uint64_t *size) {
    auto *session = static_cast<RawDiscSession *>(opaque);
    if (!session || !data || !size || session->closed) return -1;
    auto *reader = new (std::nothrow) RawDiscReader();
    if (!reader) return -1;
    reader->session = session;
    {
        std::lock_guard<std::mutex> guard(session->mutex);
        if (session->closed) {
            delete reader;
            return -1;
        }
        ++session->openCalls;
        ++session->activeReaders;
    }
    *data = reader;
    *size = session->capacityBlocks * static_cast<uint64_t>(kSectorSize);
    return 0;
}

ssize_t rawDiscMediaRead(void *opaque, unsigned char *buffer, size_t capacity) {
    auto *reader = static_cast<RawDiscReader *>(opaque);
    if (!reader || !reader->session || !buffer || reader->session->closed) return -1;
    if (capacity == 0) return 0;
    std::lock_guard<std::mutex> readerGuard(reader->mutex);
    auto *session = reader->session;
    std::lock_guard<std::mutex> guard(session->mutex);
    if (session->closed) return -1;
    const uint64_t discSize = session->capacityBlocks * static_cast<uint64_t>(kSectorSize);
    if (reader->positionBytes >= discSize) return 0;
    const size_t requested = static_cast<size_t>(std::min<uint64_t>(capacity, discSize - reader->positionBytes));
    size_t written = 0;
    while (written < requested) {
        const uint64_t lba = reader->positionBytes / kSectorSize;
        const int byteOffset = static_cast<int>(reader->positionBytes % kSectorSize);
        const size_t remaining = requested - written;
        const int sectorsNeeded = (byteOffset + static_cast<int>(std::min<size_t>(remaining, INT32_MAX)) + kSectorSize - 1) / kSectorSize;
        const int sectors = static_cast<int>(std::min<uint64_t>(
            std::min(sectorsNeeded, kPlaybackReadChunkSectors), session->capacityBlocks - lba));
        if (sectors <= 0) break;
        std::vector<uint8_t> raw(static_cast<size_t>(sectors) * kSectorSize);
        uint64_t commandsRead = 0;
        bool readOkay = readUsbSectors(session->vm, session->source, session->readSectors,
                                       session->capacityBlocks, lba, sectors, raw.data(), &session->lastError);
        if (readOkay) {
            ++commandsRead;
        } else if (sectors > kReadChunkSectors && session->lastError.find("SCSI status=1") != std::string::npos) {
            // A few optical drives reject a larger READ(12) around damaged or
            // unusual sectors. The failed command returned CHECK CONDITION,
            // so retry this range using the smaller command size already used
            // successfully by the probe/staging path.
            ++session->largeReadFallbacks;
            readOkay = true;
            for (int offset = 0; offset < sectors; offset += kReadChunkSectors) {
                const int fallbackSectors = std::min(kReadChunkSectors, sectors - offset);
                if (!readUsbSectors(session->vm, session->source, session->readSectors,
                                    session->capacityBlocks, lba + offset, fallbackSectors,
                                    raw.data() + static_cast<size_t>(offset) * kSectorSize,
                                    &session->lastError)) {
                    readOkay = false;
                    break;
                }
                ++commandsRead;
            }
            if (readOkay) session->lastError.clear();
        }
        if (!readOkay) {
            session->readCalls += commandsRead;
            return written ? static_cast<ssize_t>(written) : -1;
        }
        session->readCalls += commandsRead;
        const size_t amount = std::min(remaining, raw.size() - static_cast<size_t>(byteOffset));
        std::memcpy(buffer + written, raw.data() + byteOffset, amount);
        written += amount;
        reader->positionBytes += amount;
        session->positionBytes = reader->positionBytes;
        session->bytesRead += amount;
        session->lastReadLba = lba;
    }
    return static_cast<ssize_t>(written);
}

int rawDiscMediaSeek(void *opaque, uint64_t bytePosition) {
    auto *reader = static_cast<RawDiscReader *>(opaque);
    if (!reader || !reader->session || reader->session->closed ||
        bytePosition > reader->session->capacityBlocks * static_cast<uint64_t>(kSectorSize)) return -1;
    auto *session = reader->session;
    std::lock_guard<std::mutex> readerGuard(reader->mutex);
    std::lock_guard<std::mutex> guard(session->mutex);
    if (session->closed) return -1;
    reader->positionBytes = bytePosition;
    session->positionBytes = bytePosition;
    ++session->seekCalls;
    return 0;
}

void rawDiscMediaClose(void *opaque) {
    auto *reader = static_cast<RawDiscReader *>(opaque);
    if (!reader) return;
    if (reader->session) {
        std::lock_guard<std::mutex> guard(reader->session->mutex);
        if (reader->session->activeReaders > 0) --reader->session->activeReaders;
        ++reader->session->closeCalls;
    }
    delete reader;
}

void closeVlcLogFile(void *instance) {
    std::lock_guard<std::mutex> guard(g_vlcLogMutex);
    if (!g_vlcLogFile || !g_vlcLogInstance || (instance && instance != g_vlcLogInstance)) return;
    std::fflush(g_vlcLogFile);
    std::fclose(g_vlcLogFile);
    g_vlcLogFile = nullptr;
    g_vlcLogInstance = nullptr;
}

void flushVlcLogFile(void *instance) {
    std::lock_guard<std::mutex> guard(g_vlcLogMutex);
    if (g_vlcLogFile && (!instance || instance == g_vlcLogInstance)) std::fflush(g_vlcLogFile);
}

struct UsbStream {
    JNIEnv *env;
    jobject source;
    jmethodID readSectors;
    jobject progressListener;
    jmethodID progressMethod;
    jmethodID phaseMethod;
    uint64_t positionBytes = 0;
    uint64_t capacityBlocks = 0;
    uint64_t seekCalls = 0;
    uint64_t readCalls = 0;
    uint64_t lastSeekPositionBytes = 0;
    std::string lastProgressName;
    std::string lastReadError;
    std::string lastReaderLog;
    int64_t lastProgressBytes = 0;
    bool traceNextStreamRead = false;
    bool traceStreamReadActive = false;
};

struct UsbVobHandle {
    std::unique_ptr<UsbStream> stream;
    dvd_reader_t *dvd = nullptr;
    dvd_file_t *file = nullptr;
    int baseSector = 0;
    int64_t sizeBytes = 0;
    std::mutex mutex;
};

void reportPhase(UsbStream *stream, const char *phase);

int streamSeek(void *opaque, uint64_t position) {
    auto *stream = static_cast<UsbStream *>(opaque);
    if (!stream) return -1;
    ++stream->seekCalls;
    stream->lastSeekPositionBytes = position;
    const uint64_t capacityBytes = stream->capacityBlocks * kSectorSize;
    if (position > capacityBytes) {
        stream->lastReadError = "USB stream seek out of range: bytePosition=" +
                                std::to_string(position) + " capacityBytes=" +
                                std::to_string(capacityBytes);
        return -1;
    }
    stream->positionBytes = position;
    return 0;
}

int streamRead(void *opaque, void *destination, int bytesToRead) {
    auto *stream = static_cast<UsbStream *>(opaque);
    if (!stream || !destination || bytesToRead < 0) return -1;
    if (bytesToRead == 0) return 0;
    ++stream->readCalls;
    if (stream->traceNextStreamRead) {
        stream->traceNextStreamRead = false;
        stream->traceStreamReadActive = true;
        const std::string phase = "First title VOB USB read started at LBA=" +
                                  std::to_string(stream->positionBytes / kSectorSize) +
                                  " bytes=" + std::to_string(bytesToRead);
        reportPhase(stream, phase.c_str());
    }
    const uint64_t capacityBytes = stream->capacityBlocks * kSectorSize;
    if (stream->positionBytes > capacityBytes ||
        static_cast<uint64_t>(bytesToRead) > capacityBytes - stream->positionBytes) {
        stream->lastReadError = "USB stream read out of range: bytePosition=" +
                                std::to_string(stream->positionBytes) + " requestedBytes=" +
                                std::to_string(bytesToRead) + " capacityBytes=" +
                                std::to_string(capacityBytes);
        return -1;
    }

    auto *out = static_cast<uint8_t *>(destination);
    int remaining = bytesToRead;
    while (remaining > 0) {
        const uint64_t lba = stream->positionBytes / kSectorSize;
        const int byteOffset = static_cast<int>(stream->positionBytes % kSectorSize);
        const int needed = byteOffset + remaining;
        const int sectors = std::min(kReadChunkSectors, (needed + kSectorSize - 1) / kSectorSize);
        if (sectors <= 0) return -1;

        auto data = static_cast<jbyteArray>(stream->env->CallObjectMethod(
            stream->source, stream->readSectors, static_cast<jlong>(lba), static_cast<jint>(sectors)));
        if (stream->env->ExceptionCheck()) {
            jthrowable exception = stream->env->ExceptionOccurred();
            stream->env->ExceptionClear();
            stream->lastReadError = "USB readSectors threw an exception";
            if (exception) {
                jclass exceptionClass = stream->env->GetObjectClass(exception);
                jmethodID toString = exceptionClass
                    ? stream->env->GetMethodID(exceptionClass, "toString", "()Ljava/lang/String;") : nullptr;
                jstring description = toString
                    ? static_cast<jstring>(stream->env->CallObjectMethod(exception, toString)) : nullptr;
                if (stream->env->ExceptionCheck()) stream->env->ExceptionClear();
                if (description) {
                    const char *text = stream->env->GetStringUTFChars(description, nullptr);
                    if (text) {
                        stream->lastReadError = text;
                        stream->env->ReleaseStringUTFChars(description, text);
                    }
                    stream->env->DeleteLocalRef(description);
                }
                if (exceptionClass) stream->env->DeleteLocalRef(exceptionClass);
                stream->env->DeleteLocalRef(exception);
            }
            const std::string phase = "USB sector read failed at LBA=" + std::to_string(lba) +
                                      " blocks=" + std::to_string(sectors) +
                                      " bytes=" + std::to_string(sectors * kSectorSize) +
                                      ": " + stream->lastReadError;
            reportPhase(stream, phase.c_str());
            return -1;
        }
        if (!data) {
            stream->lastReadError = "USB readSectors returned null without an exception at LBA=" +
                                    std::to_string(lba) + " blocks=" + std::to_string(sectors);
            return -1;
        }
        const jsize dataLength = stream->env->GetArrayLength(data);
        const int available = dataLength - byteOffset;
        if (available <= 0) {
            stream->lastReadError = "USB readSectors returned too few bytes at LBA=" +
                                    std::to_string(lba) + " blocks=" + std::to_string(sectors) +
                                    " returned=" + std::to_string(dataLength) +
                                    " byteOffset=" + std::to_string(byteOffset);
            stream->env->DeleteLocalRef(data);
            return -1;
        }
        const int chunk = std::min(remaining, available);
        stream->env->GetByteArrayRegion(data, byteOffset, chunk, reinterpret_cast<jbyte *>(out));
        stream->env->DeleteLocalRef(data);
        if (stream->env->ExceptionCheck()) {
            stream->lastReadError = "Could not copy USB sector bytes into native buffer at LBA=" +
                                    std::to_string(lba) + " requested=" + std::to_string(chunk);
            stream->env->ExceptionClear();
            return -1;
        }
        stream->positionBytes += static_cast<uint64_t>(chunk);
        out += chunk;
        remaining -= chunk;
    }
    if (stream->traceStreamReadActive) {
        stream->traceStreamReadActive = false;
        reportPhase(stream, "First title VOB USB sector read completed");
    }
    return bytesToRead;
}

void dvdReaderLog(void *opaque, dvd_logger_level_t level, const char *format, va_list args) {
    auto *stream = static_cast<UsbStream *>(opaque);
    if (!stream || !format || level == DVD_LOGGER_LEVEL_DEBUG) return;
    char message[768]{};
    va_list copy;
    va_copy(copy, args);
    std::vsnprintf(message, sizeof(message), format, copy);
    va_end(copy);
    stream->lastReaderLog = message;
}

void reportProgress(UsbStream *stream, const char *name, int64_t copied, int64_t total) {
    if (!stream || !stream->progressListener || !stream->progressMethod) return;
    if (stream->lastProgressName != name) {
        stream->lastProgressName = name;
        stream->lastProgressBytes = 0;
    }
    constexpr int64_t kProgressInterval = 8 * 1024 * 1024;
    const bool finished = total > 0 && copied >= total;
    if (!finished && copied - stream->lastProgressBytes < kProgressInterval) return;
    stream->lastProgressBytes = copied;
    jstring fileName = stream->env->NewStringUTF(name);
    if (!fileName) return;
    stream->env->CallVoidMethod(stream->progressListener, stream->progressMethod,
                               fileName, static_cast<jlong>(copied), static_cast<jlong>(total));
    stream->env->DeleteLocalRef(fileName);
}

void reportPhase(UsbStream *stream, const char *phase) {
    if (!stream || !stream->progressListener || !stream->phaseMethod) return;
    jstring text = stream->env->NewStringUTF(phase);
    if (!text) return;
    stream->env->CallVoidMethod(stream->progressListener, stream->phaseMethod, text);
    stream->env->DeleteLocalRef(text);
}

bool writeBytes(UsbStream *stream, dvd_file_t *dvdFile, const std::string &path, int64_t size,
                std::string *failure) {
    FILE *output = std::fopen(path.c_str(), "wb");
    if (!output) {
        if (failure) *failure = "could not create output file " + path;
        return false;
    }
    std::vector<uint8_t> buffer(128 * 1024);
    int64_t copied = 0;
    while (copied < size) {
        const size_t request = static_cast<size_t>(std::min<int64_t>(buffer.size(), size - copied));
        const ssize_t amount = DVDReadBytes(dvdFile, buffer.data(), request);
        if (amount <= 0 || static_cast<size_t>(amount) > request) {
            if (failure) *failure = "DVDReadBytes failed for " + path + " at byte " +
                                    std::to_string(copied) + " request=" + std::to_string(request) +
                                    " result=" + std::to_string(amount);
            std::fclose(output);
            return false;
        }
        const size_t written = std::fwrite(buffer.data(), 1, static_cast<size_t>(amount), output);
        if (written != static_cast<size_t>(amount)) {
            if (failure) *failure = "output write failed for " + path + " at byte " +
                                    std::to_string(copied) + " written=" + std::to_string(written) +
                                    " expected=" + std::to_string(amount);
            std::fclose(output);
            return false;
        }
        copied += amount;
        reportProgress(stream, path.c_str(), copied, size);
    }
    if (std::fclose(output) != 0) {
        if (failure) *failure = "could not close output file " + path;
        return false;
    }
    return true;
}

bool copyInfoFile(UsbStream *stream, dvd_reader_t *dvd, int title, dvd_read_domain_t domain,
                  const std::string &path, std::string *failure) {
    reportPhase(stream, title == 0 ? "Checking DVD manager IFO file size" : "Checking title-set IFO file size");
    dvd_stat_t stat{};
    if (DVDFileStat(dvd, title, domain, &stat) != 0 || stat.size <= 0) {
        if (failure) *failure = "DVDFileStat failed for " + path + " size=" + std::to_string(stat.size);
        return false;
    }
    if (failure) *failure = "DVDOpenFile failed for " + path;
    reportPhase(stream, title == 0 ? "Opening DVD manager IFO" : "Opening title-set IFO");
    dvd_file_t *file = DVDOpenFile(dvd, title, domain);
    if (!file) return false;
    if (failure) *failure = "Reading " + path;
    reportPhase(stream, title == 0 ? "Reading DVD manager IFO bytes" : "Reading title-set IFO bytes");
    const bool okay = writeBytes(stream, file, path, stat.size, failure);
    DVDCloseFile(file);
    if (okay && failure) failure->clear();
    return okay;
}

bool copyVobFiles(UsbStream *stream, dvd_reader_t *dvd, int title, dvd_read_domain_t domain,
                  const std::string &prefix, bool splitParts, std::string *failure,
                  bool createLiveStreamPlaceholders = false) {
    reportPhase(stream, title == 0 ? "Checking DVD manager menu VOB size" : "Checking title VOB sizes");
    dvd_stat_t stat{};
    if (DVDFileStat(dvd, title, domain, &stat) != 0 || stat.size <= 0) return true;
    const int parts = splitParts ? std::max(1, std::min(9, stat.nr_parts)) : 1;
    if (createLiveStreamPlaceholders) {
        for (int part = 0; part < parts; ++part) {
            const int64_t partBytes = splitParts ? stat.parts_size[part] : stat.size;
            if (partBytes <= 0) continue;
            char name[24];
            if (title == 0) std::snprintf(name, sizeof(name), "VIDEO_TS.VOB");
            else if (splitParts) std::snprintf(name, sizeof(name), "VTS_%02d_%d.VOB", title, part + 1);
            else std::snprintf(name, sizeof(name), "VTS_%02d_0.VOB", title);
            const std::string path = prefix + "/" + name;
            FILE *placeholder = std::fopen(path.c_str(), "wb");
            if (!placeholder) {
                if (failure) *failure = "could not create live VOB stream placeholder " + path;
                return false;
            }
            std::fclose(placeholder);
            const std::string phase = std::string("Prepared seekable USB VOB placeholder for ") + name;
            reportPhase(stream, phase.c_str());
        }
        if (failure) failure->clear();
        return true;
    }
    if (failure) *failure = "DVDOpenFile failed for menu/title VOB title=" + std::to_string(title);
    reportPhase(stream, title == 0 ? "Opening DVD manager menu VOB" : "Opening title VOB files");
    dvd_file_t *file = DVDOpenFile(dvd, title, domain);
    if (!file) return false;

    // The direct USB media path reads sectors through VLC's raw-disc callbacks.
    // Menu VOBs are only needed at the offsets DVD navigation seeks to; callers
    // can create placeholders instead of copying the entire menu VOB here.
    bool okay = true;
    for (int part = 0; part < parts && okay; ++part) {
        const int64_t partBytes = splitParts ? stat.parts_size[part] : stat.size;
        if (partBytes <= 0) continue;
        char name[24];
        if (title == 0) {
            std::snprintf(name, sizeof(name), "VIDEO_TS.VOB");
        } else if (splitParts) {
            std::snprintf(name, sizeof(name), "VTS_%02d_%d.VOB", title, part + 1);
        } else {
            std::snprintf(name, sizeof(name), "VTS_%02d_0.VOB", title);
        }
        const std::string path = prefix + "/" + name;
        const std::string phase = std::string("Copying and decrypting DVD VOB ") + name;
        reportPhase(stream, phase.c_str());
        okay = writeBytes(stream, file, path, partBytes, failure);
        if (okay) {
            const std::string done = std::string("Copied and decrypted DVD VOB ") + name +
                                     " bytes=" + std::to_string(partBytes);
            reportPhase(stream, done.c_str());
        }
    }
    DVDCloseFile(file);
    if (okay && failure) failure->clear();
    return okay;
}

void probeCssDecryption(UsbStream *stream, dvd_reader_t *dvd, int title,
                        dvd_read_domain_t domain, const char *vobName) {
    if (!stream || !dvd || !vobName) return;
    const std::string start = std::string("Checking CSS decryption for ") + vobName;
    reportPhase(stream, start.c_str());

    dvd_file_t *file = DVDOpenFile(dvd, title, domain);
    if (!file) {
        const std::string message = std::string("CSS check inconclusive for ") + vobName +
                                    ": could not open DVD VOB";
        reportPhase(stream, message.c_str());
        return;
    }

    constexpr int kScanSectors = 2048;
    constexpr int kReadBatchSectors = 64;
    constexpr size_t kSectorSize = 2048;
    constexpr size_t kEncryptedPayloadOffset = 0x80;
    std::vector<uint8_t> raw(kSectorSize);
    std::vector<uint8_t> decrypted(kSectorSize);
    dvd_stat_t stat{};
    const int fileSectors = DVDFileStat(dvd, title, domain, &stat) == 0 && stat.size > 0
        ? static_cast<int>(std::min<int64_t>(kScanSectors, (stat.size + kSectorSize - 1) / kSectorSize))
        : kScanSectors;
    int checked = 0;
    int cssMarkedSectorsFound = 0;
    std::vector<int> scrambledSectors;
    scrambledSectors.reserve(16);
    std::vector<uint8_t> batch(static_cast<size_t>(kReadBatchSectors) * kSectorSize);
    while (checked < fileSectors && scrambledSectors.size() < 16) {
        const int requested = std::min(kReadBatchSectors, fileSectors - checked);
        const ssize_t got = DVDReadBlocksRaw(file, checked, requested, batch.data());
        if (got <= 0) break;
        const int available = static_cast<int>(std::min<ssize_t>(got, requested));
        int scannedInBatch = 0;
        for (int index = 0; index < available && scrambledSectors.size() < 16; ++index) {
            ++scannedInBatch;
            const uint8_t *sector = batch.data() + static_cast<size_t>(index) * kSectorSize;
            // Find the first PES header after the MPEG pack header. The common
            // MPEG-2 case has no stuffing, placing PES_scrambling_control at 0x14.
            size_t pes = 0;
            if (sector[0] == 0x00 && sector[1] == 0x00 && sector[2] == 0x01 && sector[3] == 0xba) {
                if ((sector[4] & 0xc0) == 0x40) {
                    pes = 14 + (sector[13] & 0x07); // MPEG-2 pack stuffing length
                } else if ((sector[4] & 0xf0) == 0x20) {
                    pes = 12; // MPEG-1 pack header
                }
            }
            const bool hasPesHeader = pes + 7 < kSectorSize &&
                                      sector[pes] == 0x00 && sector[pes + 1] == 0x00 &&
                                      sector[pes + 2] == 0x01 &&
                                      (sector[pes + 3] == 0xbd ||
                                       (sector[pes + 3] >= 0xc0 && sector[pes + 3] <= 0xef));
            if (hasPesHeader && ((sector[pes + 6] & 0x30) == 0x10)) {
                ++cssMarkedSectorsFound;
                scrambledSectors.push_back(checked + index);
            }
        }
        checked += scannedInBatch;
        if (available < requested) break;
    }

    if (scrambledSectors.empty()) {
        const std::string message = std::string("CSS check inconclusive for ") + vobName +
                                    ": no PES sector marked CSS-scrambled in first " +
                                    std::to_string(checked) + " VOB sectors";
        reportPhase(stream, message.c_str());
        DVDCloseFile(file);
        return;
    }

    stream->lastReaderLog.clear();
    int sectorsRead = 0;
    int sectorsChanged = 0;
    int rawCompareFailures = 0;
    size_t changedPayloadBytes = 0;
    int firstReadFailureSector = -1;
    for (const int sector : scrambledSectors) {
        const ssize_t read = DVDReadBlocks(file, sector, 1, decrypted.data());
        if (read != 1) {
            if (firstReadFailureSector < 0) firstReadFailureSector = sector;
            continue;
        }
        ++sectorsRead;
        // Re-read the raw sector immediately before comparing so that the raw
        // and decrypting reads are paired at exactly the same logical offset.
        if (DVDReadBlocksRaw(file, sector, 1, raw.data()) != 1) {
            ++rawCompareFailures;
            continue;
        }
        size_t sectorChangedBytes = 0;
        for (size_t i = kEncryptedPayloadOffset; i < kSectorSize; ++i) {
            if (raw[i] != decrypted[i]) ++sectorChangedBytes;
        }
        if (sectorChangedBytes > 0) ++sectorsChanged;
        changedPayloadBytes += sectorChangedBytes;
    }
    const std::string cssLog = stream->lastReaderLog;

    std::string message;
    if (cssLog.find("libdvdcss title-key seek failed") != std::string::npos) {
        message = std::string("CSS decryption FAILED for ") + vobName + ": libdvdcss reported " + cssLog;
    } else if (changedPayloadBytes > 0 &&
               cssLog.find("libdvdcss title-key seek returned position") != std::string::npos) {
        message = std::string("CSS decryption PASSED for ") + vobName +
                  ": libdvdcss returned decrypted data for CSS-marked sectors; " +
                  std::to_string(sectorsChanged) + "/" + std::to_string(sectorsRead) +
                  " sectors changed, payloadBytesChanged=" + std::to_string(changedPayloadBytes) +
                  ", firstSector=" + std::to_string(scrambledSectors.front()) +
                  ", markedSectorsFound=" + std::to_string(cssMarkedSectorsFound) +
                  ", rawCompareFailures=" + std::to_string(rawCompareFailures) + "; " + cssLog;
    } else if (changedPayloadBytes > 0) {
        message = std::string("CSS decryption PARTIAL for ") + vobName +
                  ": CSS-marked sectors changed in " +
                  std::to_string(changedPayloadBytes) + " payload bytes, but no title-key seek log was captured; readerLog=" +
                  (cssLog.empty() ? std::string("<none>") : cssLog);
    } else if (firstReadFailureSector >= 0) {
        message = std::string("CSS decryption FAILED for ") + vobName +
                  ": DVDReadBlocks failed for CSS-marked sector=" +
                  std::to_string(firstReadFailureSector) + "; successfulSectors=" +
                  std::to_string(sectorsRead) + "; readerLog=" +
                  (cssLog.empty() ? std::string("<none>") : cssLog);
    } else {
        message = std::string("CSS decryption not verified for ") + vobName +
                  ": 0 payload bytes changed in " +
                  std::to_string(sectorsRead) + " of " + std::to_string(scrambledSectors.size()) +
                  " CSS-marked sectors (" + std::to_string(cssMarkedSectorsFound) +
                  " marked in first " + std::to_string(checked) + " scanned; rawCompareFailures=" +
                  std::to_string(rawCompareFailures) + "; a nonnegative libdvdcss seek result does not prove key recovery; readerLog=" +
                  (cssLog.empty() ? std::string("<none>") : cssLog);
    }
    reportPhase(stream, message.c_str());
    DVDCloseFile(file);
}

bool seedDirectTitleKey(UsbStream *stream, dvd_reader_t *dvd, int title,
                        dvd_read_domain_t domain, const char *vobName) {
    dvd_file_t *file = DVDOpenFile(dvd, title, domain);
    if (!file) return false;
    const int64_t startLba = DVDFileTitleStartBlock(file);
    dvd_stat_t stat{};
    if (startLba < 0 || DVDFileStat(dvd, title, domain, &stat) != 0 || stat.size <= 0) {
        DVDCloseFile(file);
        reportPhase(stream, (std::string("Direct CSS key scan unavailable for ") + vobName + ": no VOB extent").c_str());
        return false;
    }
    const char *root = std::getenv("DVDCSS_CACHE");
    if (!root || !*root) { DVDCloseFile(file); return false; }
    uint8_t id[kSectorSize];
    if (streamSeek(stream, 16ULL * kSectorSize) || streamRead(stream, id, kSectorSize) != kSectorSize) {
        DVDCloseFile(file);
        return false;
    }
    char discTitle[33]{};
    for (int i = 0; i < 32; ++i) {
        const uint8_t c = id[40 + i];
        if (c <= ' ') break;
        discTitle[i] = (c == '/' || c == '\\') ? '-' : static_cast<char>(c);
    }
    char serial[17]{};
    bool digits = true;
    for (int i = 0; i < 16; ++i) {
        serial[i] = static_cast<char>(id[813 + i]);
        if (serial[i] < '0' || serial[i] > '9') digits = false;
    }
    if (!digits) {
        for (int i = 0; i < 8; ++i) std::snprintf(serial + i * 2, 3, "%02x", id[813 + i]);
    }
    char cacheDirectory[4096];
    if (std::snprintf(cacheDirectory, sizeof(cacheDirectory), "%s/%s-%s-0000000000",
                      root, discTitle, serial) >= static_cast<int>(sizeof(cacheDirectory))) {
        DVDCloseFile(file);
        return false;
    }
    char cachePath[4096];
    if (std::snprintf(cachePath, sizeof(cachePath), "%s/%08x", cacheDirectory,
                      static_cast<uint32_t>(startLba)) >= static_cast<int>(sizeof(cachePath))) {
        DVDCloseFile(file);
        return false;
    }
    int cachedFd = open(cachePath, O_RDONLY | O_CLOEXEC);
    if (cachedFd >= 0) {
        char cachedKey[16]{};
        const ssize_t cachedBytes = read(cachedFd, cachedKey, sizeof(cachedKey));
        close(cachedFd);
        bool validCachedKey = cachedBytes == static_cast<ssize_t>(sizeof(cachedKey)) &&
                              cachedKey[2] == ':' && cachedKey[5] == ':' && cachedKey[8] == ':' &&
                              cachedKey[11] == ':' && cachedKey[14] == '\r' && cachedKey[15] == '\n';
        if (validCachedKey) {
            for (int i = 0; i < 14; ++i) {
                if (i % 3 == 2) continue;
                const char c = cachedKey[i];
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                    validCachedKey = false;
                    break;
                }
            }
        }
        if (validCachedKey) {
            DVDCloseFile(file);
            reportPhase(stream, (std::string("Direct CSS title-key cache hit for ") + vobName +
                                 " cacheTitleStartLba=" + std::to_string(startLba) +
                                 " cacheFile=" + cachePath + "; skipped USB key scan and REPORT KEY").c_str());
            return true;
        }
    }
    // REPORT KEY returns a title key only for a sector that belongs to an
    // encrypted title cell. The first sector of a VOB is often clear, so find
    // an actual PES packet carrying the CSS scrambling-control bit first.
    constexpr int kDirectKeyScanLimit = 2048;
    int encryptedSector = -1;
    const int sectorsToScan = static_cast<int>(std::min<int64_t>(kDirectKeyScanLimit,
        (stat.size + kSectorSize - 1) / kSectorSize));
    uint8_t sector[kSectorSize];
    constexpr int kBatchSectors = 64;
    std::vector<uint8_t> scanBuffer(static_cast<size_t>(kBatchSectors) * kSectorSize);
    for (int base = 0; base < sectorsToScan && encryptedSector < 0; base += kBatchSectors) {
        const int requested = std::min(kBatchSectors, sectorsToScan - base);
        const ssize_t got = DVDReadBlocksRaw(file, base, requested, scanBuffer.data());
        if (got <= 0) break;
        for (int offset = 0; offset < std::min<int>(static_cast<int>(got), requested); ++offset) {
        const uint8_t *sector = scanBuffer.data() + static_cast<size_t>(offset) * kSectorSize;
        size_t pes = 0;
        if (sector[0] == 0 && sector[1] == 0 && sector[2] == 1 && sector[3] == 0xba) {
            if ((sector[4] & 0xc0) == 0x40) pes = 14 + (sector[13] & 7);
            else if ((sector[4] & 0xf0) == 0x20) pes = 12;
        }
        const bool hasPes = pes + 7 < kSectorSize && sector[pes] == 0 && sector[pes + 1] == 0 &&
            sector[pes + 2] == 1 && (sector[pes + 3] == 0xbd ||
            (sector[pes + 3] >= 0xc0 && sector[pes + 3] <= 0xef));
        if (hasPes && (sector[pes + 6] & 0x30) == 0x10) { encryptedSector = base + offset; break; }
        }
    }
    DVDCloseFile(file);
    if (encryptedSector < 0) {
        reportPhase(stream, (std::string("Direct CSS key scan found no CSS-marked sector for ") + vobName +
                             " in first " + std::to_string(sectorsToScan) + " sectors").c_str());
        return false;
    }
    const int64_t keyLba = startLba + encryptedSector;
    // libdvdcss indexes its per-disc title-key cache by the title-start block
    // passed to DVDCSS_SEEK_KEY, not by the first scrambled sector we probe.
    // These often differ by a few clear sectors at the start of a VOB.
    const int64_t cacheLba = startLba;
    jclass cls = stream->env->GetObjectClass(stream->source);
    jmethodID method = cls ? stream->env->GetMethodID(cls, "readCssTitleKey", "(J)[B") : nullptr;
    if (!method || stream->env->ExceptionCheck()) { if (stream->env->ExceptionCheck()) stream->env->ExceptionClear(); return false; }
    auto array = static_cast<jbyteArray>(stream->env->CallObjectMethod(stream->source, method, (jlong)keyLba));
    if (stream->env->ExceptionCheck()) { stream->env->ExceptionClear(); return false; }
    if (!array || stream->env->GetArrayLength(array) != 5) {
        std::string detail = "direct key request returned no key";
        jmethodID detailMethod = cls ? stream->env->GetMethodID(cls, "lastCssTitleKeyDiagnostic", "()Ljava/lang/String;") : nullptr;
        if (detailMethod && !stream->env->ExceptionCheck()) {
            auto detailString = static_cast<jstring>(stream->env->CallObjectMethod(stream->source, detailMethod));
            if (!stream->env->ExceptionCheck() && detailString) {
                const char *chars = stream->env->GetStringUTFChars(detailString, nullptr);
                if (chars) { detail = chars; stream->env->ReleaseStringUTFChars(detailString, chars); }
                stream->env->DeleteLocalRef(detailString);
            } else if (stream->env->ExceptionCheck()) stream->env->ExceptionClear();
        } else if (stream->env->ExceptionCheck()) stream->env->ExceptionClear();
        reportPhase(stream, (std::string("No direct SCSI title key for ") + vobName + " scrambledSectorLba=" +
                             std::to_string(keyLba) + ": " + detail + "; retaining libdvdcss fallback").c_str());
        if (array) stream->env->DeleteLocalRef(array);
        return false;
    }
    uint8_t key[5]; stream->env->GetByteArrayRegion(array, 0, 5, reinterpret_cast<jbyte *>(key));
    stream->env->DeleteLocalRef(array);
    if (stream->env->ExceptionCheck()) { stream->env->ExceptionClear(); return false; }
    char dir[4096];
    std::snprintf(dir, sizeof(dir), "%s", cacheDirectory);
    if ((mkdir(root, 0700) && errno != EEXIST) || (mkdir(dir, 0700) && errno != EEXIST)) return false;
    // Upstream libdvdcss formats the block cache filename with an eight-digit
    // hexadecimal precision ("%.8x"). Keep this identical: a different
    // width creates a valid-looking cache file that libdvdcss never opens.
    char path[4096]; if(std::snprintf(path,sizeof(path),"%s/%08x",dir,(uint32_t)cacheLba)>=(int)sizeof(path)) return false;
    int fd=open(path,O_WRONLY|O_CREAT|O_TRUNC|O_CLOEXEC,0600); if(fd<0) return false;
    char line[17]; int len=std::snprintf(line,sizeof(line),"%02x:%02x:%02x:%02x:%02x\r\n",key[0],key[1],key[2],key[3],key[4]);
    ssize_t n=write(fd,line,(size_t)len); fsync(fd); close(fd); if(n!=len) return false;
    reportPhase(stream,(std::string("Direct SCSI title key recovered and cached for ")+vobName+
                        " scrambledSectorLba="+std::to_string(keyLba)+
                        " cacheTitleStartLba="+std::to_string(cacheLba)+
                        " cacheFile="+path).c_str());
    return true;
}

void throwIo(JNIEnv *env, const std::string &message) {
    jclass exceptionClass = env->FindClass("java/io/IOException");
    if (exceptionClass) env->ThrowNew(exceptionClass, message.c_str());
}

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_javaVm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeLibraryVersion(JNIEnv *env, jobject) {
    return env->NewStringUTF(dvdnav_version());
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeOpenRawDiscSession(JNIEnv *env, jobject, jobject source,
                                                                  jlong capacityBlocks) {
    if (!source || capacityBlocks <= 0 || !g_javaVm) {
        throwIo(env, "Invalid USB source or DVD capacity for raw-sector playback");
        return 0;
    }
    jclass sourceClass = env->GetObjectClass(source);
    jmethodID readSectors = sourceClass ? env->GetMethodID(sourceClass, "readSectors", "(JI)[B") : nullptr;
    if (!readSectors || env->ExceptionCheck()) return 0;
    auto session = std::make_unique<RawDiscSession>();
    session->vm = g_javaVm;
    session->source = env->NewGlobalRef(source);
    session->readSectors = readSectors;
    session->capacityBlocks = static_cast<uint64_t>(capacityBlocks);
    if (!session->source) {
        throwIo(env, "Could not retain the USB drive for VLC DVD navigation");
        return 0;
    }
    return reinterpret_cast<jlong>(session.release());
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeOpenNavigationSession(JNIEnv *env, jobject, jobject source,
                                                                     jlong capacityBlocks) {
    if (!source || capacityBlocks <= 0 || !g_javaVm) {
        throwIo(env, "Invalid USB source or DVD capacity for native navigation");
        return 0;
    }
    jclass sourceClass = env->GetObjectClass(source);
    jmethodID readSectors = sourceClass ? env->GetMethodID(sourceClass, "readSectors", "(JI)[B") : nullptr;
    if (!readSectors || env->ExceptionCheck()) return 0;
    auto session = std::make_unique<NavigationSession>();
    session->vm = g_javaVm;
    session->source = env->NewGlobalRef(source);
    session->readSectors = readSectors;
    session->capacityBlocks = static_cast<uint64_t>(capacityBlocks);
    if (!session->source) {
        throwIo(env, "Could not retain the USB drive for direct DVD navigation");
        return 0;
    }
    dvd_reader_stream_cb callbacks{navigationStreamSeek, navigationStreamRead, nullptr};
    const dvdnav_status_t result = dvdnav_open_stream2(&session->navigation, session.get(), nullptr, &callbacks);
    if (result != DVDNAV_STATUS_OK || !session->navigation) {
        env->DeleteGlobalRef(session->source);
        throwIo(env, "libdvdnav could not open a persistent USB stream: " +
                       (session->lastError.empty() ? std::string("navigation initialization failed") : session->lastError));
        return 0;
    }
    dvdnav_set_readahead_flag(session->navigation, 1);
    return reinterpret_cast<jlong>(session.release());
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCreateCallbackMedia(JNIEnv *env, jobject, jlong vlcInstance,
                                                                   jlong nativeHandle) {
    auto *session = reinterpret_cast<NavigationSession *>(nativeHandle);
    if (!session || !vlcInstance) {
        throwIo(env, "Missing LibVLC instance or DVD navigation session");
        return 0;
    }
    if (!g_vlcCssLibrary) g_vlcCssLibrary = dlopen("libvlc.so", RTLD_NOW | RTLD_LOCAL);
    auto create = g_vlcCssLibrary
        ? reinterpret_cast<VlcMediaNewCallbacks>(dlsym(g_vlcCssLibrary, "libvlc_media_new_callbacks")) : nullptr;
    if (!create) {
        throwIo(env, "This LibVLC build does not export the public custom-media callback API");
        return 0;
    }
    void *media = create(reinterpret_cast<void *>(vlcInstance), callbackMediaOpen, callbackMediaRead,
                         nullptr, callbackMediaClose, session);
    if (!media) throwIo(env, "LibVLC could not create a callback-backed DVD media stream");
    return reinterpret_cast<jlong>(media);
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCreateRawDiscMedia(JNIEnv *env, jobject, jlong vlcInstance,
                                                                  jlong nativeHandle, jboolean hardwareDecode) {
    auto *session = reinterpret_cast<RawDiscSession *>(nativeHandle);
    if (!session || !vlcInstance || session->closed) {
        throwIo(env, "Missing LibVLC instance or raw USB DVD session");
        return 0;
    }
    if (!g_vlcCssLibrary) g_vlcCssLibrary = dlopen("libvlc.so", RTLD_NOW | RTLD_LOCAL);
    auto create = g_vlcCssLibrary
        ? reinterpret_cast<VlcMediaNewCallbacks>(dlsym(g_vlcCssLibrary, "libvlc_media_new_callbacks")) : nullptr;
    auto addOption = g_vlcCssLibrary
        ? reinterpret_cast<VlcMediaAddOption>(dlsym(g_vlcCssLibrary, "libvlc_media_add_option")) : nullptr;
    if (!create || !addOption) {
        throwIo(env, "This LibVLC build does not export callback media and option APIs required by its DVD demuxer");
        return 0;
    }
    void *media = create(reinterpret_cast<void *>(vlcInstance), rawDiscMediaOpen, rawDiscMediaRead,
                         rawDiscMediaSeek, rawDiscMediaClose, session);
    if (!media) {
        throwIo(env, "LibVLC could not create a raw USB DVD media stream");
        return 0;
    }
    // Feed the raw sector device to VLC's own dvdnav demuxer. This preserves
    // its DVD event, menu SPU/CLUT, cell timing, still-frame, and button logic.
    addOption(media, ":demux=dvd");
    addOption(media, ":dvdnav-menu=true");
    addOption(media, ":file-caching=1500");
    addOption(media, ":network-caching=1500");
    // VLC's generic prefetch defaults to 16 MiB buffer and 16 MiB reads.
    // On a seek-heavy DVD menu, each navigation seek can refill that entire
    // buffer from the optical drive before the first frame is presented.
    // Keep read-ahead bounded to four playback callback chunks (512 KiB).
    addOption(media, ":prefetch-buffer-size=512");
    addOption(media, ":prefetch-read-size=131072");
    // Expose both paths for diagnosis. The hardware preference keeps VLC's
    // normal module fallback; avcodec forces its bundled software decoder.
    addOption(media, hardwareDecode ? ":codec=mediacodec_ndk,all" : ":codec=avcodec");
    return reinterpret_cast<jlong>(media);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeSetCallbackMediaOnPlayer(JNIEnv *env, jobject, jlong player,
                                                                         jlong callbackMedia) {
    if (!player || !callbackMedia) return JNI_FALSE;
    if (!g_vlcCssLibrary) g_vlcCssLibrary = dlopen("libvlc.so", RTLD_NOW | RTLD_LOCAL);
    auto setMedia = g_vlcCssLibrary
        ? reinterpret_cast<VlcMediaPlayerSetMedia>(dlsym(g_vlcCssLibrary, "libvlc_media_player_set_media")) : nullptr;
    if (!setMedia) {
        throwIo(env, "Could not find LibVLC's public media-player set-media function");
        return JNI_FALSE;
    }
    setMedia(reinterpret_cast<void *>(player), reinterpret_cast<void *>(callbackMedia));
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeReleaseCallbackMedia(JNIEnv *, jobject, jlong callbackMedia) {
    if (!callbackMedia) return;
    if (!g_vlcCssLibrary) g_vlcCssLibrary = dlopen("libvlc.so", RTLD_NOW | RTLD_LOCAL);
    auto release = g_vlcCssLibrary
        ? reinterpret_cast<VlcMediaRelease>(dlsym(g_vlcCssLibrary, "libvlc_media_release")) : nullptr;
    if (release) release(reinterpret_cast<void *>(callbackMedia));
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeNavigationAction(JNIEnv *env, jobject, jlong nativeHandle,
                                                                jint action) {
    auto *session = reinterpret_cast<NavigationSession *>(nativeHandle);
    if (!session) return env->NewStringUTF("DVD navigation session is closed");
    std::lock_guard<std::mutex> guard(session->mutex);
    if (session->closed || !session->navigation) return env->NewStringUTF("DVD navigation session is closed");
    dvdnav_status_t result = DVDNAV_STATUS_ERR;
    pci_t *pci = dvdnav_get_current_nav_pci(session->navigation);
    switch (action) {
        case 0: result = pci ? dvdnav_upper_button_select(session->navigation, pci) : DVDNAV_STATUS_ERR; break;
        case 1: result = pci ? dvdnav_lower_button_select(session->navigation, pci) : DVDNAV_STATUS_ERR; break;
        case 2: result = pci ? dvdnav_left_button_select(session->navigation, pci) : DVDNAV_STATUS_ERR; break;
        case 3: result = pci ? dvdnav_right_button_select(session->navigation, pci) : DVDNAV_STATUS_ERR; break;
        case 4: result = pci ? dvdnav_button_activate(session->navigation, pci) : DVDNAV_STATUS_ERR; break;
        case 5: result = dvdnav_menu_call(session->navigation, DVD_MENU_Root); break;
        case 6: result = dvdnav_next_pg_search(session->navigation); break;
        case 7: result = dvdnav_prev_pg_search(session->navigation); break;
        default: return env->NewStringUTF("Unknown DVD navigation action");
    }
    if (result == DVDNAV_STATUS_OK) {
        session->userAction = true;
        session->skipStill = action >= 4;
        session->wake.notify_all();
        return env->NewStringUTF("ok");
    }
    const char *detail = dvdnav_err_to_string(session->navigation);
    return env->NewStringUTF(detail ? detail : "libdvdnav rejected the menu action");
}

extern "C" JNIEXPORT jintArray JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCurrentHighlightArea(JNIEnv *env, jobject, jlong nativeHandle) {
    auto *session = reinterpret_cast<NavigationSession *>(nativeHandle);
    jint values[5] = {0, 0, 0, 0, 0};
    if (session) {
        std::lock_guard<std::mutex> guard(session->mutex);
        if (!session->closed && session->navigation) {
            int32_t button = 0;
            pci_t *pci = dvdnav_get_current_nav_pci(session->navigation);
            if (pci && dvdnav_get_current_highlight(session->navigation, &button) == DVDNAV_STATUS_OK && button > 0) {
                dvdnav_highlight_area_t area{};
                if (dvdnav_get_highlight_area(pci, button, 1, &area) == DVDNAV_STATUS_OK) {
                    values[0] = area.sx;
                    values[1] = area.sy;
                    values[2] = area.ex;
                    values[3] = area.ey;
                    values[4] = button;
                }
            }
        }
    }
    jintArray result = env->NewIntArray(5);
    if (result) env->SetIntArrayRegion(result, 0, 5, values);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeNavigationDiagnostics(JNIEnv *env, jobject, jlong nativeHandle) {
    auto *session = reinterpret_cast<NavigationSession *>(nativeHandle);
    if (!session) return env->NewStringUTF("session=<closed>");
    std::lock_guard<std::mutex> guard(session->mutex);
    int32_t title = -1;
    int32_t part = -1;
    if (session->navigation) dvdnav_current_title_info(session->navigation, &title, &part);
    std::string report = "closed=" + std::string(session->closed ? "true" : "false") +
        " ended=" + std::string(session->ended ? "true" : "false") +
        " capacityBlocks=" + std::to_string(session->capacityBlocks) +
        " discPositionBytes=" + std::to_string(session->discPositionBytes) +
        " pendingBytes=" + std::to_string(session->pendingBytes - session->pendingOffset) +
        " events{block=" + std::to_string(session->blockEvents) +
        ",nav=" + std::to_string(session->navPacketEvents) +
        ",still=" + std::to_string(session->stillFrameEvents) +
        ",highlight=" + std::to_string(session->highlightEvents) +
        ",clut=" + std::to_string(session->clutEvents) +
        ",spuChange=" + std::to_string(session->spuChangeEvents) +
        ",audioChange=" + std::to_string(session->audioChangeEvents) +
        ",vts=" + std::to_string(session->vtsChangeEvents) +
        ",cell=" + std::to_string(session->cellChangeEvents) +
        ",wait=" + std::to_string(session->waitEvents) +
        ",hop=" + std::to_string(session->hopEvents) +
        ",other=" + std::to_string(session->otherEvents) + "}" +
        " title=" + std::to_string(title) + " part=" + std::to_string(part);
    if (!session->lastError.empty()) report += " lastError='" + session->lastError + "'";
    if (session->navigation) {
        const char *detail = dvdnav_err_to_string(session->navigation);
        if (detail && *detail) report += " libdvdnav='" + std::string(detail) + "'";
    }
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCancelNavigationSession(JNIEnv *, jobject, jlong nativeHandle) {
    auto *session = reinterpret_cast<NavigationSession *>(nativeHandle);
    if (!session) return;
    session->closed.store(true);
    session->wake.notify_all();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCloseNavigationSession(JNIEnv *env, jobject, jlong nativeHandle) {
    auto *session = reinterpret_cast<NavigationSession *>(nativeHandle);
    if (!session) return;
    session->closed.store(true);
    session->wake.notify_all();
    {
        std::lock_guard<std::mutex> guard(session->mutex);
        if (session->navigation) dvdnav_close(session->navigation);
        session->navigation = nullptr;
    }
    if (session->source) env->DeleteGlobalRef(session->source);
    delete session;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeRawDiscDiagnostics(JNIEnv *env, jobject, jlong nativeHandle) {
    auto *session = reinterpret_cast<RawDiscSession *>(nativeHandle);
    if (!session) return env->NewStringUTF("session=<closed>");
    std::lock_guard<std::mutex> guard(session->mutex);
    std::string report = "closed=" + std::string(session->closed ? "true" : "false") +
        " capacityBlocks=" + std::to_string(session->capacityBlocks) +
        " positionBytes=" + std::to_string(session->positionBytes) +
        " readCalls=" + std::to_string(session->readCalls) +
        " seekCalls=" + std::to_string(session->seekCalls) +
        " bytesRead=" + std::to_string(session->bytesRead) +
        " playbackReadChunkSectors=" + std::to_string(kPlaybackReadChunkSectors) +
        " largeReadFallbacks=" + std::to_string(session->largeReadFallbacks) +
        " lastReadLba=" + std::to_string(session->lastReadLba) +
        " callbackOpens=" + std::to_string(session->openCalls) +
        " callbackCloses=" + std::to_string(session->closeCalls) +
        " activeCallbackReaders=" + std::to_string(session->activeReaders);
    if (!session->lastError.empty()) report += " lastError='" + session->lastError + "'";
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCancelRawDiscSession(JNIEnv *, jobject, jlong nativeHandle) {
    auto *session = reinterpret_cast<RawDiscSession *>(nativeHandle);
    if (session) session->closed.store(true);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCloseRawDiscSession(JNIEnv *env, jobject, jlong nativeHandle) {
    auto *session = reinterpret_cast<RawDiscSession *>(nativeHandle);
    if (!session) return;
    session->closed.store(true);
    if (session->source) env->DeleteGlobalRef(session->source);
    delete session;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_chromedvd_player_DvdNavigation_configureCss(JNIEnv *env, jobject, jstring cacheDirectory) {
    const char *cachePath = env->GetStringUTFChars(cacheDirectory, nullptr);
    if (cachePath == nullptr) return JNI_FALSE;

    const int methodResult = setenv("DVDCSS_METHOD", "title", 1);
    const int cacheResult = setenv("DVDCSS_CACHE", cachePath, 1);
    const int verboseResult = setenv("DVDCSS_VERBOSE", "2", 1);
    // DVDOpenFile otherwise eagerly cracks keys for every title set before
    // opening the first VOB. On USB optical drives this can take minutes and
    // prevents playback from reaching the selected menu/title. Keep libdvdcss
    // title-key handling enabled, but let DVDReadBlocks request keys lazily.
    const int lazyKeysResult = setenv("DVDREAD_NOKEYS", "1", 1);
    env->ReleaseStringUTFChars(cacheDirectory, cachePath);
    if (methodResult != 0 || cacheResult != 0 || verboseResult != 0 || lazyKeysResult != 0) return JNI_FALSE;
    if (!g_vlcCssLibrary) g_vlcCssLibrary = dlopen("libvlc.so", RTLD_NOW | RTLD_LOCAL);
    return g_vlcCssLibrary && dlsym(g_vlcCssLibrary, "dvdcss_open_stream") ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeProbeVobPath(JNIEnv *env, jobject, jstring pathString,
                                                           jint proxyFd) {
    if (!pathString) return env->NewStringUTF("path is null");
    const char *path = env->GetStringUTFChars(pathString, nullptr);
    if (!path) return nullptr;

    struct stat linkInfo{};
    const int linkResult = lstat(path, &linkInfo);
    const int linkError = linkResult == 0 ? 0 : errno;

    char linkTarget[512]{};
    const ssize_t linkLength = linkResult == 0 && S_ISLNK(linkInfo.st_mode)
        ? readlink(path, linkTarget, sizeof(linkTarget) - 1) : -1;
    if (linkLength >= 0) linkTarget[linkLength] = '\0';

    struct stat targetInfo{};
    const int statResult = stat(path, &targetInfo);
    const int statError = statResult == 0 ? 0 : errno;

    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    const int openError = fd < 0 ? errno : 0;
    struct stat openedInfo{};
    const int fstatResult = fd >= 0 ? fstat(fd, &openedInfo) : -1;
    const int fstatError = fstatResult == 0 ? 0 : errno;
    if (fd >= 0) close(fd);

    const int duplicateFd = proxyFd >= 0 ? dup(proxyFd) : -1;
    const int duplicateError = duplicateFd < 0 ? errno : 0;
    struct stat duplicateInfo{};
    const int duplicateStatResult = duplicateFd >= 0 ? fstat(duplicateFd, &duplicateInfo) : -1;
    const int duplicateStatError = duplicateStatResult == 0 ? 0 : errno;
    uint8_t sample[DVD_VIDEO_LB_LEN]{};
    const ssize_t sampleBytes = duplicateFd >= 0 ? pread(duplicateFd, sample, sizeof(sample), 0) : -1;
    const int sampleError = sampleBytes >= 0 ? 0 : errno;
    if (duplicateFd >= 0) close(duplicateFd);

    std::string result = "path='" + std::string(path) + "'";
    result += " lstat=" + std::string(linkResult == 0 ? "ok" : "failed");
    if (linkResult == 0) result += " mode=" + std::to_string(static_cast<unsigned long>(linkInfo.st_mode));
    else result += " errno=" + std::to_string(linkError) + "('" + std::string(std::strerror(linkError)) + "')";
    if (linkLength >= 0) result += " symlinkTarget='" + std::string(linkTarget) + "'";
    result += " stat=" + std::string(statResult == 0 ? "ok" : "failed");
    if (statResult == 0) result += " targetSize=" + std::to_string(static_cast<long long>(targetInfo.st_size));
    else result += " errno=" + std::to_string(statError) + "('" + std::string(std::strerror(statError)) + "')";
    result += " open=" + std::string(fd >= 0 ? "ok" : "failed");
    if (fd < 0) result += " errno=" + std::to_string(openError) + "('" + std::string(std::strerror(openError)) + "')";
    else if (fstatResult == 0) result += " openedSize=" + std::to_string(static_cast<long long>(openedInfo.st_size));
    else result += " fstatErrno=" + std::to_string(fstatError) + "('" + std::string(std::strerror(fstatError)) + "')";
    result += " proxyFd=" + std::to_string(proxyFd) + " dup=" + std::string(duplicateFd >= 0 ? "ok" : "failed");
    if (duplicateFd < 0) result += " errno=" + std::to_string(duplicateError) + "('" + std::string(std::strerror(duplicateError)) + "')";
    else if (duplicateStatResult == 0) result += " dupSize=" + std::to_string(static_cast<long long>(duplicateInfo.st_size));
    else result += " dupFstatErrno=" + std::to_string(duplicateStatError) + "('" + std::string(std::strerror(duplicateStatError)) + "')";
    result += " dupPread=" + std::to_string(static_cast<long long>(sampleBytes));
    if (sampleBytes < 0) result += " errno=" + std::to_string(sampleError) + "('" + std::string(std::strerror(sampleError)) + "')";

    env->ReleaseStringUTFChars(pathString, path);
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeSetVlcLogFile(JNIEnv *env, jobject, jlong instance,
                                                             jstring path) {
    if (!instance || !path) return JNI_FALSE;
    if (!g_vlcCssLibrary) g_vlcCssLibrary = dlopen("libvlc.so", RTLD_NOW | RTLD_LOCAL);
    auto setFile = g_vlcCssLibrary
        ? reinterpret_cast<LibVlcLogSetFile>(dlsym(g_vlcCssLibrary, "libvlc_log_set_file"))
        : nullptr;
    if (!setFile) return JNI_FALSE;
    const char *filePath = env->GetStringUTFChars(path, nullptr);
    if (!filePath) return JNI_FALSE;
    {
        std::lock_guard<std::mutex> guard(g_vlcLogMutex);
        if (g_vlcLogFile && g_vlcLogInstance != reinterpret_cast<void *>(instance)) {
            env->ReleaseStringUTFChars(path, filePath);
            return JNI_FALSE;
        }
        // A player can start several media sessions while reusing one
        // LibVLC instance. Rebind its logger to a fresh file each time;
        // otherwise diagnostics silently show the first attempt only.
        FILE *file = std::fopen(filePath, "w");
        env->ReleaseStringUTFChars(path, filePath);
        if (!file) return JNI_FALSE;
        FILE *previousFile = g_vlcLogFile;
        setFile(reinterpret_cast<void *>(instance), file);
        g_vlcLogInstance = reinterpret_cast<void *>(instance);
        g_vlcLogFile = file;
        if (previousFile) {
            std::fflush(previousFile);
            std::fclose(previousFile);
        }
    }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCloseVlcLogFile(JNIEnv *, jobject, jlong instance) {
    closeVlcLogFile(reinterpret_cast<void *>(instance));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeFlushVlcLogFile(JNIEnv *, jobject, jlong instance) {
    flushVlcLogFile(reinterpret_cast<void *>(instance));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeSetCropGeometry(JNIEnv *env, jobject, jlong player,
                                                               jstring geometry) {
    if (player == 0) return JNI_FALSE;
    if (!g_vlcCssLibrary) g_vlcCssLibrary = dlopen("libvlc.so", RTLD_NOW | RTLD_LOCAL);
    auto setCropGeometry = g_vlcCssLibrary
        ? reinterpret_cast<LibVlcVideoSetCropGeometry>(dlsym(g_vlcCssLibrary, "libvlc_video_set_crop_geometry"))
        : nullptr;
    if (!setCropGeometry) return JNI_FALSE;
    const char *geometryChars = geometry ? env->GetStringUTFChars(geometry, nullptr) : nullptr;
    if (geometry && !geometryChars) return JNI_FALSE;
    setCropGeometry(reinterpret_cast<void *>(player), geometryChars);
    if (geometryChars) env->ReleaseStringUTFChars(geometry, geometryChars);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeStageUsbDvd(JNIEnv *env, jobject, jobject source,
                                                           jstring targetDirectory, jobject progressListener,
                                                           jlong capacityBlocks) {
    if (!source || !targetDirectory || !g_vlcCssLibrary || !dlsym(g_vlcCssLibrary, "dvdcss_open_stream")) {
        throwIo(env, "VLC's CSS stream reader is not available");
        return nullptr;
    }
    jclass sourceClass = env->GetObjectClass(source);
    jmethodID readSectors = env->GetMethodID(sourceClass, "readSectors", "(JI)[B");
    jclass listenerClass = progressListener ? env->GetObjectClass(progressListener) : nullptr;
    jmethodID progressMethod = listenerClass
        ? env->GetMethodID(listenerClass, "onDvdCopyProgress", "(Ljava/lang/String;JJ)V") : nullptr;
    jmethodID phaseMethod = listenerClass
        ? env->GetMethodID(listenerClass, "onDvdCopyPhase", "(Ljava/lang/String;)V") : nullptr;
    if (!readSectors || env->ExceptionCheck()) return nullptr;
    const char *target = env->GetStringUTFChars(targetDirectory, nullptr);
    if (!target) return nullptr;

    UsbStream stream{env, source, readSectors, progressListener, progressMethod, phaseMethod, 0,
                     static_cast<uint64_t>(capacityBlocks)};
    dvd_reader_stream_cb callbacks{streamSeek, streamRead, nullptr};

    reportPhase(&stream, "Opening DVD navigation and reading disc control data");
    dvdnav_t *navigation = nullptr;
    if (dvdnav_open_stream2(&navigation, &stream, nullptr, &callbacks) != DVDNAV_STATUS_OK || !navigation) {
        env->ReleaseStringUTFChars(targetDirectory, target);
        throwIo(env, "libdvdnav could not initialize DVD navigation over the USB sector stream");
        return nullptr;
    }
    dvdnav_close(navigation);

    reportPhase(&stream, "Opening DVD file reader and CSS processing");
    dvd_logger_cb logger{};
    logger.pf_log = dvdReaderLog;
    dvd_reader_t *dvd = DVDOpenStream2(&stream, &logger, &callbacks);
    if (!dvd) {
        env->ReleaseStringUTFChars(targetDirectory, target);
        throwIo(env, "libdvdread could not open the USB DVD stream. Check the disc and USB drive diagnostics.");
        return nullptr;
    }

    std::string directory(target);
    env->ReleaseStringUTFChars(targetDirectory, target);
    reportPhase(&stream, "Reading VIDEO_TS.IFO and DVD title map");
    std::string failure;
    bool okay = copyInfoFile(&stream, dvd, 0, DVD_READ_INFO_FILE, directory + "/VIDEO_TS.IFO", &failure);
    if (!okay) {
        DVDClose(dvd);
        throwIo(env, failure.empty() ? "Could not read the DVD manager IFO through the USB drive" : failure);
        return nullptr;
    }
    copyInfoFile(&stream, dvd, 0, DVD_READ_INFO_BACKUP_FILE, directory + "/VIDEO_TS.BUP", nullptr);
    seedDirectTitleKey(&stream, dvd, 0, DVD_READ_MENU_VOBS, "VIDEO_TS.VOB manager menu");
    okay = copyVobFiles(&stream, dvd, 0, DVD_READ_MENU_VOBS, directory, false, &failure, true);

    reportPhase(&stream, "Reading DVD manager title-set table");
    ifo_handle_t *vmgi = ifoOpenVMGI(dvd);
    const int titleSets = vmgi && vmgi->vmgi_mat ? vmgi->vmgi_mat->vmg_nr_of_title_sets : 0;
    if (vmgi) ifoClose(vmgi);
    const std::string tablePhase = std::string("DVD manager table read; title-set count=") + std::to_string(titleSets);
    reportPhase(&stream, tablePhase.c_str());
    if (titleSets <= 0 || titleSets > 99) okay = false;

    // Check the manager menu, title-set menu, and title VOBs independently.
    // The older staged-file player rendered menus, so these separate results
    // distinguish menu-sector CSS issues from title-sector issues.
    if (okay) {
        probeCssDecryption(&stream, dvd, 0, DVD_READ_MENU_VOBS, "VIDEO_TS.VOB manager menu");
        probeCssDecryption(&stream, dvd, 1, DVD_READ_MENU_VOBS, "VTS_01_0.VOB title menu");
        probeCssDecryption(&stream, dvd, 1, DVD_READ_TITLE_VOBS, "VTS_01_1.VOB title content");
    }

    int copiedFiles = 2;
    for (int title = 1; okay && title <= titleSets; ++title) {
        char phase[96];
        std::snprintf(phase, sizeof(phase), "Reading DVD title set %d of %d", title, titleSets);
        reportPhase(&stream, phase);
        const std::string ifoPath = directory + "/VTS_" +
                                    (title < 10 ? "0" : "") + std::to_string(title) + "_0.IFO";
        if (!copyInfoFile(&stream, dvd, title, DVD_READ_INFO_FILE, ifoPath, &failure)) { okay = false; break; }
        ++copiedFiles;
        const std::string backupPath = directory + "/VTS_" +
                                       (title < 10 ? "0" : "") + std::to_string(title) + "_0.BUP";
        copyInfoFile(&stream, dvd, title, DVD_READ_INFO_BACKUP_FILE, backupPath, nullptr);
        seedDirectTitleKey(&stream, dvd, title, DVD_READ_MENU_VOBS, "VTS menu VOB");
        seedDirectTitleKey(&stream, dvd, title, DVD_READ_TITLE_VOBS, "VTS title VOB");
        if (!copyVobFiles(&stream, dvd, title, DVD_READ_MENU_VOBS, directory, false, &failure, true)) { okay = false; break; }
        ++copiedFiles;
        if (!copyVobFiles(&stream, dvd, title, DVD_READ_TITLE_VOBS, directory, true, &failure, true)) { okay = false; break; }
    }
    DVDClose(dvd);
    if (!okay) {
        throwIo(env, failure.empty()
            ? "USB DVD sector reading or CSS processing failed while staging navigation and VOB files"
            : failure);
        return nullptr;
    }
    const std::string result = "Prepared DVD navigation files and live USB VOB streams (" +
                               std::to_string(copiedFiles) + " files).";
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeOpenUsbVob(JNIEnv *env, jobject, jobject source,
                                                          jlong capacityBlocks, jint title,
                                                          jboolean menuVob, jint part) {
    if (!source || capacityBlocks <= 0 || title < 0 || title > 99 || part < 0 || part > 9) {
        throwIo(env, "Invalid arguments for opening a live USB VOB stream");
        return 0;
    }
    jclass sourceClass = env->GetObjectClass(source);
    jmethodID readSectors = env->GetMethodID(sourceClass, "readSectors", "(JI)[B");
    if (!readSectors || env->ExceptionCheck()) return 0;

    auto handle = std::make_unique<UsbVobHandle>();
    jobject sourceGlobal = env->NewGlobalRef(source);
    if (!sourceGlobal) {
        throwIo(env, "Could not retain the USB drive for live VOB playback");
        return 0;
    }
    handle->stream = std::make_unique<UsbStream>(UsbStream{
        env, sourceGlobal, readSectors, nullptr, nullptr, nullptr, 0,
        static_cast<uint64_t>(capacityBlocks)});
    dvd_reader_stream_cb callbacks{streamSeek, streamRead, nullptr};
    dvd_logger_cb logger{};
    logger.pf_log = dvdReaderLog;
    handle->dvd = DVDOpenStream2(handle->stream.get(), &logger, &callbacks);
    if (!handle->dvd) {
        env->DeleteGlobalRef(sourceGlobal);
        throwIo(env, "libdvdread could not reopen the USB disc for live VOB playback");
        return 0;
    }

    const dvd_read_domain_t domain = menuVob ? DVD_READ_MENU_VOBS : DVD_READ_TITLE_VOBS;
    dvd_stat_t stat{};
    if (DVDFileStat(handle->dvd, title, domain, &stat) != 0 || stat.size <= 0) {
        DVDClose(handle->dvd);
        env->DeleteGlobalRef(sourceGlobal);
        throwIo(env, "Could not determine the live DVD VOB size");
        return 0;
    }
    const int parts = domain == DVD_READ_TITLE_VOBS ? std::max(1, std::min(9, stat.nr_parts)) : 1;
    if (part >= parts) {
        DVDClose(handle->dvd);
        env->DeleteGlobalRef(sourceGlobal);
        throwIo(env, "Requested live DVD VOB part is not present");
        return 0;
    }
    handle->sizeBytes = domain == DVD_READ_TITLE_VOBS ? stat.parts_size[part] : stat.size;
    for (int index = 0; index < part; ++index) {
        const int64_t bytes = stat.parts_size[index];
        handle->baseSector += static_cast<int>((bytes + kSectorSize - 1) / kSectorSize);
    }
    handle->file = DVDOpenFile(handle->dvd, title, domain);
    if (!handle->file || handle->sizeBytes <= 0) {
        if (handle->file) DVDCloseFile(handle->file);
        DVDClose(handle->dvd);
        env->DeleteGlobalRef(sourceGlobal);
        throwIo(env, "Could not open the live DVD VOB file");
        return 0;
    }
    return reinterpret_cast<jlong>(handle.release());
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeUsbVobSize(JNIEnv *env, jobject, jlong nativeHandle) {
    auto *handle = reinterpret_cast<UsbVobHandle *>(nativeHandle);
    if (!handle) {
        throwIo(env, "Live USB VOB stream is closed");
        return 0;
    }
    return static_cast<jlong>(handle->sizeBytes);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeReadUsbVob(JNIEnv *env, jobject, jlong nativeHandle,
                                                          jlong offset, jint requestedBytes) {
    auto *handle = reinterpret_cast<UsbVobHandle *>(nativeHandle);
    if (!handle || offset < 0 || requestedBytes < 0) {
        throwIo(env, "Invalid request for live USB VOB data");
        return nullptr;
    }
    std::lock_guard<std::mutex> guard(handle->mutex);
    handle->stream->env = env;
    if (offset >= handle->sizeBytes || requestedBytes == 0) return env->NewByteArray(0);

    const int outputBytes = static_cast<int>(std::min<int64_t>(requestedBytes, handle->sizeBytes - offset));
    std::vector<uint8_t> output(static_cast<size_t>(outputBytes));
    int outputOffset = 0;
    while (outputOffset < outputBytes) {
        const int64_t fileByteOffset = offset + outputOffset;
        const int sectorOffset = static_cast<int>(fileByteOffset % kSectorSize);
        const int64_t firstSector = handle->baseSector + fileByteOffset / kSectorSize;
        const int needed = (sectorOffset + outputBytes - outputOffset + kSectorSize - 1) / kSectorSize;
        const int sectors = std::min(needed, 32);
        std::vector<uint8_t> raw(static_cast<size_t>(sectors) * kSectorSize);
        handle->stream->lastReadError.clear();
        handle->stream->lastReaderLog.clear();
        // Use the regular reader here so CSS title-key handling runs for each
        // requested VOB range. DVDReadBlocksRaw intentionally returns the
        // scrambled bytes and would make the proxy stream unplayable.
        const ssize_t got = DVDReadBlocks(handle->file, static_cast<int>(firstSector),
                                          static_cast<size_t>(sectors), raw.data());
        if (got != sectors) {
            const std::string detail = "Live USB VOB sector read failed: VOB offset=" +
                std::to_string(fileByteOffset) + " baseSector=" + std::to_string(handle->baseSector) +
                " fileSector=" + std::to_string(firstSector) + " requestedSectors=" +
                std::to_string(sectors) + " returnedSectors=" + std::to_string(got) +
                "; streamSeekCalls=" + std::to_string(handle->stream->seekCalls) +
                " lastSeekBytePosition=" + std::to_string(handle->stream->lastSeekPositionBytes) +
                " streamReadCalls=" + std::to_string(handle->stream->readCalls) +
                (handle->stream->lastReadError.empty()
                    ? std::string("; libdvdread returned a short/failed read without a USB callback error")
                    : std::string("; ") + handle->stream->lastReadError) +
                (handle->stream->lastReaderLog.empty()
                    ? std::string()
                    : std::string("; libdvdread/libdvdcss: ") + handle->stream->lastReaderLog);
            throwIo(env, detail);
            return nullptr;
        }
        const int available = sectors * kSectorSize - sectorOffset;
        const int copyBytes = std::min(available, outputBytes - outputOffset);
        std::copy(raw.begin() + sectorOffset, raw.begin() + sectorOffset + copyBytes,
                  output.begin() + outputOffset);
        outputOffset += copyBytes;
    }

    jbyteArray result = env->NewByteArray(outputBytes);
    if (result) env->SetByteArrayRegion(result, 0, outputBytes, reinterpret_cast<const jbyte *>(output.data()));
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCloseUsbVob(JNIEnv *env, jobject, jlong nativeHandle) {
    auto *handle = reinterpret_cast<UsbVobHandle *>(nativeHandle);
    if (!handle) return;
    {
        std::lock_guard<std::mutex> guard(handle->mutex);
        if (handle->file) DVDCloseFile(handle->file);
        if (handle->dvd) DVDClose(handle->dvd);
        handle->file = nullptr;
        handle->dvd = nullptr;
    }
    if (handle->stream && handle->stream->source) env->DeleteGlobalRef(handle->stream->source);
    delete handle;
}
