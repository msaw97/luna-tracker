#include "usb_update.hpp"
#include <mbedtls/base64.h>
#include <algorithm>
#include <cstdio>
#include <cstring>

namespace luna {
namespace {
constexpr size_t block = 1024;
constexpr uint64_t window_ms = 600000;
constexpr uint64_t frame_ms = 10000;

// Pull one frame at a time, never granting credit during signature verification,
// flash erase/write or readback. Base64 keeps arbitrary package bytes (including
// LF and station commands) inert even if the device restarts during a frame.
class UsbStream final : public UpdateStream {
    UpdatePort& port_;
    const uint64_t deadline_;
    const Role role_;
    char nonce_[17]{};
    size_t offset_{};
    bool put_{};

    bool frame(uint8_t* dst, size_t count) {
        char line[64];
        const auto until = std::min(deadline_, port_.now() + frame_ms);
        std::snprintf(line, sizeof(line), "LL1 NEXT %s %zu %zu\n", nonce_, offset_, count);
        if (port_.now() >= until || !port_.write(line)) return false;

        std::snprintf(line, sizeof(line), "LL1 DATA %s %zu ", nonce_, offset_);
        const auto prefix = std::strlen(line);
        const auto encoded = (count + 2) / 3 * 4;
        const auto length = prefix + encoded + 1;
        uint8_t bytes[sizeof(line) + (block + 2) / 3 * 4];
        for (size_t pos = 0; pos < length;) {
            const auto now = port_.now();
            if (now >= until) return false;
            const int n = port_.read(bytes + pos, length - pos, until - now);
            if (n <= 0 || static_cast<size_t>(n) > length - pos) return false;
            pos += n;
        }
        if (port_.now() >= until || bytes[length - 1] != '\n' || std::memcmp(bytes, line, prefix)) return false;
        size_t decoded{};
        if (mbedtls_base64_decode(dst, count, &decoded, bytes + prefix, encoded) != 0 || decoded != count) return false;
        offset_ += count;
        return true;
    }

public:
    UsbStream(UpdatePort& port, std::string_view nonce, Role role)
        : port_(port), deadline_(port.now() + window_ms), role_(role) {
        nonce.copy(nonce_, 16);
    }

    bool read(void* buffer, size_t size) override {
        // UPDATE already matched the running role, build and ARMED state. Adapt
        // that command to the shared receiver without a second free-form parser.
        if (!put_) {
            char request[] = "LL1 PUT ?\n";
            if (size != sizeof(request) - 1) return false;
            request[8] = static_cast<char>(role_);
            std::memcpy(buffer, request, size);
            put_ = true;
            return true;
        }
        auto* dst = static_cast<uint8_t*>(buffer);
        while (size) {
            const auto count = std::min(size, block);
            if (!frame(dst, count)) return false;
            size -= count;
            dst += count;
        }
        return true;
    }
};
}  // namespace

UsbUpdateResult usb_update(UpdatePort& port, std::string_view nonce, Role role, uint32_t current,
                           const uint8_t (&owner)[65]) {
    if (nonce.size() != 16) return {UpdateResult::Rejected, false};
    UsbStream stream(port, nonce, role);
    const auto result = receive_update(stream, role, current, owner);
    char line[40];
    std::snprintf(line, sizeof(line), "LL1 %s %.16s\n", result == UpdateResult::Selected ? "REBOOT" : "ERROR", nonce.data());
    // A lost final acknowledgement does not undo boot selection.
    const bool sent = port.write(line) && port.wait_tx_done(500);
    return {result, sent};
}
}  // namespace luna
