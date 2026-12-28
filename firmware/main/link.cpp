#include "link.hpp"
#include <mbedtls/gcm.h>
#include <mbedtls/md.h>
#include <mbedtls/platform_util.h>

namespace luna {
namespace {
using Body = std::array<uint8_t, 15>;
constexpr size_t header_size = 9, tag_size = 16;
static_assert(header_size + Body{}.size() + tag_size == Frame{}.size());

void put(uint8_t* dst, uint64_t n, size_t width) {
    while (width) {
        dst[--width] = static_cast<uint8_t>(n);
        n >>= 8;
    }
}
uint64_t get(const uint8_t* src, size_t width) {
    uint64_t result = 0;
    while (width--) result = (result << 8) | *src++;
    return result;
}

bool valid(const Message& m, Role sender) {
    if (!m.counter || m.counter > max_counter) return false;
    const bool query = m.kind == Kind::Get || m.kind == Kind::Probe;
    if (query ? m.profile != Profile::None : !period_ms(m.profile)) return false;
    const bool reference = m.reply_to > 0 && m.reply_to <= max_counter;
    switch (m.kind) {
        case Kind::Position:
            return sender == Role::Tracker && !m.reply_to &&
                   (m.fix.lat_e7 || m.fix.lon_e7) &&
                   m.fix.lat_e7 >= -900000000 && m.fix.lat_e7 <= 900000000 &&
                   m.fix.lon_e7 >= -1800000000 && m.fix.lon_e7 <= 1800000000 &&
                   m.fix.unix_ms >= 1704067200000ULL && m.fix.unix_ms < 4102444800000ULL;
        case Kind::Unverified: return sender == Role::Tracker && fast(m.profile) && !m.reply_to;
        case Kind::Configuring:
        case Kind::Status: return sender == Role::Tracker && !m.reply_to;
        case Kind::Probe:
        case Kind::Get:
        case Kind::Set: return sender == Role::Receiver && reference;
        case Kind::Peer:
        case Kind::Applied:
        case Kind::Error: return sender == Role::Tracker && reference;
    }
    return false;
}

// 96-bit GCM IV: direction-specific prefix + never-reused per-sender counter.
struct Crypto {
    mbedtls_gcm_context ctx;
    Body body{};
    uint8_t iv[12] = {'L', 'L', '1'};
    Crypto(Role sender, uint64_t counter) {
        mbedtls_gcm_init(&ctx);
        iv[3] = static_cast<uint8_t>(sender);
        put(iv + 4, counter, 8);
    }
    bool init(const Key& key) {
        return mbedtls_gcm_setkey(&ctx, MBEDTLS_CIPHER_ID_AES, key.data(), 256) == 0;
    }
    ~Crypto() {
        mbedtls_gcm_free(&ctx);
        mbedtls_platform_zeroize(body.data(), body.size());
    }
};
}  // namespace

bool mac(const Key& key, std::string_view text, Key& result) {
    auto* sha = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
    return sha && mbedtls_md_hmac(sha, key.data(), key.size(),
        reinterpret_cast<const uint8_t*>(text.data()), text.size(), result.data()) == 0;
}

bool seal(const Key& key, Role sender, const Message& msg, Frame& frame) {
    if (!valid(msg, sender)) return false;
    Crypto c(sender, msg.counter);
    frame[0] = static_cast<uint8_t>(msg.kind);
    put(frame.data() + 1, msg.counter, 8);
    c.body[0] = static_cast<uint8_t>(msg.profile);
    if (msg.kind == Kind::Position) {
        put(c.body.data() + 1, static_cast<uint32_t>(msg.fix.lat_e7), 4);
        put(c.body.data() + 5, static_cast<uint32_t>(msg.fix.lon_e7), 4);
        put(c.body.data() + 9, msg.fix.unix_ms / 1000, 4);
        put(c.body.data() + 13, msg.fix.unix_ms % 1000, 2);
    } else {
        put(c.body.data() + 1, msg.reply_to, 8);
    }
    return c.init(key) && mbedtls_gcm_crypt_and_tag(&c.ctx, MBEDTLS_GCM_ENCRYPT, c.body.size(),
        c.iv, sizeof(c.iv), frame.data(), header_size, c.body.data(), frame.data() + header_size,
        tag_size, frame.data() + frame.size() - tag_size) == 0;
}

bool open(const Key& key, Role sender, const Frame& frame, Message& msg) {
    Message m{};
    m.counter = get(frame.data() + 1, 8);
    Crypto c(sender, m.counter);
    if (!c.init(key) || mbedtls_gcm_auth_decrypt(&c.ctx, c.body.size(), c.iv, sizeof(c.iv),
        frame.data(), header_size, frame.data() + frame.size() - tag_size, tag_size,
        frame.data() + header_size, c.body.data()) != 0) return false;
    m.kind = static_cast<Kind>(frame[0]);
    m.profile = static_cast<Profile>(c.body[0]);
    if (m.kind == Kind::Position) {
        m.fix.lat_e7 = static_cast<int32_t>(get(c.body.data() + 1, 4));
        m.fix.lon_e7 = static_cast<int32_t>(get(c.body.data() + 5, 4));
        auto ms = get(c.body.data() + 13, 2);
        if (ms > 999) return false;
        m.fix.unix_ms = get(c.body.data() + 9, 4) * 1000 + ms;
    } else {
        m.reply_to = get(c.body.data() + 1, 8);
        if (get(c.body.data() + 9, 6)) return false;
    }
    if (!valid(m, sender)) return false;
    msg = m;
    return true;
}
}  // namespace luna
