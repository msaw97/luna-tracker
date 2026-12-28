#include "node.hpp"
#include <mbedtls/platform_util.h>
#include <algorithm>
#include <charconv>
#include <cstdarg>
#include <cstdio>
#include <cstring>

namespace luna {
namespace {
constexpr std::string_view hex = "0123456789abcdef";

bool valid_hex(std::string_view s, size_t count) {
    return s.size() == count && s.find_first_not_of(hex) == s.npos && s.find_first_not_of('0') != s.npos;
}

bool parse_key(std::string_view text, Key& key) {
    if (!valid_hex(text, 64)) return false;
    for (size_t i = 0; i < key.size(); ++i)
        key[i] = static_cast<uint8_t>(hex.find(text[2*i]) * 16 + hex.find(text[2*i+1]));
    return std::any_of(key.begin(), key.end(), [&](auto v) { return v != key[0]; });
}

Profile parse_settings(std::string_view value, bool cfg2) {
    Settings s{};
    for (auto part : {&s.gps_ms, &s.radio_ms, &s.sf}) {
        if (value.empty() || value.front() == '0') return Profile::None;
        auto end = value.data() + value.size();
        const auto [stop, error] = std::from_chars(value.data(), end, *part);
        if (error != std::errc{}) return Profile::None;
        if (part == &s.sf) {
            if (stop != end || (!cfg2 && s.radio_ms > 300)) return Profile::None;
            if (!cfg2) s.radio_ms *= 1000;
            const auto profile = profile_for(s);
            return fast(profile) == cfg2 ? profile : Profile::None;
        }
        if (stop == end || *stop != ':') return Profile::None;
        value.remove_prefix(stop - value.data() + 1);
    }
    return Profile::None;
}

Profile parse_period(std::string_view value) {
    if (value == "1") return Profile::Active;
    if (value == "10") return Profile::Walk;
    if (value == "300") return Profile::Eco;
    return Profile::None;
}
}  // namespace

void Node::output(const char* fmt, ...) {
    char buf[128];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (n > 0 && static_cast<size_t>(n) < sizeof(buf)) board_.usb({buf, static_cast<size_t>(n)});
    mbedtls_platform_zeroize(buf, sizeof(buf));
}

void Node::input(char byte) {
    // Never switch parsers with a pipelined line or partial command in flight.
    if (maintenance_) maintenance_->cancel_usb();
    if (byte == '\n') {
        if (used_ && (used_ >= sizeof(line_) || !command({line_, used_}))) board_.usb("LL1 ERROR");
        mbedtls_platform_zeroize(line_, sizeof(line_));
        used_ = 0;
    } else if (byte < ' ' || byte > '~' || used_ >= sizeof(line_) - 1) {
        used_ = sizeof(line_);  // discard the entire malformed line, never reparse a suffix
    } else {
        line_[used_++] = byte;
    }
}

bool Node::command(std::string_view line) {
    if (fault_ || !line.starts_with("LL1 ")) return false;
    line.remove_prefix(4);
    const auto sep = line.find(' ');
    if (sep == line.npos) return false;
    const auto verb = line.substr(0, sep);
    line.remove_prefix(sep + 1);
    auto nonce = line.substr(0, 16);
    if (!valid_hex(nonce, 16)) return false;
    const auto args = line.substr(16);
    const char* status = state_.armed ? "ARMED" : state_.role == Role::New ? "NEW" : "STAGED";
    if (verb == "VERSION" && args.empty()) {
        output("LL1 VERSION %.16s %c %s %u %d", nonce.data(), static_cast<char>(state_.role), status,
               static_cast<unsigned>(LUNA_BUILD), maintenance_ ? 1 : 0);
        return true;
    }
    if (verb == "UPDATE" && maintenance_ && state_.armed &&
        (state_.role == Role::Tracker || state_.role == Role::Receiver)) {
        char expected[16];
        std::snprintf(expected, sizeof(expected), " %c %u", static_cast<char>(state_.role), static_cast<unsigned>(LUNA_BUILD));
        if (args != expected || !maintenance_->request_usb(nonce, board_.now())) return false;
        telemetry_ = {};
        output("LL1 WAIT %s", maintenance_->nonce());
        return true;
    }
    if (verb == "INFO" && args.empty()) {
        session_[0] = 0;
        telemetry_ = {};
        peer_cfg2_ = false;
        request_ = {};
        std::memcpy(setup_, nonce.data(), 16);
        char proof[65] = "-";
        if (state_.role != Role::New) {
            Key hmac{};
            if (!mac(state_.master, nonce, hmac)) return false;
            for (size_t i = 0; i < hmac.size(); ++i) {
                proof[i*2] = hex[hmac[i] >> 4];
                proof[i*2 + 1] = hex[hmac[i] & 15];
            }
        }
        output("LL1 INFO %s %c %s %s", setup_, static_cast<char>(state_.role), status, proof);
        return true;
    }
    if (verb == "STAGE" && nonce == setup_ && state_.role == Role::New &&
        args.size() == 67 && (args.starts_with(" T ") || args.starts_with(" R "))) {
        auto role = static_cast<Role>(args[1]);
        Key key{};
        const bool ok = parse_key(args.substr(3), key) && board_.stage(role, key);
        if (ok) {
            state_.role = role;
            state_.master = key;
            output("LL1 STAGED %s", setup_);
        }
        mbedtls_platform_zeroize(key.data(), key.size());
        setup_[0] = 0;
        return ok;
    }
    if (verb == "ARM" && nonce == setup_ && state_.role != Role::New && args.empty()) {
        if (!state_.armed) {
            if (!board_.persist(Field::Armed, 1)) return false;
            state_.armed = true;
            if (!begin()) return false;
        }
        output("LL1 ARMED %s", setup_);
        setup_[0] = 0;
        return true;
    }
    if (verb == "WIFI" && nonce == setup_ && state_.armed) {
        const bool ok = args.starts_with(' ') && valid_password(args.substr(1)) &&
                        board_.save_wifi_password(args.substr(1));
        if (ok) output("LL1 SAVED %s", setup_);
        setup_[0] = 0;
        return ok;
    }
    if (!state_.armed || state_.role != Role::Receiver) return false;
    if (verb == "HELLO" && args.empty()) {
        setup_[0] = 0;
        telemetry_ = {};
        peer_cfg2_ = false;
        request_ = {};
        std::memcpy(session_, nonce.data(), 16);
        output("LL1 READY %s", session_);
        output("LL1 CAPS %s CFG1", session_);
        output("LL1 CAPS %s CFG2", session_);
        return true;
    }
    if (nonce != session_ || request_.kind != Kind{}) return false;
    if (verb == "GET" && args.empty()) {
        request_.kind = Kind::Get;
    } else if (verb == "PROBE" && args.empty()) {
        peer_cfg2_ = false;
        request_.kind = Kind::Probe;
    } else if ((verb == "SET" || verb == "CONFIG" || (verb == "CONFIG2" && peer_cfg2_)) && args.starts_with(' ')) {
        const auto desired = verb == "SET" ? parse_period(args.substr(1)) : parse_settings(args.substr(1), verb == "CONFIG2");
        if (desired == Profile::None) return false;
        request_.kind = Kind::Set;
        request_.desired = desired;
    } else {
        return false;
    }
    request_.expires = board_.now() + 930000;
    output("LL1 QUEUED %s", session_);
    return true;
}
}  // namespace luna
