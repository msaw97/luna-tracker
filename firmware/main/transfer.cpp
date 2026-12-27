#include "transfer.hpp"
#include "ota.hpp"
#include <esp_ota_ops.h>
#include <mbedtls/ecdsa.h>
#include <mbedtls/sha256.h>
#include <algorithm>
#include <cstdio>
#include <cstring>

namespace luna {
namespace {
constexpr size_t slot_size = 3 * 1024 * 1024;
using Header = uint8_t[112];
using Prefix = uint8_t[288]; // ESP image header, first segment header and esp_app_desc_t

uint32_t be32(const uint8_t* src) {
    return uint32_t(src[0]) << 24 | uint32_t(src[1]) << 16 | uint32_t(src[2]) << 8 | src[3];
}

bool authenticated(const Header& header, const uint8_t (&owner)[65]) {
    uint8_t digest[32];
    mbedtls_ecp_group group;
    mbedtls_ecp_point pub;
    mbedtls_mpi r, s;
    mbedtls_ecp_group_init(&group);
    mbedtls_ecp_point_init(&pub);
    mbedtls_mpi_init(&r);
    mbedtls_mpi_init(&s);
    const bool ok = mbedtls_sha256(header, 48, digest, 0) == 0 &&
        mbedtls_ecp_group_load(&group, MBEDTLS_ECP_DP_SECP256R1) == 0 &&
        mbedtls_ecp_point_read_binary(&group, &pub, owner, sizeof(owner)) == 0 &&
        mbedtls_ecp_check_pubkey(&group, &pub) == 0 &&
        mbedtls_mpi_read_binary(&r, header + 48, 32) == 0 &&
        mbedtls_mpi_read_binary(&s, header + 80, 32) == 0 &&
        mbedtls_ecdsa_verify(&group, digest, sizeof(digest), &pub, &r, &s) == 0;
    mbedtls_mpi_free(&s);
    mbedtls_mpi_free(&r);
    mbedtls_ecp_point_free(&pub);
    mbedtls_ecp_group_free(&group);
    return ok;
}

bool compatible(const Prefix& app, uint32_t revision) {
    char version[20];
    std::snprintf(version, sizeof(version), "ll1-%u", static_cast<unsigned>(revision));
    return app[0] == 0xe9 && app[12] == 9 && app[13] == 0 && app[23] == 1 &&
           !std::memcmp(app + 32, "\x32\x54\xcd\xab", 4) &&
           !std::memcmp(app + 48, version, std::strlen(version) + 1) &&
           !std::memcmp(app + 80, "luna-link", sizeof("luna-link"));
}

// Leave the bootable prefix erased until the signed digest covers the exact
// bytes read back from flash. Even a power cut mid-upload then leaves no header.
bool stage(UpdateStream& stream, const esp_partition_t* target, esp_ota_handle_t handle,
           const Prefix& app, size_t length, const uint8_t* expected) {
    mbedtls_sha256_context sha;
    mbedtls_sha256_init(&sha);
    bool ok = mbedtls_sha256_starts(&sha, 0) == 0 && mbedtls_sha256_update(&sha, app, sizeof(app)) == 0;
    uint8_t chunk[2048], digest[32];
    for (size_t pos = sizeof(app); ok && pos < length;) {
        const size_t count = std::min(sizeof(chunk), length - pos);
        ok = stream.read(chunk, count) &&
             esp_ota_write_with_offset(handle, chunk, count, pos) == ESP_OK &&
             esp_partition_read(target, pos, chunk, count) == ESP_OK &&
             mbedtls_sha256_update(&sha, chunk, count) == 0;
        pos += count;
    }
    ok = ok && mbedtls_sha256_finish(&sha, digest) == 0 && !std::memcmp(digest, expected, sizeof(digest));
    mbedtls_sha256_free(&sha);
    return ok && esp_ota_write_with_offset(handle, app, sizeof(app), 0) == ESP_OK;
}
}  // namespace

UpdateResult receive_update(UpdateStream& stream, Role role, uint32_t current, const uint8_t (&owner)[65]) {
    constexpr auto reject = UpdateResult::Rejected;
    if (role != Role::Receiver && role != Role::Tracker) return reject;
    char request[10];
    if (!stream.read(request, sizeof(request))) return UpdateResult::Probe; // status only
    if (std::memcmp(request, "LL1 PUT ", 8) || request[8] != static_cast<char>(role) || request[9] != '\n') return reject;

    Header header;
    if (!stream.read(header, sizeof(header)) || std::memcmp(header, "LUNAOTA1", 8)) return reject;
    const uint32_t revision = be32(header + 8);
    const size_t length = be32(header + 12);
    if (revision <= current || revision > INT32_MAX || length < sizeof(Prefix) || length > slot_size ||
        !authenticated(header, owner)) return reject;
    Prefix app;
    if (!stream.read(app, sizeof(app)) || !compatible(app, revision)) return reject;

    const auto* running = esp_ota_get_running_partition();
    if (boot_image() != BootImage::Stable || !running || running != esp_ota_get_boot_partition()) return reject;
    const auto* target = esp_ota_get_next_update_partition(running);
    if (!target || target->size != slot_size ||
        !((running->address == 0x10000 && target->address == 0x310000) ||
          (running->address == 0x310000 && target->address == 0x10000))) return reject;

    esp_ota_handle_t handle{};
    if (esp_ota_begin(target, length, &handle) != ESP_OK) return reject;
    if (!stage(stream, target, handle, app, length, header + 16)) {
        esp_ota_abort(handle);
        return reject;
    }
    // esp_ota_end consumes the handle on both success and failure.
    if (esp_ota_end(handle) != ESP_OK || esp_ota_set_boot_partition(target) != ESP_OK) return reject;
    return UpdateResult::Selected;
}
}  // namespace luna
