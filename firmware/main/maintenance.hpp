#pragma once

#include <cstdint>
#include <cstring>
#include <string_view>

namespace luna {
inline bool valid_password(std::string_view s) {
    constexpr std::string_view alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    return s.size() >= 16 && s.size() <= 63 && s.find_first_not_of(alphabet) == s.npos &&
           s.find_first_not_of(s.front()) != s.npos;
}

enum class Activation { None, Wifi, Usb };

// BOOT is a strapping pin. Ignore a low level at startup and a stuck button.
class MaintenanceButton {
    bool released_{}, held_{};
    uint64_t since_{}, usb_until_{};
    char nonce_[17]{};
public:
    bool request_usb(std::string_view nonce, uint64_t now_ms) {
        if (held_ || nonce.size() != 16) return false;
        released_ = false; // Must observe BOOT high *after* the request, then a fresh press.
        std::memcpy(nonce_, nonce.data(), 16);
        usb_until_ = now_ms + 30000;
        return true;
    }
    void cancel_usb() { usb_until_ = 0; }
    const char* nonce() const { return nonce_; }

    Activation sample(bool pressed, uint64_t now_ms) {
        if (!pressed) {
            released_ = true;
            if (!held_) return Activation::None;
            held_ = false;
            const auto duration = now_ms - since_;
            const bool usb = now_ms < usb_until_ && duration >= 750 && duration <= 2500;
            cancel_usb();
            if (usb) return Activation::Usb;
            if (duration >= 3000 && duration <= 10000) return Activation::Wifi;
            return Activation::None;
        }
        if (released_) {
            released_ = false;
            held_ = true;
            since_ = now_ms;
        }
        if (held_ && now_ms - since_ > 10000) {
            held_ = false;
            cancel_usb();
        }
        return Activation::None;
    }
    bool held() const { return held_; }
};
}  // namespace luna
