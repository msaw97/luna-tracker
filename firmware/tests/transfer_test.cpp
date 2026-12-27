#include "maintenance.hpp"
#include "ota.hpp"
#include "transfer.hpp"
#include <esp_ota_ops.h>
#include <mbedtls/ecdsa.h>
#include <mbedtls/sha256.h>
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>
#include <random>
#include <vector>

namespace {
using namespace luna;
#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "transfer_test.cpp:%d: %s\n", __LINE__, #x); std::exit(1); } } while (false)
using Bytes = std::vector<uint8_t>;
struct Input final : UpdateStream {
    Bytes wire;
    size_t pos{};
    bool read(void* buffer, size_t count) override {
        if (wire.size() - pos < count) return false;
        std::memcpy(buffer, wire.data() + pos, count);
        pos += count;
        return true;
    }
};

esp_partition_t a{"app0", "app", "ota_0", 0x10000, 0x300000};
esp_partition_t b{"app1", "app", "ota_1", 0x310000, 0x300000};
enum class Fail { None, Begin, Read, Write, End, Select, Corrupt };
struct Flash {
    esp_partition_t *running{&a}, *next{&b};
    BootImage image{BootImage::Stable};
    Fail fail{};
    bool started{}, aborted{}, ended{}, selected{}, prefix{};
    Bytes data;
} flash;
uint8_t owner[65];

// A fresh synthetic signer per test run. No production trust anchor or radio needed.
int random_bytes(void*, unsigned char* p, size_t n) {
    static std::random_device random;
    while (n--) *p++ = static_cast<uint8_t>(random());
    return 0;
}
Bytes fixture() {
    Bytes package(112 + 8192);
    auto* p = package.data();
    std::memcpy(p, "LUNAOTA1", 8);
    p[11] = 2;
    p[14] = 32;
    auto* app = p + 112;
    app[0] = 0xe9; app[12] = 9; app[23] = 1;
    std::memcpy(app + 32, "\x32\x54\xcd\xab", 4);
    std::memcpy(app + 48, "ll1-2", 5);
    std::memcpy(app + 80, "luna-link", 9);
    std::fill(app + 288, app + 8192, 0x5a);
    uint8_t digest[32];
    CHECK(mbedtls_sha256(app, 8192, p + 16, 0) == 0 && mbedtls_sha256(p, 48, digest, 0) == 0);
    mbedtls_ecp_group group;
    mbedtls_ecp_group_init(&group);
    mbedtls_ecp_point pub;
    mbedtls_ecp_point_init(&pub);
    mbedtls_mpi d, r, s;
    mbedtls_mpi_init(&d); mbedtls_mpi_init(&r); mbedtls_mpi_init(&s);
    size_t size{};
    CHECK(!mbedtls_ecp_group_load(&group, MBEDTLS_ECP_DP_SECP256R1));
    CHECK(!mbedtls_ecp_gen_keypair(&group, &d, &pub, random_bytes, nullptr));
    CHECK(!mbedtls_ecp_point_write_binary(&group, &pub, MBEDTLS_ECP_PF_UNCOMPRESSED, &size, owner, 65));
    CHECK(size == 65 && !mbedtls_ecdsa_sign(&group, &r, &s, &d, digest, 32, random_bytes, nullptr));
    CHECK(!mbedtls_mpi_write_binary(&r, p + 48, 32) && !mbedtls_mpi_write_binary(&s, p + 80, 32));
    mbedtls_mpi_free(&d); mbedtls_mpi_free(&r); mbedtls_mpi_free(&s);
    mbedtls_ecp_point_free(&pub); mbedtls_ecp_group_free(&group);
    return package;
}

UpdateResult upload(const Bytes& package, Role role = Role::Tracker, uint32_t current = 1) {
    Input input;
    constexpr std::string_view command = "LL1 PUT T\n";
    input.wire.assign(command.begin(), command.end());
    input.wire.insert(input.wire.end(), package.begin(), package.end());
    return receive_update(input, role, current, owner);
}
void button() {
    MaintenanceButton b;
    CHECK(!b.sample(true, 0) && !b.sample(false, 5000));
    CHECK(!b.sample(true, 6000) && b.held() && !b.sample(false, 8999));
    CHECK(!b.sample(true, 9000) && b.sample(false, 12000) && !b.held());
    CHECK(!b.sample(true, 13000) && !b.sample(true, 23001) && !b.held());
    CHECK(!b.sample(false, 23002));
}
}  // namespace

luna::BootImage luna::boot_image() { return flash.image; }
const esp_partition_t* esp_ota_get_running_partition() { return flash.running; }
const esp_partition_t* esp_ota_get_boot_partition() { return flash.running; }
const esp_partition_t* esp_ota_get_next_update_partition(const esp_partition_t*) { return flash.next; }
int esp_ota_begin(const esp_partition_t* p, size_t n, esp_ota_handle_t* handle) {
    CHECK(!flash.started && p != flash.running && p == flash.next && n <= p->size);
    if (flash.fail == Fail::Begin) return -1;
    flash.started = true;
    flash.data.resize(n, 0xff);
    *handle = 1;
    return ESP_OK;
}
int esp_ota_write_with_offset(esp_ota_handle_t h, const void* src, size_t n, uint32_t pos) {
    CHECK(h == 1 && flash.started && !flash.prefix && pos + n <= flash.data.size());
    if (flash.fail == Fail::Write) return -1;
    if (!pos) flash.prefix = true;
    std::memcpy(flash.data.data() + pos, src, n);
    return ESP_OK;
}
int esp_partition_read(const esp_partition_t* p, size_t pos, void* dst, size_t n) {
    CHECK(p == flash.next && n + pos <= flash.data.size());
    if (flash.fail == Fail::Read) return -1;
    std::memcpy(dst, flash.data.data() + pos, n);
    if (flash.fail == Fail::Corrupt) static_cast<uint8_t*>(dst)[0] ^= 1;
    return ESP_OK;
}
int esp_ota_end(esp_ota_handle_t) {
    CHECK(flash.prefix && !flash.aborted);
    flash.ended = true;
    return flash.fail == Fail::End ? -1 : ESP_OK;
}
int esp_ota_abort(esp_ota_handle_t) {
    CHECK(flash.started && !flash.ended && !flash.aborted);
    flash.aborted = true;
    return ESP_OK;
}
int esp_ota_set_boot_partition(const esp_partition_t* p) {
    CHECK(p == flash.next && flash.ended && !flash.aborted && flash.fail != Fail::End);
    if (flash.fail == Fail::Select) return -1;
    flash.selected = true;
    return ESP_OK;
}

int main(int argc, char** argv) {
    button();
    // Optional interoperability check against a real .luna and its public key.
    Bytes package;
    if (argc == 3) {
        std::ifstream pub(argv[1], std::ios::binary), input(argv[2], std::ios::binary);
        CHECK(pub.read(reinterpret_cast<char*>(owner), 65));
        package.assign(std::istreambuf_iterator<char>(input), {});
        CHECK(package.size() > 4096);
    } else package = fixture();
    Input probe;
    CHECK(receive_update(probe, Role::Receiver, 1, owner) == UpdateResult::Probe);
    CHECK(upload(package, Role::Receiver) == UpdateResult::Rejected);
    CHECK(upload(package, Role::Tracker, INT32_MAX) == UpdateResult::Rejected);
    for (auto pos : {0, 8, 12, 16, 48, 80, 112, 124, 144, 160, 192}) {
        package[pos] ^= 1;
        CHECK(upload(package) == UpdateResult::Rejected);
        package[pos] ^= 1;
    }
    flash.image = BootImage::Trial;
    CHECK(upload(package) == UpdateResult::Rejected);
    flash.image = BootImage::Stable;
    flash.next = flash.running;
    CHECK(upload(package) == UpdateResult::Rejected && !flash.started);
    for (auto fail : {Fail::Begin, Fail::Read, Fail::Write, Fail::Corrupt, Fail::End, Fail::Select}) {
        flash = {};
        flash.fail = fail;
        CHECK(upload(package) == UpdateResult::Rejected && !flash.selected);
        CHECK(!flash.started || flash.ended || (flash.aborted && !flash.prefix));
    }
    flash = {};
    package.back() ^= 1;
    CHECK(upload(package) == UpdateResult::Rejected && flash.aborted && !flash.prefix);
    package.back() ^= 1;
    flash = {};
    CHECK(upload(Bytes(package.begin(), package.end() - 1)) == UpdateResult::Rejected && flash.aborted && !flash.prefix);
    for (bool reverse : {true, false}) {
        flash = {};
        if (reverse) std::swap(flash.running, flash.next);
        CHECK(upload(package) == UpdateResult::Selected && flash.selected);
        CHECK(flash.data == Bytes(package.begin() + 112, package.end()));
    }
}
