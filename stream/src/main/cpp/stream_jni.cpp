// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
extern "C" {
#include "Limelight.h"
}
#include <openssl/ssl.h>
#include <openssl/pem.h>
#include <openssl/rsa.h>
#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <pthread.h>
#include <unistd.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <arpa/inet.h>
#include <cerrno>
#include <chrono>
#include <string>
#include <vector>
#include <mutex>
#include <atomic>
#include <cstring>
#include <algorithm>
#include <array>
#include <unordered_map>

static JavaVM* vm;
static jobject owner;
static jmethodID openMethod, openUdpMethod, setupMethod, frameBufMethod, eventMethod, stoppedMethod, audioSetupMethod, audioDataMethod, receivedMethod;
static std::mutex inputMutex;
static bool acceptingInput;
static std::atomic<long long> audioPackets{0}, receivedBytes{0};
// Whether the Java side plays audio; when it does not, packets are counted and dropped without a JNI call.
static std::atomic<bool> audioEnabled{false};
static void receivedMedia(int bytes) { receivedBytes += bytes; }
static void publishReceived(JNIEnv* e) {
    auto count = receivedBytes.exchange(0);
    if (count > 0) e->CallVoidMethod(owner, receivedMethod, (jlong)count);
    if (e->ExceptionCheck()) e->ExceptionClear();
}
static std::atomic<long long> fecFailureEvents{0}, idrRequestsSent{0};
// moonlight-common-c calls back from its own threads, hundreds of times a second. Such a thread is
// attached to the VM once and detached when the thread ends (the key's destructor), not around each call.
static pthread_key_t jniDetachKey;
static JNIEnv* threadEnv() {
    JNIEnv* e = nullptr;
    if (vm->GetEnv((void**)&e, JNI_VERSION_1_6) == JNI_OK) return e;
    if (vm->AttachCurrentThread(&e, nullptr) != JNI_OK) return nullptr;
    pthread_setspecific(jniDetachKey, reinterpret_cast<void*>(1));
    return e;
}
static void event(int kind, int stage, int code) {
    auto e = threadEnv();
    if (!e || !owner) return;
    e->CallVoidMethod(owner, eventMethod, kind, stage, code);
    if (e->ExceptionCheck()) e->ExceptionClear();
}
static int openTcp(unsigned short port) {
    auto e = threadEnv();
    if (!e || !owner) { errno = ECONNREFUSED; return -1; }
    int fd = e->CallIntMethod(owner, openMethod, (int)port);
    if (e->ExceptionCheck()) { e->ExceptionClear(); fd = -1; }
    if (fd < 0) errno = ECONNREFUSED;
    return fd;
}
static int openUdp(unsigned char flow) {
    auto e = threadEnv();
    if (!e || !owner) { errno = ECONNREFUSED; return -1; }
    int fd = e->CallIntMethod(owner, openUdpMethod, (int)flow);
    if (e->ExceptionCheck()) { e->ExceptionClear(); fd = -1; }
    if (fd < 0) errno = ECONNREFUSED;
    return fd;
}
static int setup(int format, int w, int h, int fps, void*, int) {
    auto e = threadEnv();
    if (!e || !owner) return -200;
    bool ok = e->CallBooleanMethod(owner, setupMethod, format, w, h, fps);
    if (e->ExceptionCheck()) { e->ExceptionClear(); ok = false; }
    return ok ? 0 : -200;
}
// Each frame is assembled in one native buffer that Java sees as a direct ByteBuffer, so a frame costs
// no Java array and no copy through JNI. Only the one decoder thread calls submit.
static std::vector<uint8_t> videoFrameBuf;
static jobject videoFrameDirect = nullptr;
static void releaseVideoFrameBuffer(JNIEnv* e) {
    if (videoFrameDirect) { e->DeleteGlobalRef(videoFrameDirect); videoFrameDirect = nullptr; }
    std::vector<uint8_t>().swap(videoFrameBuf);
}
static int submit(PDECODE_UNIT unit) {
    const size_t maxFrame = 16 * 1024 * 1024;
    if (unit->fullLength <= 0 || static_cast<size_t>(unit->fullLength) > maxFrame) return DR_NEED_IDR;
    auto e = threadEnv();
    if (!e || !owner) return DR_NEED_IDR;
    const size_t length = static_cast<size_t>(unit->fullLength);
    if (!videoFrameDirect || length > videoFrameBuf.size()) {
        size_t capacity = std::min(maxFrame, std::max(length, std::max<size_t>(256 * 1024, videoFrameBuf.size() * 2)));
        releaseVideoFrameBuffer(e);
        videoFrameBuf.resize(capacity);
        jobject local = e->NewDirectByteBuffer(videoFrameBuf.data(), static_cast<jlong>(capacity));
        if (!local) { if (e->ExceptionCheck()) e->ExceptionClear(); releaseVideoFrameBuffer(e); return DR_NEED_IDR; }
        videoFrameDirect = e->NewGlobalRef(local);
        e->DeleteLocalRef(local);
        if (!videoFrameDirect) { releaseVideoFrameBuffer(e); return DR_NEED_IDR; }
    }
    size_t offset = 0;
    for (auto p = unit->bufferList; p; p = p->next) {
        if (p->length < 0 || static_cast<size_t>(p->length) > length - offset) return DR_NEED_IDR;
        memcpy(videoFrameBuf.data() + offset, p->data, p->length); offset += p->length;
    }
    if (offset != length) return DR_NEED_IDR;
    bool ok = e->CallBooleanMethod(owner, frameBufMethod, videoFrameDirect, (jint)length, (jlong)unit->presentationTimeUs,
        unit->frameNumber, unit->frameType == FRAME_TYPE_IDR);
    if (e->ExceptionCheck()) { e->ExceptionClear(); ok = false; }
    return ok ? DR_OK : DR_NEED_IDR;
}
static void stageStarting(int stage) { event(0, stage, 0); }
static void stageFailed(int stage, int code) { event(1, stage, code); }
static void started() {
    { std::lock_guard<std::mutex> lock(inputMutex); acceptingInput = true; }
    event(2, 0, 0);
}
static void terminated(int code) { event(3, 0, code); }
static void silentLog(const char* format, ...) {
    // Count fixed diagnostic events; never format/log native arguments or URLs.
    if (strncmp(format, "Unrecoverable frame ", 20) == 0) ++fecFailureEvents;
    if (strcmp(format, "IDR frame request sent\n") == 0) ++idrRequestsSent;
}
static int audioInit(int, const POPUS_MULTISTREAM_CONFIGURATION config, void*, int) {
    auto e = threadEnv();
    if (!e || !owner) return 0;
    auto mapping = e->NewByteArray(config->channelCount);
    if (mapping) {
        e->SetByteArrayRegion(mapping, 0, config->channelCount, (jbyte*)config->mapping);
        e->CallVoidMethod(owner, audioSetupMethod, config->sampleRate, config->channelCount,
            config->streams, config->coupledStreams, config->samplesPerFrame, mapping);
        e->DeleteLocalRef(mapping);
    }
    if (e->ExceptionCheck()) e->ExceptionClear();
    return 0; // Audio failure never tears down video; disabled audio still decrypts.
}
static void audioData(char* data, int length) {
    ++audioPackets;
    if (!audioEnabled.load(std::memory_order_relaxed) || length <= 0 || length > 65536) return;
    auto e = threadEnv();
    if (!e || !owner) return;
    auto bytes = e->NewByteArray(length);
    if (bytes) {
        e->SetByteArrayRegion(bytes, 0, length, (jbyte*)data);
        e->CallVoidMethod(owner, audioDataMethod, bytes);
        e->DeleteLocalRef(bytes);
    }
    if (e->ExceptionCheck()) e->ExceptionClear();
}
static std::string str(JNIEnv* e, jstring s) {
    if (!s) return {};
    const char* p = e->GetStringUTFChars(s, nullptr);
    if (!p) return {};
    std::string r(p);
    e->ReleaseStringUTFChars(s, p);
    return r;
}
static void fail(JNIEnv* e, const char* message) { auto c = e->FindClass("java/io/IOException"); e->ThrowNew(c, message); e->DeleteLocalRef(c); }
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* v, void*) {
    vm = v;
    pthread_key_create(&jniDetachKey, [](void* attached) { if (attached && vm) vm->DetachCurrentThread(); });
    return JNI_VERSION_1_6;
}
#define JNI(name) extern "C" JNIEXPORT
JNI(identity) jobjectArray JNICALL Java_me_rerere_stream_StreamNative_identity(JNIEnv* e, jobject) {
    EVP_PKEY_CTX* ctx = EVP_PKEY_CTX_new_id(EVP_PKEY_RSA, nullptr); EVP_PKEY* key = nullptr;
    X509* cert = X509_new(); BIO* c = BIO_new(BIO_s_mem()); BIO* k = BIO_new(BIO_s_mem());
    bool ok = ctx && cert && c && k && EVP_PKEY_keygen_init(ctx) == 1 &&
        EVP_PKEY_CTX_set_rsa_keygen_bits(ctx, 2048) == 1 && EVP_PKEY_keygen(ctx, &key) == 1;
    if (ok) {
        X509_set_version(cert, 2); ASN1_INTEGER_set(X509_get_serialNumber(cert), 1);
        X509_gmtime_adj(X509_getm_notBefore(cert), -86400); X509_gmtime_adj(X509_getm_notAfter(cert), 86400L * 3650);
        X509_set_pubkey(cert, key); auto name = X509_get_subject_name(cert);
        X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, (const unsigned char*)"Miffan Stream Client", -1, -1, 0);
        X509_set_issuer_name(cert, name);
        ok = X509_sign(cert, key, EVP_sha256()) > 0 && PEM_write_bio_X509(c, cert) == 1 &&
             PEM_write_bio_PrivateKey(k, key, nullptr, nullptr, 0, nullptr, nullptr) == 1;
    }
    jobjectArray result = nullptr;
    if (ok) {
        auto stringClass = e->FindClass("java/lang/String"); result = e->NewObjectArray(2, stringClass, nullptr); e->DeleteLocalRef(stringClass);
        char* p; long n = BIO_get_mem_data(c, &p); auto cs = e->NewStringUTF(std::string(p, n).c_str());
        e->SetObjectArrayElement(result, 0, cs); e->DeleteLocalRef(cs);
        n = BIO_get_mem_data(k, &p); auto ks = e->NewStringUTF(std::string(p, n).c_str());
        e->SetObjectArrayElement(result, 1, ks); e->DeleteLocalRef(ks);
    } else fail(e, "Identity generation failed");
    BIO_free(c); BIO_free(k); X509_free(cert); EVP_PKEY_free(key); EVP_PKEY_CTX_free(ctx); return result;
}
// One TLS client context for every request to the computer: the identity is parsed once, and the
// sessions it has seen are kept per pinned certificate, so a request after the first resumes the
// session (fewer round trips and no new key exchange). The certificate pin is checked on every
// connection, resumed or not.
static std::mutex tlsMutex;
static SSL_CTX* tlsContext = nullptr;
static std::array<unsigned char, 32> tlsIdentityDigest{};
static std::unordered_map<std::string, SSL_SESSION*> tlsSessions;
static int pinIndex() {
    static int index = SSL_get_ex_new_index(0, nullptr, nullptr, nullptr, nullptr);
    return index;
}
static void clearTlsSessionsLocked() {
    for (auto& entry : tlsSessions) SSL_SESSION_free(entry.second);
    tlsSessions.clear();
}
struct TlsPinState {
    const std::string* pin = nullptr;
    bool pinVerified = false;
    SSL_SESSION* pending = nullptr;
};
static void storeTlsSessionLocked(const std::string& pin, SSL_SESSION* session) {
    if (tlsSessions.size() >= 16 && !tlsSessions.count(pin)) clearTlsSessionsLocked();
    auto& slot = tlsSessions[pin];
    if (slot) SSL_SESSION_free(slot);
    slot = session;
}
static int onNewTlsSession(SSL* ssl, SSL_SESSION* session) {
    auto* state = static_cast<TlsPinState*>(SSL_get_ex_data(ssl, pinIndex()));
    if (!state || !state->pin || state->pin->empty()) return 0;
    if (!state->pinVerified) {
        if (state->pending) SSL_SESSION_free(state->pending);
        state->pending = session; // Hold locally until certificate pin verification succeeds.
        return 1;
    }
    std::lock_guard<std::mutex> lock(tlsMutex);
    storeTlsSessionLocked(*state->pin, session);
    return 1;
}
static void evictTlsSession(const std::string& pin) {
    std::lock_guard<std::mutex> lock(tlsMutex);
    auto found = tlsSessions.find(pin);
    if (found != tlsSessions.end()) { SSL_SESSION_free(found->second); tlsSessions.erase(found); }
}
// The caller owns one reference to the returned context; null when the identity is unusable.
static SSL_CTX* acquireTlsContext(const std::string& certPem, const std::string& keyPem) {
    std::array<unsigned char, 32> digest{};
    {
        EVP_MD_CTX* md = EVP_MD_CTX_new(); unsigned int n = 0;
        if (md && EVP_DigestInit_ex(md, EVP_sha256(), nullptr) == 1) {
            EVP_DigestUpdate(md, certPem.data(), certPem.size());
            EVP_DigestUpdate(md, "\0", 1);
            EVP_DigestUpdate(md, keyPem.data(), keyPem.size());
            EVP_DigestFinal_ex(md, digest.data(), &n);
        }
        EVP_MD_CTX_free(md);
    }
    std::lock_guard<std::mutex> lock(tlsMutex);
    if (tlsContext && digest == tlsIdentityDigest) { SSL_CTX_up_ref(tlsContext); return tlsContext; }
    SSL_CTX* ctx = SSL_CTX_new(TLS_client_method());
    if (!ctx) return nullptr;
    SSL_CTX_set_min_proto_version(ctx, TLS1_2_VERSION); SSL_CTX_set_verify(ctx, SSL_VERIFY_NONE, nullptr);
    SSL_CTX_set_options(ctx, SSL_OP_IGNORE_UNEXPECTED_EOF);
    BIO* cb = BIO_new_mem_buf(certPem.data(), certPem.size()); BIO* kb = BIO_new_mem_buf(keyPem.data(), keyPem.size());
    X509* cert = PEM_read_bio_X509(cb, nullptr, nullptr, nullptr); EVP_PKEY* key = PEM_read_bio_PrivateKey(kb, nullptr, nullptr, nullptr);
    bool ok = cert && key && SSL_CTX_use_certificate(ctx, cert) == 1 && SSL_CTX_use_PrivateKey(ctx, key) == 1 && SSL_CTX_check_private_key(ctx) == 1;
    X509_free(cert); EVP_PKEY_free(key); BIO_free(cb); BIO_free(kb);
    if (!ok) { SSL_CTX_free(ctx); return nullptr; }
    SSL_CTX_set_session_cache_mode(ctx, SSL_SESS_CACHE_CLIENT | SSL_SESS_CACHE_NO_INTERNAL_STORE);
    SSL_CTX_sess_set_new_cb(ctx, onNewTlsSession);
    clearTlsSessionsLocked();
    if (tlsContext) SSL_CTX_free(tlsContext);
    tlsContext = ctx; tlsIdentityDigest = digest;
    SSL_CTX_up_ref(ctx);
    return ctx;
}
JNI(http) jbyteArray JNICALL Java_me_rerere_stream_StreamNative_http(JNIEnv* e, jobject, jint fd,
    jstring certificate, jstring privateKey, jstring pinString, jbyteArray request, jint timeout) {
    auto pin = str(e, pinString); SSL_CTX* ctx = nullptr; SSL* ssl = nullptr;
    std::vector<unsigned char> result; const char* error = nullptr;
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout);
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    auto wait = [&](short events) {
        for (;;) {
            auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
            if (remaining <= 0) break;
            pollfd p{fd, events, 0}; int r = poll(&p, 1, (int)std::min<long long>(50, remaining));
            if (r > 0) return !(p.revents & POLLNVAL);
            if (r < 0 && errno != EINTR) return false;
        } return false;
    };
    auto tlsWait = [&](int r) {
        int code = SSL_get_error(ssl, r);
        return code == SSL_ERROR_WANT_READ ? wait(POLLIN) : code == SSL_ERROR_WANT_WRITE && wait(POLLOUT);
    };
    TlsPinState pinState{&pin, false, nullptr};
    if (!pin.empty()) {
        {
            auto cp = str(e, certificate), kp = str(e, privateKey);
            ctx = acquireTlsContext(cp, kp);
            OPENSSL_cleanse(kp.data(), kp.size());
        }
        if (!ctx) error = "TLS identity failed";
        if (!error) {
            ssl = SSL_new(ctx); if (!ssl || SSL_set_fd(ssl, fd) != 1) error = "TLS socket failed";
        }
        if (!error) {
            SSL_set_ex_data(ssl, pinIndex(), &pinState);
            SSL_SESSION* previous = nullptr;
            {
                std::lock_guard<std::mutex> lock(tlsMutex);
                auto found = tlsSessions.find(pin);
                if (found != tlsSessions.end()) { previous = found->second; SSL_SESSION_up_ref(previous); }
            }
            if (previous) { SSL_set_session(ssl, previous); SSL_SESSION_free(previous); }
        }
        if (!error) { int r; while ((r = SSL_connect(ssl)) != 1) { if (!tlsWait(r)) { error = "TLS handshake failed"; break; } } }
        if (!error) {
            X509* peer = SSL_get1_peer_certificate(ssl); unsigned char digest[32]; unsigned int n = 0;
            bool ok = peer && X509_digest(peer, EVP_sha256(), digest, &n) == 1 && n == 32 && pin.size() == 64;
            unsigned char expected[32]{};
            for (int i = 0; ok && i < 32; ++i) { unsigned int b; ok = sscanf(pin.c_str() + i * 2, "%2x", &b) == 1; expected[i] = b; }
            X509_free(peer);
            if (!ok || CRYPTO_memcmp(expected, digest, 32)) {
                error = "CERTIFICATE_MISMATCH";
                evictTlsSession(pin);
            } else {
                pinState.pinVerified = true;
                if (pinState.pending) {
                    std::lock_guard<std::mutex> lock(tlsMutex);
                    storeTlsSessionLocked(pin, pinState.pending);
                    pinState.pending = nullptr;
                }
            }
        }
    }
    std::vector<unsigned char> req(e->GetArrayLength(request)); e->GetByteArrayRegion(request, 0, req.size(), (jbyte*)req.data());
    size_t sent = 0;
    while (!error && sent < req.size()) {
        int r = ssl ? SSL_write(ssl, req.data() + sent, req.size() - sent) : send(fd, req.data() + sent, req.size() - sent, MSG_NOSIGNAL);
        if (r > 0) sent += r;
        else if (!(ssl ? tlsWait(r) : (errno == EAGAIN || errno == EINTR) && wait(POLLOUT))) error = "HTTP write failed";
    }
    OPENSSL_cleanse(req.data(), req.size());
    unsigned char buf[8192];
    while (!error) {
        int r = ssl ? SSL_read(ssl, buf, sizeof(buf)) : recv(fd, buf, sizeof(buf), 0);
        if (r > 0) {
            if (result.size() + r > 4 * 1024 * 1024) { error = "HTTP response too large"; break; }
            result.insert(result.end(), buf, buf + r);
        } else if (r == 0 && (!ssl || SSL_get_error(ssl, r) == SSL_ERROR_ZERO_RETURN)) break;
        else if (!(ssl ? tlsWait(r) : (errno == EAGAIN || errno == EINTR) && wait(POLLIN))) { error = "HTTP read failed"; break; }
    }
    if (ssl) SSL_set_ex_data(ssl, pinIndex(), nullptr);
    if (pinState.pending) { SSL_SESSION_free(pinState.pending); pinState.pending = nullptr; }
    SSL_free(ssl); SSL_CTX_free(ctx); close(fd);
    if (error) { fail(e, error); return nullptr; }
    auto bytes = e->NewByteArray(result.size()); e->SetByteArrayRegion(bytes, 0, result.size(), (jbyte*)result.data()); return bytes;
}
JNI(run) jint JNICALL Java_me_rerere_stream_StreamNative_run(JNIEnv* e, jobject, jobject session,
    jstring address, jstring version, jstring gfe, jint codecSupport, jstring url,
    jint w, jint h, jint fps, jint bitrate, jint formats, jbyteArray key, jbyteArray iv,
    jboolean useUdpHook) {
    auto a = str(e, address), v = str(e, version), g = str(e, gfe), u = str(e, url);
    unsigned char numeric[16]; if (inet_pton(AF_INET, a.c_str(), numeric) != 1 && inet_pton(AF_INET6, a.c_str(), numeric) != 1) return -111;
    owner = e->NewGlobalRef(session); auto cls = e->GetObjectClass(session);
    openMethod = e->GetMethodID(cls, "openTcp", "(I)I"); openUdpMethod = e->GetMethodID(cls, "openUdp", "(I)I");
    setupMethod = e->GetMethodID(cls, "setupDecoder", "(IIII)Z");
    frameBufMethod = e->GetMethodID(cls, "submitFrameBuffer", "(Ljava/nio/ByteBuffer;IJIZ)Z"); eventMethod = e->GetMethodID(cls, "nativeEvent", "(III)V");
    stoppedMethod = e->GetMethodID(cls, "waitForStop", "()V");
    audioSetupMethod = e->GetMethodID(cls, "setupAudio", "(IIIII[B)V");
    audioDataMethod = e->GetMethodID(cls, "submitAudio", "([B)V");
    receivedMethod = e->GetMethodID(cls, "receivedUdpBytes", "(J)V"); e->DeleteLocalRef(cls);
    receivedBytes = 0; audioPackets = 0; fecFailureEvents = 0; idrRequestsSent = 0;
    SERVER_INFORMATION server; LiInitializeServerInformation(&server);
    server.address = a.c_str(); server.serverInfoAppVersion = v.c_str(); server.serverInfoGfeVersion = g.c_str();
    server.serverCodecModeSupport = codecSupport; server.rtspSessionUrl = u.c_str(); server.requireEncryptedStreams = true; server.openRtspTcp = openTcp;
    server.openUdpChannel = useUdpHook ? openUdp : nullptr; server.receivedMediaBytes = receivedMedia;
    STREAM_CONFIGURATION config; LiInitializeStreamConfiguration(&config);
    config.width = w; config.height = h; config.fps = fps; config.bitrate = bitrate; config.packetSize = 1024;
    config.streamingRemotely = STREAM_CFG_REMOTE; config.audioConfiguration = AUDIO_CONFIGURATION_STEREO;
    config.supportedVideoFormats = formats; config.encryptionFlags = ENCFLG_ALL;
    e->GetByteArrayRegion(key, 0, 16, (jbyte*)config.remoteInputAesKey); e->GetByteArrayRegion(iv, 0, 16, (jbyte*)config.remoteInputAesIv);
    CONNECTION_LISTENER_CALLBACKS listener; LiInitializeConnectionCallbacks(&listener);
    listener.stageStarting = stageStarting; listener.stageFailed = stageFailed; listener.connectionStarted = started;
    listener.connectionTerminated = terminated; listener.logMessage = silentLog;
    DECODER_RENDERER_CALLBACKS video; LiInitializeVideoCallbacks(&video); video.setup = setup; video.submitDecodeUnit = submit;
    video.capabilities = CAPABILITY_DIRECT_SUBMIT;
    AUDIO_RENDERER_CALLBACKS audio; LiInitializeAudioCallbacks(&audio); audio.init = audioInit; audio.decodeAndPlaySample = audioData;
    audio.capabilities = CAPABILITY_DIRECT_SUBMIT;
    int r = LiStartConnection(&server, &config, &listener, &video, &audio, nullptr, 0, nullptr, 0);
    if (r == 0) {
        e->CallVoidMethod(owner, stoppedMethod);
        { std::lock_guard<std::mutex> lock(inputMutex); acceptingInput = false; }
        LiStopConnection();
    }
    { std::lock_guard<std::mutex> lock(inputMutex); acceptingInput = false; }
    publishReceived(e);
    OPENSSL_cleanse(config.remoteInputAesKey, 16);
    releaseVideoFrameBuffer(e);
    audioEnabled.store(false, std::memory_order_relaxed);
    e->DeleteGlobalRef(owner); owner = nullptr; return r;
}
JNI(setAudioEnabled) void JNICALL Java_me_rerere_stream_StreamNative_setAudioEnabled(JNIEnv*, jobject, jboolean enabled) {
    audioEnabled.store(enabled != JNI_FALSE, std::memory_order_relaxed);
}
JNI(interrupt) void JNICALL Java_me_rerere_stream_StreamNative_interrupt(JNIEnv*, jobject) { LiInterruptConnection(); }
JNI(idr) void JNICALL Java_me_rerere_stream_StreamNative_idr(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(inputMutex); if (acceptingInput) LiRequestIdrFrame();
}
JNI(input) jint JNICALL Java_me_rerere_stream_StreamNative_input(JNIEnv*, jobject, jint kind, jint a, jint b, jint c, jint d) {
    std::lock_guard<std::mutex> lock(inputMutex); if (!acceptingInput) return -1;
    switch (kind) {
        case 0: return LiSendMouseMoveEvent(a, b);
        case 1: return LiSendMousePositionEvent(a, b, c, d);
        case 2: return LiSendMouseButtonEvent(b ? BUTTON_ACTION_PRESS : BUTTON_ACTION_RELEASE, a);
        case 3: return LiSendHighResScrollEvent(a);
        case 4: return LiSendHighResHScrollEvent(a);
        case 5: return LiSendKeyboardEvent2(a | 0x8000, b ? KEY_ACTION_DOWN : KEY_ACTION_UP, c, 0);
        default: return -1;
    }
}
JNI(networkStats) jlongArray JNICALL Java_me_rerere_stream_StreamNative_networkStats(JNIEnv* e, jobject) {
    std::lock_guard<std::mutex> lock(inputMutex);
    publishReceived(e);
    P6A_NEGOTIATION n{}; uint32_t rtt = 0, variance = 0;
    if (acceptingInput) LiGetP6aNegotiation(&n);
    bool have = acceptingInput && LiGetEstimatedRttInfo(&rtt, &variance);
    jlong values[] = {n.videoEncrypted, n.audioEncrypted, n.controlV2, have ? (jlong)rtt : -1,
        audioPackets.load(), fecFailureEvents.load(), idrRequestsSent.load()};
    auto result = e->NewLongArray(7);
    if (!result) return nullptr;
    e->SetLongArrayRegion(result, 0, 7, values);
    return result;
}
static void tunePairBuf(int fd, int opt) {
    static const int sizes[] = {2 * 1024 * 1024, 1024 * 1024, 512 * 1024};
    for (int sz : sizes) {
        if (setsockopt(fd, SOL_SOCKET, opt, &sz, sizeof(sz)) == 0) break;
    }
}
JNI(createDatagramPair) jintArray JNICALL Java_me_rerere_stream_StreamNative_createDatagramPair(JNIEnv* e, jobject) {
    int fds[2]{-1, -1};
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, fds) != 0) {
        if (errno != EPROTONOSUPPORT && errno != EAFNOSUPPORT && errno != EOPNOTSUPP) return nullptr;
        if (socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, fds) != 0) return nullptr;
    }
    tunePairBuf(fds[0], SO_RCVBUF); tunePairBuf(fds[0], SO_SNDBUF);
    tunePairBuf(fds[1], SO_RCVBUF); tunePairBuf(fds[1], SO_SNDBUF);
    jintArray out = e->NewIntArray(2);
    if (!out) { close(fds[0]); close(fds[1]); return nullptr; }
    jint vals[2]{fds[0], fds[1]};
    e->SetIntArrayRegion(out, 0, 2, vals);
    return out;
}
JNI(sendDatagram) jint JNICALL Java_me_rerere_stream_StreamNative_sendDatagram(JNIEnv* e, jobject,
    jint fd, jbyteArray data, jint offset, jint length, jboolean nonBlocking) {
    if (fd < 0 || !data || offset < 0 || length < 0 || length > 2048) return -1;
    jsize arrLen = e->GetArrayLength(data);
    if (offset > arrLen || length > arrLen - offset) return -1;
    char buf[2048];
    if (length > 0) {
        e->GetByteArrayRegion(data, offset, length, (jbyte*)buf);
        if (e->ExceptionCheck()) return -1;
    }
    int flags = MSG_NOSIGNAL | (nonBlocking ? MSG_DONTWAIT : 0);
    ssize_t r;
    do {
        r = send(fd, buf, (size_t)length, flags);
    } while (r < 0 && errno == EINTR);
    if (r >= 0) return (jint)r;
    if (nonBlocking && (errno == EAGAIN || errno == EWOULDBLOCK)) return 0;
    return -1;
}
JNI(recvDatagram) jint JNICALL Java_me_rerere_stream_StreamNative_recvDatagram(JNIEnv* e, jobject,
    jint fd, jbyteArray buffer) {
    if (fd < 0 || !buffer) return -1;
    jsize cap = e->GetArrayLength(buffer);
    if (cap <= 0) return -1;
    if (cap > 2048) cap = 2048;
    char buf[2048];
    ssize_t r;
    do {
        r = recv(fd, buf, (size_t)cap, 0);
    } while (r < 0 && errno == EINTR);
    if (r > 0) {
        e->SetByteArrayRegion(buffer, 0, (jsize)r, (jbyte*)buf);
        return (jint)r;
    }
    return -1;
}
JNI(shutdownFd) void JNICALL Java_me_rerere_stream_StreamNative_shutdownFd(JNIEnv*, jobject, jint fd) {
    if (fd >= 0) shutdown(fd, SHUT_RDWR);
}
JNI(closeFd) void JNICALL Java_me_rerere_stream_StreamNative_closeFd(JNIEnv*, jobject, jint fd) {
    if (fd >= 0) close(fd);
}
JNI(sendDatagramDirect) jint JNICALL Java_me_rerere_stream_StreamNative_sendDatagramDirect(JNIEnv* e, jobject,
    jint fd, jobject buffer, jint offset, jint length, jboolean nonBlocking) {
    if (fd < 0 || !buffer || offset < 0 || length < 0 || length > 2048) return -1;
    auto* base = static_cast<char*>(e->GetDirectBufferAddress(buffer));
    jlong capacity = e->GetDirectBufferCapacity(buffer);
    if (!base || capacity < 0 || static_cast<jlong>(offset) + length > capacity) return -1;
    int flags = MSG_NOSIGNAL | (nonBlocking ? MSG_DONTWAIT : 0);
    ssize_t r;
    do {
        r = send(fd, base + offset, (size_t)length, flags);
    } while (r < 0 && errno == EINTR);
    if (r >= 0) return (jint)r;
    if (nonBlocking && (errno == EAGAIN || errno == EWOULDBLOCK)) return 0;
    return -1;
}
JNI(recvDatagramDirect) jint JNICALL Java_me_rerere_stream_StreamNative_recvDatagramDirect(JNIEnv* e, jobject,
    jint fd, jobject buffer, jint maxLength) {
    if (fd < 0 || !buffer || maxLength <= 0) return -1;
    auto* base = static_cast<char*>(e->GetDirectBufferAddress(buffer));
    jlong capacity = e->GetDirectBufferCapacity(buffer);
    if (!base || capacity <= 0) return -1;
    size_t cap = (size_t)std::min<jlong>(std::min<jlong>(maxLength, capacity), 2048);
    ssize_t r;
    do {
        r = recv(fd, base, cap, 0);
    } while (r < 0 && errno == EINTR);
    return r > 0 ? (jint)r : -1;
}
