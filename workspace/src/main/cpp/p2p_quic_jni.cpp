#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <arpa/inet.h>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <deque>
#include <fcntl.h>
#include <memory>
#include <mutex>
#include <netinet/in.h>
#include <new>
#include <poll.h>
#include <string>
#include <sys/socket.h>
#include <sys/time.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <vector>

#include <openssl/bio.h>
#include <openssl/crypto.h>
#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/quic.h>
#include <openssl/rand.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>

namespace {

constexpr const char *kTag = "P2pQuicJni";
constexpr size_t kRxRingCap = 4 * 1024 * 1024;
constexpr size_t kTxRingCap = 1 * 1024 * 1024;
constexpr size_t kIoScratchSize = 128 * 1024;
constexpr size_t kStackChunkSize = 64 * 1024;
constexpr int kSocketBufBytes = 4 * 1024 * 1024;
constexpr unsigned char kAlpnProtos[] = "\x0dmiffan-p2p-v1";
constexpr unsigned int kAlpnProtosLen = sizeof(kAlpnProtos) - 1;

void logError(const char *msg) {
    unsigned long err = ERR_get_error();
    if (err != 0) {
        char buf[256];
        ERR_error_string_n(err, buf, sizeof(buf));
        __android_log_print(ANDROID_LOG_WARN, kTag, "%s: %s", msg, buf);
    } else {
        __android_log_print(ANDROID_LOG_WARN, kTag, "%s (errno=%d)", msg, errno);
    }
}

bool setNonBlocking(int fd) {
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) return false;
    return fcntl(fd, F_SETFL, flags | O_NONBLOCK) == 0;
}

bool makeSockAddr(const std::string &ip, int port, bool isV6Socket,
                  struct sockaddr_storage *out, socklen_t *outLen,
                  int *outFamily, unsigned char rawAddr[16], size_t *outRawLen) {
    if (port <= 0 || port > 65535) return false;
    std::memset(out, 0, sizeof(*out));
    std::memset(rawAddr, 0, 16);

    struct in_addr v4{};
    if (inet_pton(AF_INET, ip.c_str(), &v4) == 1) {
        if (isV6Socket) {
            auto *sa6 = reinterpret_cast<struct sockaddr_in6 *>(out);
            sa6->sin6_family = AF_INET6;
            sa6->sin6_port = htons(static_cast<uint16_t>(port));
            sa6->sin6_addr.s6_addr[10] = 0xff;
            sa6->sin6_addr.s6_addr[11] = 0xff;
            std::memcpy(&sa6->sin6_addr.s6_addr[12], &v4.s_addr, 4);
            *outLen = sizeof(struct sockaddr_in6);
            *outFamily = AF_INET6;
            std::memcpy(rawAddr, sa6->sin6_addr.s6_addr, 16);
            *outRawLen = 16;
            return true;
        }
        auto *sa4 = reinterpret_cast<struct sockaddr_in *>(out);
        sa4->sin_family = AF_INET;
        sa4->sin_port = htons(static_cast<uint16_t>(port));
        sa4->sin_addr = v4;
        *outLen = sizeof(struct sockaddr_in);
        *outFamily = AF_INET;
        std::memcpy(rawAddr, &v4.s_addr, 4);
        *outRawLen = 4;
        return true;
    }

    struct in6_addr v6{};
    if (inet_pton(AF_INET6, ip.c_str(), &v6) == 1) {
        if (!isV6Socket) return false;
        auto *sa6 = reinterpret_cast<struct sockaddr_in6 *>(out);
        sa6->sin6_family = AF_INET6;
        sa6->sin6_port = htons(static_cast<uint16_t>(port));
        sa6->sin6_addr = v6;
        *outLen = sizeof(struct sockaddr_in6);
        *outFamily = AF_INET6;
        std::memcpy(rawAddr, v6.s6_addr, 16);
        *outRawLen = 16;
        return true;
    }
    return false;
}

bool generateSelfSignedClientCert(EVP_PKEY **outKey, X509 **outCert, unsigned char outSha256[32]) {
    EVP_PKEY *pkey = EVP_PKEY_Q_keygen(nullptr, nullptr, "EC", "P-256");
    if (!pkey) {
        logError("EVP_PKEY_Q_keygen failed");
        return false;
    }
    X509 *cert = X509_new();
    if (!cert) {
        EVP_PKEY_free(pkey);
        return false;
    }
    bool ok = false;
    do {
        if (X509_set_version(cert, 2) != 1) break;
        unsigned char serialBytes[16];
        if (RAND_bytes(serialBytes, sizeof(serialBytes)) != 1) break;
        serialBytes[0] &= 0x7f;
        BIGNUM *bn = BN_bin2bn(serialBytes, sizeof(serialBytes), nullptr);
        if (!bn) break;
        ASN1_INTEGER *serial = BN_to_ASN1_INTEGER(bn, X509_get_serialNumber(cert));
        BN_free(bn);
        if (!serial) break;

        if (!X509_gmtime_adj(X509_getm_notBefore(cert), -300)) break;
        if (!X509_gmtime_adj(X509_getm_notAfter(cert), 86400)) break;
        if (X509_set_pubkey(cert, pkey) != 1) break;

        X509_NAME *name = X509_get_subject_name(cert);
        if (!name) break;
        if (X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC,
                                       reinterpret_cast<const unsigned char *>("miffan-p2p"),
                                       -1, -1, 0) != 1) {
            break;
        }
        if (X509_set_issuer_name(cert, name) != 1) break;
        if (X509_sign(cert, pkey, EVP_sha256()) <= 0) break;

        unsigned int mdLen = 0;
        if (X509_digest(cert, EVP_sha256(), outSha256, &mdLen) != 1 || mdLen != 32) break;
        ok = true;
    } while (false);

    if (!ok) {
        logError("generateSelfSignedClientCert failed");
        X509_free(cert);
        EVP_PKEY_free(pkey);
        return false;
    }
    *outKey = pkey;
    *outCert = cert;
    return true;
}

struct ByteRing {
    explicit ByteRing(size_t capacity) : cap_(capacity) {}

    size_t size() const { return count_; }
    bool empty() const { return count_ == 0; }
    size_t freeSpace() const { return cap_ - count_; }

    size_t push(const uint8_t *src, size_t len) {
        size_t n = std::min(len, freeSpace());
        if (n == 0) return 0;
        if (buf_.empty()) buf_.resize(cap_);
        size_t tail = (head_ + count_) % cap_;
        size_t first = std::min(n, cap_ - tail);
        std::memcpy(buf_.data() + tail, src, first);
        if (n > first) {
            std::memcpy(buf_.data(), src + first, n - first);
        }
        count_ += n;
        return n;
    }

    size_t peek(uint8_t *dst, size_t maxLen) const {
        size_t n = std::min(maxLen, count_);
        if (n == 0) return 0;
        size_t first = std::min(n, cap_ - head_);
        std::memcpy(dst, buf_.data() + head_, first);
        if (n > first) {
            std::memcpy(dst + first, buf_.data(), n - first);
        }
        return n;
    }

    void consume(size_t n) {
        if (n >= count_) {
            head_ = 0;
            count_ = 0;
            return;
        }
        head_ = (head_ + n) % cap_;
        count_ -= n;
    }

    size_t pop(uint8_t *dst, size_t maxLen) {
        size_t n = peek(dst, maxLen);
        consume(n);
        return n;
    }

    void clear() {
        head_ = 0;
        count_ = 0;
    }

private:
    size_t cap_;
    std::vector<uint8_t> buf_;
    size_t head_ = 0;
    size_t count_ = 0;
};

struct StreamState {
    int64_t id = 0;
    SSL *ssl = nullptr;  // Owned exclusively by the reactor thread.

    std::mutex mu;
    std::condition_variable cv;
    ByteRing rxRing{kRxRingCap};
    ByteRing txRing{kTxRingCap};
    bool rxStalled = false;
    bool rxEof = false;
    bool txClosed = false;
    bool txConcluded = false;
    bool closedByLocal = false;
    bool hasLocalCloseTime = false;
    std::chrono::steady_clock::time_point localCloseTime{};
    bool failed = false;
};

struct PendingOpen {
    std::mutex mu;
    std::condition_variable cv;
    bool done = false;
    bool cancelled = false;
    int64_t streamId = -1;
};

struct QuicHandle {
    int udpFd = -1;
    bool isV6Socket = false;
    int localPort = 0;
    int wakePipe[2] = {-1, -1};

    EVP_PKEY *clientKey = nullptr;
    X509 *clientCert = nullptr;
    unsigned char clientCertSha256[32] = {};

    // Owned exclusively by reactor thread once reactorStarted is true.
    SSL_CTX *sslCtx = nullptr;
    SSL *conn = nullptr;

    std::mutex mu;
    std::condition_variable cv;
    bool connecting = false;
    int activeDatagramOps = 0;
    bool connected = false;
    bool connDead = false;
    bool shutdownRequested = false;
    bool reactorStarted = false;
    int64_t nextStreamId = 1;
    std::unordered_map<int64_t, std::shared_ptr<StreamState>> streams;
    std::deque<std::shared_ptr<PendingOpen>> pendingOpens;
    std::deque<int64_t> pendingCloses;

    std::thread reactorThread;

    void wakeReactor() {
        if (wakePipe[1] >= 0) {
            uint8_t b = 1;
            ssize_t ignored = write(wakePipe[1], &b, 1);
            (void)ignored;
        }
    }

    void drainWakePipe() {
        if (wakePipe[0] < 0) return;
        uint8_t buf[64];
        while (read(wakePipe[0], buf, sizeof(buf)) > 0) {
        }
    }

    void markConnectionDead() {
        std::vector<std::shared_ptr<StreamState>> snapStreams;
        std::deque<std::shared_ptr<PendingOpen>> snapOpens;
        {
            std::lock_guard<std::mutex> lk(mu);
            connDead = true;
            snapStreams.reserve(streams.size());
            for (auto &kv : streams) {
                snapStreams.push_back(kv.second);
            }
            snapOpens.swap(pendingOpens);
        }
        for (auto &st : snapStreams) {
            {
                std::lock_guard<std::mutex> slk(st->mu);
                st->rxEof = true;
                st->failed = true;
            }
            st->cv.notify_all();
        }
        for (auto &op : snapOpens) {
            {
                std::lock_guard<std::mutex> olk(op->mu);
                op->done = true;
                op->streamId = -1;
            }
            op->cv.notify_all();
        }
        cv.notify_all();
    }

    void reactorLoop() {
        std::vector<uint8_t> ioScratch(kIoScratchSize);

        while (true) {
            bool shouldStop = false;
            std::deque<std::shared_ptr<PendingOpen>> opensToProcess;
            std::deque<int64_t> closesToProcess;
            std::vector<std::shared_ptr<StreamState>> activeStreams;

            {
                std::lock_guard<std::mutex> lk(mu);
                shouldStop = shutdownRequested || connDead;
                opensToProcess.swap(pendingOpens);
                closesToProcess.swap(pendingCloses);
                activeStreams.reserve(streams.size());
                for (auto &kv : streams) {
                    activeStreams.push_back(kv.second);
                }
            }

            if (shouldStop) {
                for (auto &op : opensToProcess) {
                    std::lock_guard<std::mutex> olk(op->mu);
                    op->done = true;
                    op->streamId = -1;
                    op->cv.notify_all();
                }
                break;
            }

            // 1. Handle stream open requests.
            for (auto &op : opensToProcess) {
                {
                    std::lock_guard<std::mutex> olk(op->mu);
                    if (op->cancelled) {
                        op->done = true;
                        op->streamId = -1;
                        continue;
                    }
                }
                SSL *stSsl = SSL_new_stream(conn, 0);
                if (stSsl == nullptr) {
                    logError("SSL_new_stream failed");
                    {
                        std::lock_guard<std::mutex> olk(op->mu);
                        op->done = true;
                        op->streamId = -1;
                    }
                    op->cv.notify_all();
                    continue;
                }
                bool cancelledNow = false;
                int64_t assignedId = -1;
                std::shared_ptr<StreamState> st;
                {
                    std::lock_guard<std::mutex> olk(op->mu);
                    if (op->cancelled) {
                        cancelledNow = true;
                        op->done = true;
                        op->streamId = -1;
                    } else {
                        st = std::make_shared<StreamState>();
                        st->ssl = stSsl;
                        {
                            std::lock_guard<std::mutex> lk(mu);
                            assignedId = nextStreamId++;
                            st->id = assignedId;
                            streams[assignedId] = st;
                        }
                        op->done = true;
                        op->streamId = assignedId;
                    }
                }
                if (cancelledNow) {
                    SSL_STREAM_RESET_ARGS rargs{0};
                    (void)SSL_stream_reset(stSsl, &rargs, sizeof(rargs));
                    SSL_free(stSsl);
                } else {
                    activeStreams.push_back(st);
                }
                op->cv.notify_all();
            }

            // 2. Drive QUIC timers, ACKs, and incoming packets.
            if (SSL_handle_events(conn) != 1) {
                logError("SSL_handle_events failed");
                markConnectionDead();
                break;
            }

            SSL_CONN_CLOSE_INFO closeInfo{};
            if (SSL_get_conn_close_info(conn, &closeInfo, sizeof(closeInfo)) == 1) {
                markConnectionDead();
                break;
            }

            // 3. Process stream closes & I/O.
            bool anyProgress = false;
            for (int64_t closeId : closesToProcess) {
                std::shared_ptr<StreamState> st;
                {
                    std::lock_guard<std::mutex> lk(mu);
                    auto it = streams.find(closeId);
                    if (it != streams.end()) st = it->second;
                }
                if (st) {
                    std::lock_guard<std::mutex> slk(st->mu);
                    st->txClosed = true;
                    if (!st->closedByLocal) {
                        st->closedByLocal = true;
                        st->hasLocalCloseTime = true;
                        st->localCloseTime = std::chrono::steady_clock::now();
                    }
                    st->cv.notify_all();
                }
            }

            std::vector<int64_t> toErase;
            for (auto &st : activeStreams) {
                if (!st->ssl) continue;

                // Flush TX ring buffer to OpenSSL QUIC stream.
                while (true) {
                    size_t chunkLen = 0;
                    bool wantConclude = false;
                    bool localClosed = false;
                    bool failed = false;
                    bool hasCloseTime = false;
                    std::chrono::steady_clock::time_point closeTime{};
                    {
                        std::lock_guard<std::mutex> slk(st->mu);
                        chunkLen = st->txRing.peek(ioScratch.data(), ioScratch.size());
                        wantConclude = st->txClosed && !st->txConcluded && st->txRing.empty();
                        localClosed = st->closedByLocal;
                        failed = st->failed;
                        hasCloseTime = st->hasLocalCloseTime;
                        closeTime = st->localCloseTime;
                    }

                    if (chunkLen > 0) {
                        size_t written = 0;
                        int wr = SSL_write_ex(st->ssl, ioScratch.data(), chunkLen, &written);
                        if (wr == 1 && written > 0) {
                            {
                                std::lock_guard<std::mutex> slk(st->mu);
                                st->txRing.consume(written);
                            }
                            st->cv.notify_all();
                            anyProgress = true;
                            continue;
                        }
                        int sslErr = SSL_get_error(st->ssl, wr);
                        if (sslErr == SSL_ERROR_WANT_WRITE || sslErr == SSL_ERROR_WANT_READ) {
                            if (localClosed && hasCloseTime &&
                                (std::chrono::steady_clock::now() - closeTime >= std::chrono::seconds(5))) {
                                SSL_STREAM_RESET_ARGS rargs{0};
                                (void)SSL_stream_reset(st->ssl, &rargs, sizeof(rargs));
                                {
                                    std::lock_guard<std::mutex> slk(st->mu);
                                    st->txRing.clear();
                                    st->failed = true;
                                    st->rxEof = true;
                                }
                                st->cv.notify_all();
                                anyProgress = true;
                            }
                            break;
                        }
                        {
                            std::lock_guard<std::mutex> slk(st->mu);
                            st->failed = true;
                            st->rxEof = true;
                        }
                        st->cv.notify_all();
                        break;
                    }

                    if (wantConclude) {
                        int rc = SSL_stream_conclude(st->ssl, 0);
                        if (rc == 1) {
                            {
                                std::lock_guard<std::mutex> slk(st->mu);
                                st->txConcluded = true;
                            }
                            anyProgress = true;
                        } else if (localClosed && hasCloseTime &&
                                   (std::chrono::steady_clock::now() - closeTime >= std::chrono::seconds(5))) {
                            SSL_STREAM_RESET_ARGS rargs{0};
                            (void)SSL_stream_reset(st->ssl, &rargs, sizeof(rargs));
                            {
                                std::lock_guard<std::mutex> slk(st->mu);
                                st->failed = true;
                                st->rxEof = true;
                            }
                            st->cv.notify_all();
                            anyProgress = true;
                        }
                    }
                    if (localClosed && !wantConclude && failed) {
                        SSL_STREAM_RESET_ARGS rargs{0};
                        int rc = SSL_stream_reset(st->ssl, &rargs, sizeof(rargs));
                        (void)rc;
                    }
                    break;
                }

                // Drain RX from OpenSSL QUIC stream into 4 MiB circular ring buffer.
                while (true) {
                    size_t freeSpace = 0;
                    bool stopRead = false;
                    {
                        std::lock_guard<std::mutex> slk(st->mu);
                        if (st->rxEof || st->closedByLocal || st->failed) {
                            stopRead = true;
                        } else {
                            size_t avail = st->rxRing.freeSpace();
                            if (avail == 0) {
                                st->rxStalled = true;
                            } else {
                                st->rxStalled = false;
                                freeSpace = std::min(avail, ioScratch.size());
                            }
                        }
                    }
                    if (stopRead || freeSpace == 0) break;

                    size_t readBytes = 0;
                    int rr = SSL_read_ex(st->ssl, ioScratch.data(), freeSpace, &readBytes);
                    if (rr == 1 && readBytes > 0) {
                        {
                            std::lock_guard<std::mutex> slk(st->mu);
                            st->rxRing.push(ioScratch.data(), readBytes);
                        }
                        st->cv.notify_all();
                        anyProgress = true;
                        continue;
                    }
                    int sslErr = SSL_get_error(st->ssl, rr);
                    if (sslErr == SSL_ERROR_WANT_READ || sslErr == SSL_ERROR_WANT_WRITE) {
                        break;
                    }
                    {
                        std::lock_guard<std::mutex> slk(st->mu);
                        st->rxEof = true;
                        if (sslErr != SSL_ERROR_ZERO_RETURN) {
                            st->failed = true;
                        }
                    }
                    st->cv.notify_all();
                    anyProgress = true;
                    break;
                }

                // Reap stream once locally closed and finished.
                bool canReap = false;
                {
                    std::lock_guard<std::mutex> slk(st->mu);
                    if (st->closedByLocal && (st->txConcluded || st->failed)) {
                        canReap = true;
                    }
                }
                if (canReap) {
                    SSL_free(st->ssl);
                    st->ssl = nullptr;
                    toErase.push_back(st->id);
                }
            }

            if (!toErase.empty()) {
                std::lock_guard<std::mutex> lk(mu);
                for (int64_t id : toErase) {
                    streams.erase(id);
                }
            }

            // Flush any newly generated QUIC packets promptly.
            if (anyProgress) {
                int hr = SSL_handle_events(conn);
                if (hr != 1) {
                    markConnectionDead();
                    break;
                }
                continue;
            }

            // Compute next poll timeout from OpenSSL QUIC timer.
            struct timeval tv{};
            int isInfinite = 0;
            int pollTimeoutMs = 5000;
            if (SSL_get_event_timeout(conn, &tv, &isInfinite) == 1 && !isInfinite) {
                int64_t ms = static_cast<int64_t>(tv.tv_sec) * 1000 + (tv.tv_usec + 999) / 1000;
                if (ms < 0) ms = 0;
                if (ms < pollTimeoutMs) pollTimeoutMs = static_cast<int>(ms);
            }

            struct pollfd pfds[2];
            pfds[0].fd = udpFd;
            pfds[0].events = static_cast<short>(POLLIN | (SSL_net_write_desired(conn) == 1 ? POLLOUT : 0));
            pfds[0].revents = 0;
            pfds[1].fd = wakePipe[0];
            pfds[1].events = POLLIN;
            pfds[1].revents = 0;

            int pr = poll(pfds, 2, pollTimeoutMs);
            if (pr > 0 && (pfds[1].revents & POLLIN)) {
                drainWakePipe();
            }
        }

        // Reactor cleanup: free all SSL streams and connection on the sole owner thread.
        std::unordered_map<int64_t, std::shared_ptr<StreamState>> remaining;
        {
            std::lock_guard<std::mutex> lk(mu);
            remaining.swap(streams);
        }
        for (auto &kv : remaining) {
            if (kv.second->ssl) {
                SSL_free(kv.second->ssl);
                kv.second->ssl = nullptr;
            }
            {
                std::lock_guard<std::mutex> slk(kv.second->mu);
                kv.second->rxEof = true;
                kv.second->failed = true;
            }
            kv.second->cv.notify_all();
        }
        if (conn) {
            SSL_SHUTDOWN_EX_ARGS args{0, "closed"};
            int sr = SSL_shutdown_ex(conn, SSL_SHUTDOWN_FLAG_RAPID | SSL_SHUTDOWN_FLAG_NO_BLOCK, &args, sizeof(args));
            (void)sr;
            (void)SSL_handle_events(conn);
            SSL_free(conn);
            conn = nullptr;
        }
        if (sslCtx) {
            SSL_CTX_free(sslCtx);
            sslCtx = nullptr;
        }
        int fdToClose = -1;
        {
            std::lock_guard<std::mutex> lk(mu);
            fdToClose = udpFd;
            udpFd = -1;
        }
        if (fdToClose >= 0) {
            close(fdToClose);
        }
        markConnectionDead();
    }

    ~QuicHandle() {
        {
            std::lock_guard<std::mutex> lk(mu);
            shutdownRequested = true;
        }
        wakeReactor();
        if (reactorThread.joinable()) {
            reactorThread.join();
        }
        if (conn) {
            SSL_free(conn);
            conn = nullptr;
        }
        if (sslCtx) {
            SSL_CTX_free(sslCtx);
            sslCtx = nullptr;
        }
        if (clientCert) {
            X509_free(clientCert);
            clientCert = nullptr;
        }
        if (clientKey) {
            EVP_PKEY_free(clientKey);
            clientKey = nullptr;
        }
        if (udpFd >= 0) {
            close(udpFd);
            udpFd = -1;
        }
        if (wakePipe[0] >= 0) {
            close(wakePipe[0]);
            wakePipe[0] = -1;
        }
        if (wakePipe[1] >= 0) {
            close(wakePipe[1]);
            wakePipe[1] = -1;
        }
    }
};

std::mutex gHandlesMu;
jlong gNextHandleId = 1;
std::unordered_map<jlong, std::shared_ptr<QuicHandle>> gHandles;

std::shared_ptr<QuicHandle> getHandle(jlong id) {
    std::lock_guard<std::mutex> lk(gHandlesMu);
    auto it = gHandles.find(id);
    if (it == gHandles.end()) return nullptr;
    return it->second;
}

void requestLocalStreamClose(const std::shared_ptr<QuicHandle> &h, int64_t streamId) {
    std::shared_ptr<StreamState> st;
    {
        std::lock_guard<std::mutex> lk(h->mu);
        auto it = h->streams.find(streamId);
        if (it != h->streams.end()) {
            st = it->second;
        }
        h->pendingCloses.push_back(streamId);
    }
    if (st) {
        {
            std::lock_guard<std::mutex> slk(st->mu);
            st->txClosed = true;
            if (!st->closedByLocal) {
                st->closedByLocal = true;
                st->hasLocalCloseTime = true;
                st->localCloseTime = std::chrono::steady_clock::now();
            }
            st->rxEof = true;
        }
        st->cv.notify_all();
    }
    h->wakeReactor();
}

struct DatagramOpGuard {
    std::shared_ptr<QuicHandle> h;
    bool active = false;
    explicit DatagramOpGuard(std::shared_ptr<QuicHandle> handle) : h(std::move(handle)) {
        std::lock_guard<std::mutex> lk(h->mu);
        if (!h->connecting && !h->reactorStarted && !h->shutdownRequested) {
            h->activeDatagramOps++;
            active = true;
        }
    }
    ~DatagramOpGuard() {
        if (!active) return;
        {
            std::lock_guard<std::mutex> lk(h->mu);
            h->activeDatagramOps--;
        }
        h->cv.notify_all();
    }
};

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeCreate(JNIEnv *, jclass) {
    auto h = std::make_shared<QuicHandle>();

    // Dual-stack AF_INET6 socket with IPV6_V6ONLY=0 so a single local port handles IPv4 and IPv6.
    int fd = socket(AF_INET6, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    bool isV6 = true;
    if (fd >= 0) {
        int off = 0;
        if (setsockopt(fd, IPPROTO_IPV6, IPV6_V6ONLY, &off, sizeof(off)) != 0) {
            close(fd);
            fd = -1;
        }
    }
    if (fd < 0) {
        fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        isV6 = false;
    }
    if (fd < 0) {
        logError("UDP socket creation failed");
        return 0;
    }

    int bufSize = kSocketBufBytes;
    (void)setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &bufSize, sizeof(bufSize));
    (void)setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &bufSize, sizeof(bufSize));

    int bindRes = -1;
    if (isV6) {
        struct sockaddr_in6 addr6{};
        addr6.sin6_family = AF_INET6;
        addr6.sin6_addr = in6addr_any;
        addr6.sin6_port = 0;
        bindRes = bind(fd, reinterpret_cast<struct sockaddr *>(&addr6), sizeof(addr6));
    } else {
        struct sockaddr_in addr4{};
        addr4.sin_family = AF_INET;
        addr4.sin_addr.s_addr = htonl(INADDR_ANY);
        addr4.sin_port = 0;
        bindRes = bind(fd, reinterpret_cast<struct sockaddr *>(&addr4), sizeof(addr4));
    }
    if (bindRes != 0 || !setNonBlocking(fd)) {
        logError("UDP bind/nonblock failed");
        close(fd);
        return 0;
    }

    struct sockaddr_storage bound{};
    socklen_t boundLen = sizeof(bound);
    if (getsockname(fd, reinterpret_cast<struct sockaddr *>(&bound), &boundLen) != 0) {
        logError("getsockname failed");
        close(fd);
        return 0;
    }
    int localPort = (bound.ss_family == AF_INET6)
        ? ntohs(reinterpret_cast<struct sockaddr_in6 *>(&bound)->sin6_port)
        : ntohs(reinterpret_cast<struct sockaddr_in *>(&bound)->sin_port);

    if (pipe2(h->wakePipe, O_CLOEXEC | O_NONBLOCK) != 0) {
        logError("pipe2 failed");
        close(fd);
        return 0;
    }

    if (!generateSelfSignedClientCert(&h->clientKey, &h->clientCert, h->clientCertSha256)) {
        close(fd);
        return 0;
    }

    h->udpFd = fd;
    h->isV6Socket = isV6;
    h->localPort = localPort;

    std::lock_guard<std::mutex> lk(gHandlesMu);
    jlong id = gNextHandleId++;
    gHandles[id] = std::move(h);
    return id;
}

JNIEXPORT jint JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeGetLocalPort(JNIEnv *, jclass, jlong handle) {
    auto h = getHandle(handle);
    return h ? static_cast<jint>(h->localPort) : 0;
}

JNIEXPORT jbyteArray JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeGetClientCertSha256(JNIEnv *env, jclass, jlong handle) {
    auto h = getHandle(handle);
    if (!h) return nullptr;
    jbyteArray arr = env->NewByteArray(32);
    if (!arr) return nullptr;
    env->SetByteArrayRegion(arr, 0, 32, reinterpret_cast<const jbyte *>(h->clientCertSha256));
    return arr;
}

JNIEXPORT jboolean JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeSendDatagram(
        JNIEnv *env, jclass, jlong handle, jbyteArray data, jint length, jstring ipStr, jint port) {
    auto h = getHandle(handle);
    if (!h || !data || !ipStr || length <= 0 || port <= 0 || port > 65535) return JNI_FALSE;
    DatagramOpGuard guard(h);
    if (!guard.active) return JNI_FALSE;

    const char *ipChars = env->GetStringUTFChars(ipStr, nullptr);
    if (!ipChars) return JNI_FALSE;
    std::string ip(ipChars);
    env->ReleaseStringUTFChars(ipStr, ipChars);

    struct sockaddr_storage dst{};
    socklen_t dstLen = 0;
    int family = 0;
    unsigned char rawAddr[16];
    size_t rawLen = 0;
    if (!makeSockAddr(ip, static_cast<int>(port), h->isV6Socket, &dst, &dstLen, &family, rawAddr, &rawLen)) {
        return JNI_FALSE;
    }

    jsize arrLen = env->GetArrayLength(data);
    if (length > arrLen) return JNI_FALSE;
    jbyte stackBuf[2048];
    std::vector<jbyte> heapBuf;
    jbyte *ptr = stackBuf;
    if (length > static_cast<jint>(sizeof(stackBuf))) {
        try {
            heapBuf.resize(static_cast<size_t>(length));
        } catch (const std::bad_alloc &) {
            return JNI_FALSE;
        }
        ptr = heapBuf.data();
    }
    env->GetByteArrayRegion(data, 0, length, ptr);
    if (env->ExceptionCheck()) return JNI_FALSE;

    ssize_t sent = sendto(h->udpFd, ptr, static_cast<size_t>(length), 0,
                          reinterpret_cast<struct sockaddr *>(&dst), dstLen);
    return sent == static_cast<ssize_t>(length) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeRecvDatagram(
        JNIEnv *env, jclass, jlong handle, jbyteArray outBuf, jint timeoutMs,
        jobjectArray outSender, jintArray outPort) {
    auto h = getHandle(handle);
    if (!h || !outBuf || !outSender || !outPort) return -1;
    if (env->GetArrayLength(outSender) < 1 || env->GetArrayLength(outPort) < 1) return -1;
    DatagramOpGuard guard(h);
    if (!guard.active) return -1;

    struct pollfd pfds[2];
    pfds[0].fd = h->udpFd;
    pfds[0].events = POLLIN;
    pfds[0].revents = 0;
    pfds[1].fd = h->wakePipe[0];
    pfds[1].events = POLLIN;
    pfds[1].revents = 0;

    int pr = poll(pfds, 2, static_cast<int>(timeoutMs));
    if (pr == 0) return 0;
    if (pr < 0) return (errno == EINTR) ? 0 : -1;
    if (pfds[1].revents & POLLIN) return -1;
    if (!(pfds[0].revents & POLLIN)) return 0;

    jsize cap = env->GetArrayLength(outBuf);
    if (cap <= 0) return -1;
    uint8_t stackBuf[2048];
    std::vector<uint8_t> heapBuf;
    uint8_t *tmpPtr = stackBuf;
    size_t tmpLen = static_cast<size_t>(cap);
    if (tmpLen > sizeof(stackBuf)) {
        try {
            heapBuf.resize(tmpLen);
        } catch (const std::bad_alloc &) {
            return -1;
        }
        tmpPtr = heapBuf.data();
    }
    struct sockaddr_storage src{};
    socklen_t srcLen = sizeof(src);
    ssize_t n = recvfrom(h->udpFd, tmpPtr, tmpLen, 0,
                         reinterpret_cast<struct sockaddr *>(&src), &srcLen);
    if (n < 0) {
        return (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) ? 0 : -1;
    }

    char ipBuf[INET6_ADDRSTRLEN] = {};
    jint senderPort = 0;
    if (src.ss_family == AF_INET) {
        auto *sa4 = reinterpret_cast<struct sockaddr_in *>(&src);
        inet_ntop(AF_INET, &sa4->sin_addr, ipBuf, sizeof(ipBuf));
        senderPort = static_cast<jint>(ntohs(sa4->sin_port));
    } else if (src.ss_family == AF_INET6) {
        auto *sa6 = reinterpret_cast<struct sockaddr_in6 *>(&src);
        if (IN6_IS_ADDR_V4MAPPED(&sa6->sin6_addr)) {
            struct in_addr v4{};
            std::memcpy(&v4.s_addr, &sa6->sin6_addr.s6_addr[12], 4);
            inet_ntop(AF_INET, &v4, ipBuf, sizeof(ipBuf));
        } else {
            inet_ntop(AF_INET6, &sa6->sin6_addr, ipBuf, sizeof(ipBuf));
        }
        senderPort = static_cast<jint>(ntohs(sa6->sin6_port));
    } else {
        return 0;
    }

    env->SetByteArrayRegion(outBuf, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte *>(tmpPtr));
    if (env->ExceptionCheck()) return -1;
    jstring senderStr = env->NewStringUTF(ipBuf);
    if (!senderStr || env->ExceptionCheck()) return -1;
    env->SetObjectArrayElement(outSender, 0, senderStr);
    env->DeleteLocalRef(senderStr);
    if (env->ExceptionCheck()) return -1;
    env->SetIntArrayRegion(outPort, 0, 1, &senderPort);
    if (env->ExceptionCheck()) return -1;
    return static_cast<jint>(n);
}

JNIEXPORT jboolean JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeConnectQuic(
        JNIEnv *env, jclass, jlong handle, jstring peerIpStr, jint peerPort,
        jbyteArray expectedHostCertSha256, jint timeoutMs) {
    auto h = getHandle(handle);
    if (!h || !peerIpStr || !expectedHostCertSha256 || peerPort <= 0 || peerPort > 65535) {
        return JNI_FALSE;
    }
    if (env->GetArrayLength(expectedHostCertSha256) != 32) {
        return JNI_FALSE;
    }
    {
        std::lock_guard<std::mutex> lk(h->mu);
        if (h->connecting || h->reactorStarted || h->shutdownRequested || h->activeDatagramOps > 0) {
            return JNI_FALSE;
        }
        h->connecting = true;
    }
    struct ConnectingReset {
        std::shared_ptr<QuicHandle> handle;
        bool armed = true;
        ~ConnectingReset() {
            if (!armed) return;
            std::lock_guard<std::mutex> lk(handle->mu);
            handle->connecting = false;
        }
    } connectingGuard{h};

    unsigned char expectedHash[32];
    env->GetByteArrayRegion(expectedHostCertSha256, 0, 32, reinterpret_cast<jbyte *>(expectedHash));
    if (env->ExceptionCheck()) return JNI_FALSE;

    const char *ipChars = env->GetStringUTFChars(peerIpStr, nullptr);
    if (!ipChars) return JNI_FALSE;
    std::string peerIp(ipChars);
    env->ReleaseStringUTFChars(peerIpStr, ipChars);

    struct sockaddr_storage dst{};
    socklen_t dstLen = 0;
    int family = 0;
    unsigned char rawAddr[16];
    size_t rawLen = 0;
    if (!makeSockAddr(peerIp, static_cast<int>(peerPort), h->isV6Socket, &dst, &dstLen, &family, rawAddr, &rawLen)) {
        return JNI_FALSE;
    }

    SSL_CTX *ctx = SSL_CTX_new(OSSL_QUIC_client_method());
    if (!ctx) {
        logError("SSL_CTX_new(OSSL_QUIC_client_method) failed");
        return JNI_FALSE;
    }

    SSL *conn = nullptr;
    BIO_ADDR *peerBioAddr = nullptr;
    bool handshakeOk = false;

    do {
        if (SSL_CTX_set_min_proto_version(ctx, TLS1_3_VERSION) != 1) break;
        if (SSL_CTX_set_alpn_protos(ctx, kAlpnProtos, kAlpnProtosLen) != 0) break;
        if (SSL_CTX_use_certificate(ctx, h->clientCert) != 1) break;
        if (SSL_CTX_use_PrivateKey(ctx, h->clientKey) != 1) break;
        SSL_CTX_set_verify(ctx, SSL_VERIFY_NONE, nullptr);

        conn = SSL_new(ctx);
        if (!conn) break;
        if (SSL_set_tlsext_host_name(conn, "miffan-p2p") != 1) break;
        if (SSL_set_blocking_mode(conn, 0) != 1) break;
        if (SSL_set_default_stream_mode(conn, SSL_DEFAULT_STREAM_MODE_NONE) != 1) break;
        if (SSL_set_incoming_stream_policy(conn, SSL_INCOMING_STREAM_POLICY_REJECT, 0) != 1) break;

        BIO *bio = BIO_new_dgram(h->udpFd, BIO_NOCLOSE);
        if (!bio) break;
        SSL_set_bio(conn, bio, bio);

        peerBioAddr = BIO_ADDR_new();
        if (!peerBioAddr) break;
        if (BIO_ADDR_rawmake(peerBioAddr, family, rawAddr, rawLen, htons(static_cast<uint16_t>(peerPort))) != 1) {
            break;
        }
        if (SSL_set1_initial_peer_addr(conn, peerBioAddr) != 1) break;

        auto deadline = std::chrono::steady_clock::now() +
            std::chrono::milliseconds(timeoutMs > 0 ? timeoutMs : 5000);

        while (true) {
            int cr = SSL_connect(conn);
            if (cr == 1) {
                handshakeOk = true;
                break;
            }
            int sslErr = SSL_get_error(conn, cr);
            if (sslErr != SSL_ERROR_WANT_READ && sslErr != SSL_ERROR_WANT_WRITE) {
                logError("SSL_connect failed");
                break;
            }
            auto now = std::chrono::steady_clock::now();
            if (now >= deadline) {
                __android_log_print(ANDROID_LOG_WARN, kTag, "QUIC handshake timed out");
                break;
            }
            int64_t remMs = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count();
            int waitMs = static_cast<int>(std::min<int64_t>(remMs, 500));

            struct timeval tv{};
            int isInf = 0;
            if (SSL_get_event_timeout(conn, &tv, &isInf) == 1 && !isInf) {
                int64_t evMs = static_cast<int64_t>(tv.tv_sec) * 1000 + (tv.tv_usec + 999) / 1000;
                if (evMs < 0) evMs = 0;
                if (evMs < waitMs) waitMs = static_cast<int>(evMs);
            }

            struct pollfd pfds[2];
            pfds[0].fd = h->udpFd;
            pfds[0].events = static_cast<short>(POLLIN | (SSL_net_write_desired(conn) == 1 ? POLLOUT : 0));
            pfds[0].revents = 0;
            pfds[1].fd = h->wakePipe[0];
            pfds[1].events = POLLIN;
            pfds[1].revents = 0;

            int pr = poll(pfds, 2, waitMs);
            if (pr > 0 && (pfds[1].revents & POLLIN)) {
                break;
            }
            if (SSL_handle_events(conn) != 1) {
                logError("SSL_handle_events during handshake failed");
                break;
            }
        }

        if (!handshakeOk) break;

        // Pin server leaf certificate SHA-256 against authenticated `hostCert` from challenge.
        X509 *peerCert = SSL_get1_peer_certificate(conn);
        if (!peerCert) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "Missing QUIC server certificate");
            handshakeOk = false;
            break;
        }
        unsigned char peerHash[32];
        unsigned int mdLen = 0;
        bool digestOk = (X509_digest(peerCert, EVP_sha256(), peerHash, &mdLen) == 1 && mdLen == 32);
        X509_free(peerCert);
        if (!digestOk || CRYPTO_memcmp(peerHash, expectedHash, 32) != 0) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "QUIC server certificate SHA-256 mismatch");
            handshakeOk = false;
            break;
        }

        // Reactor drives SSL_handle_events explicitly; avoid implicit ticks inside every SSL_read_ex/SSL_write_ex.
        if (SSL_set_event_handling_mode(conn, SSL_VALUE_EVENT_HANDLING_MODE_EXPLICIT) != 1) {
            logError("SSL_set_event_handling_mode(EXPLICIT) failed");
        }
    } while (false);

    if (peerBioAddr) {
        BIO_ADDR_free(peerBioAddr);
    }

    if (!handshakeOk) {
        if (conn) SSL_free(conn);
        SSL_CTX_free(ctx);
        return JNI_FALSE;
    }

    {
        std::lock_guard<std::mutex> lk(h->mu);
        h->connecting = false;
        connectingGuard.armed = false;
        if (h->shutdownRequested) {
            SSL_free(conn);
            SSL_CTX_free(ctx);
            return JNI_FALSE;
        }
        h->sslCtx = ctx;
        h->conn = conn;
        h->connected = true;
        h->reactorStarted = true;
        h->reactorThread = std::thread([raw = h.get()]() {
            raw->reactorLoop();
        });
    }
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeOpenStream(
        JNIEnv *, jclass, jlong handle, jint timeoutMs) {
    auto h = getHandle(handle);
    if (!h) return -1;

    auto req = std::make_shared<PendingOpen>();
    {
        std::lock_guard<std::mutex> lk(h->mu);
        if (!h->connected || h->connDead || h->shutdownRequested) return -1;
        h->pendingOpens.push_back(req);
    }
    h->wakeReactor();

    int64_t orphanStreamId = -1;
    bool timedOut = false;
    {
        std::unique_lock<std::mutex> olk(req->mu);
        auto dur = std::chrono::milliseconds(timeoutMs > 0 ? timeoutMs : 5000);
        if (!req->cv.wait_for(olk, dur, [&]() { return req->done; })) {
            timedOut = true;
            if (req->done && req->streamId > 0) {
                orphanStreamId = req->streamId;
            } else {
                req->cancelled = true;
            }
        }
    }
    if (timedOut) {
        if (orphanStreamId > 0) {
            requestLocalStreamClose(h, orphanStreamId);
        } else {
            std::lock_guard<std::mutex> lk(h->mu);
            auto &q = h->pendingOpens;
            q.erase(std::remove(q.begin(), q.end(), req), q.end());
        }
        return -1;
    }
    return static_cast<jlong>(req->streamId);
}

JNIEXPORT jint JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeStreamRead(
        JNIEnv *env, jclass, jlong handle, jlong streamId, jbyteArray buf, jint off, jint len, jint timeoutMs) {
    auto h = getHandle(handle);
    if (!h || !buf || off < 0 || len < 0) return -1;
    if (len == 0) return 0;
    jsize arrLen = env->GetArrayLength(buf);
    if (off > arrLen || len > arrLen - off) return -1;

    std::shared_ptr<StreamState> st;
    {
        std::lock_guard<std::mutex> lk(h->mu);
        auto it = h->streams.find(static_cast<int64_t>(streamId));
        if (it == h->streams.end()) return -1;
        st = it->second;
    }

    uint8_t stackBuf[kStackChunkSize];
    std::vector<uint8_t> heapBuf;
    size_t maxCopy = std::min<size_t>(static_cast<size_t>(len), kRxRingCap);
    uint8_t *dst = stackBuf;
    if (maxCopy > kStackChunkSize) {
        try {
            heapBuf.resize(maxCopy);
        } catch (const std::bad_alloc &) {
            return -1;
        }
        dst = heapBuf.data();
    }

    size_t taken = 0;
    bool needWake = false;
    {
        std::unique_lock<std::mutex> slk(st->mu);
        auto readyPred = [&]() {
            return !st->rxRing.empty() || st->rxEof || st->closedByLocal || st->failed;
        };
        if (!readyPred()) {
            if (timeoutMs > 0) {
                if (!st->cv.wait_for(slk, std::chrono::milliseconds(timeoutMs), readyPred)) {
                    return -2;  // SocketTimeoutException sentinel
                }
            } else {
                st->cv.wait(slk, readyPred);
            }
        }
        if (st->rxRing.empty()) {
            return -1;
        }
        taken = st->rxRing.pop(dst, maxCopy);
        if (st->rxStalled && st->rxRing.freeSpace() > 0) {
            st->rxStalled = false;
            needWake = true;
        }
    }
    if (needWake) {
        h->wakeReactor();
    }
    env->SetByteArrayRegion(buf, off, static_cast<jsize>(taken), reinterpret_cast<const jbyte *>(dst));
    if (env->ExceptionCheck()) return -1;
    return static_cast<jint>(taken);
}

JNIEXPORT jboolean JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeStreamWrite(
        JNIEnv *env, jclass, jlong handle, jlong streamId, jbyteArray buf, jint off, jint len) {
    auto h = getHandle(handle);
    if (!h || !buf || off < 0 || len < 0) return JNI_FALSE;
    if (len == 0) return JNI_TRUE;
    jsize arrLen = env->GetArrayLength(buf);
    if (off > arrLen || len > arrLen - off) return JNI_FALSE;

    std::shared_ptr<StreamState> st;
    {
        std::lock_guard<std::mutex> lk(h->mu);
        if (h->connDead || h->shutdownRequested) return JNI_FALSE;
        auto it = h->streams.find(static_cast<int64_t>(streamId));
        if (it == h->streams.end()) return JNI_FALSE;
        st = it->second;
    }

    uint8_t stackBuf[kStackChunkSize];
    size_t remaining = static_cast<size_t>(len);
    size_t srcOffset = static_cast<size_t>(off);
    while (remaining > 0) {
        size_t slice = std::min(remaining, kStackChunkSize);
        env->GetByteArrayRegion(buf, static_cast<jsize>(srcOffset), static_cast<jsize>(slice),
                                reinterpret_cast<jbyte *>(stackBuf));
        if (env->ExceptionCheck()) return JNI_FALSE;
        size_t pos = 0;
        while (pos < slice) {
            {
                std::unique_lock<std::mutex> slk(st->mu);
                st->cv.wait(slk, [&]() {
                    return st->txRing.freeSpace() > 0 || st->txClosed || st->closedByLocal || st->failed;
                });
                if (st->txClosed || st->closedByLocal || st->failed) {
                    return JNI_FALSE;
                }
                pos += st->txRing.push(stackBuf + pos, slice - pos);
            }
            h->wakeReactor();
        }
        srcOffset += slice;
        remaining -= slice;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeStreamClose(
        JNIEnv *, jclass, jlong handle, jlong streamId) {
    auto h = getHandle(handle);
    if (!h) return;
    requestLocalStreamClose(h, static_cast<int64_t>(streamId));
}

JNIEXPORT jboolean JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeIsAlive(JNIEnv *, jclass, jlong handle) {
    auto h = getHandle(handle);
    if (!h) return JNI_FALSE;
    std::lock_guard<std::mutex> lk(h->mu);
    return (h->connected && !h->connDead && !h->shutdownRequested) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_me_rerere_workspace_relay_NativeP2pQuicJni_nativeDestroy(JNIEnv *, jclass, jlong handle) {
    std::shared_ptr<QuicHandle> h;
    {
        std::lock_guard<std::mutex> lk(gHandlesMu);
        auto it = gHandles.find(handle);
        if (it == gHandles.end()) return;
        h = std::move(it->second);
        gHandles.erase(it);
    }
    if (!h) return;
    {
        std::lock_guard<std::mutex> lk(h->mu);
        h->shutdownRequested = true;
    }
    h->markConnectionDead();
    h->wakeReactor();
    if (h->reactorThread.joinable()) {
        h->reactorThread.join();
    }
}

}  // extern "C"
