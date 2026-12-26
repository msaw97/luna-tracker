#pragma once

#include "gnss.hpp"
#include <array>
#include <cstdint>
#include <string_view>

namespace luna {
using Key = std::array<uint8_t, 32>;
using Frame = std::array<uint8_t, 40>;
constexpr uint64_t max_counter = INT64_MAX;

enum class Role : uint8_t { New = 'N', Tracker = 'T', Receiver = 'R' };
enum class Kind : uint8_t { Position = 0x11, Status, Get, Set, Applied, Error };
enum class Profile : uint8_t { None, Active, Walk, Eco };
constexpr unsigned period(Profile p) {
    switch (p) {
        case Profile::Active: return 1;
        case Profile::Walk: return 10;
        case Profile::Eco: return 300;
        default: return 0;
    }
}
struct Message {
    Kind kind{};
    Profile profile{};
    uint64_t counter{};
    uint64_t reply_to{};
    Fix fix{};
};

// The master key is provisioned over local USB only. Radio and INFO uses are domain separated.
bool mac(const Key& key, std::string_view text, Key& result);
bool seal(const Key& radio_key, Role sender, const Message& msg, Frame& frame);
bool open(const Key& radio_key, Role expected_sender, const Frame& frame, Message& msg);
}  // namespace luna
