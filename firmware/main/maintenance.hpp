#pragma once

#include <cstdint>
#include <string_view>

namespace luna {
inline bool valid_password(std::string_view s) {
    constexpr std::string_view alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    return s.size() >= 16 && s.size() <= 63 && s.find_first_not_of(alphabet) == s.npos &&
           s.find_first_not_of(s.front()) != s.npos;
}

// BOOT is a strapping pin. Ignore a low level at startup and a stuck button.
class MaintenanceButton {
    bool released_{}, held_{};
    uint64_t since_{};
public:
    bool sample(bool pressed, uint64_t now_ms) {
        if (!pressed) {
            const bool activate = held_ && now_ms - since_ >= 3000 && now_ms - since_ <= 10000;
            released_ = true;
            held_ = false;
            return activate;
        }
        if (released_) {
            released_ = false;
            held_ = true;
            since_ = now_ms;
        }
        if (held_ && now_ms - since_ > 10000) held_ = false;
        return false;
    }
    bool held() const { return held_; }
};
}  // namespace luna
