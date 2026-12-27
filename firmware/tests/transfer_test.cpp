#include "maintenance.hpp"
#include "ota.hpp"
#include "transfer.hpp"
#include "usb_update.hpp"
#include <esp_ota_ops.h>
#include <mbedtls/base64.h>
#include <mbedtls/ecdsa.h>
#include <mbedtls/sha256.h>
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>
#include <random>
#include <string>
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
const std::string nonce = "0123456789abcdef";
void button() {
    using enum Activation;
    MaintenanceButton b;
    CHECK(b.sample(true, 0) == None && b.sample(false, 5000) == None);
    CHECK(b.sample(true, 6000) == None && b.held() && b.sample(false, 8999) == None);
    CHECK(b.sample(true, 9000) == None && b.sample(false, 12000) == Wifi && !b.held());
    CHECK(b.sample(true, 13000) == None && b.sample(true, 23001) == None && !b.held());
    CHECK(b.sample(false, 23002) == None);
    CHECK(b.request_usb(nonce, 24000));
    CHECK(b.sample(true, 24001) == None && b.sample(false, 25001) == None); // not released first
    CHECK(b.sample(true, 26000) == None && !b.request_usb(nonce, 26100));
    CHECK(b.sample(false, 27000) == Usb);
    CHECK(b.sample(true, 28000) == None && b.sample(false, 29000) == None); // consumed
    CHECK(b.request_usb(nonce, 30000) && b.sample(false, 30001) == None);
    CHECK(b.sample(true, 59000) == None && b.sample(false, 60000) == None); // expired
    CHECK(b.request_usb(nonce, 61000) && b.sample(false, 61001) == None);
    CHECK(b.sample(true, 62000) == None && b.sample(false, 66000) == Wifi);
}

enum class Wire { Normal, Stale, Repeat, BadData, Noise, Truncated, Slow, Deadline, WriteError,
                  StatusWriteError, DrainTimeout };
struct Usb final : UpdatePort {
    const Bytes& package;
    const Wire mode;
    uint64_t time{};
    size_t offset{}, used{};
    bool waited{};
    std::string frame, status;
    Usb(const Bytes& data, Wire mode) : package(data), mode(mode) {}
    uint64_t now() override {
        // Expire the whole window between frames (e.g. during flash erase),
        // even though no individual frame took longer than its own deadline.
        if (mode == Wire::Deadline && flash.started) return 600000;
        return time;
    }
    bool write(std::string_view bytes) override {
        CHECK(status.empty());
        if (!bytes.starts_with("LL1 NEXT ")) {
            status = bytes;
            return mode != Wire::StatusWriteError;
        }
        CHECK(used == frame.size() && offset < package.size()); // no pipelining
        CHECK(flash.started == (offset >= 400));
        const size_t count = offset == 0 ? 112 : offset == 112 ? 288 : std::min<size_t>(1024, package.size() - offset);
        CHECK(bytes == "LL1 NEXT " + nonce + " " + std::to_string(offset) + " " + std::to_string(count) + "\n");
        if (mode == Wire::WriteError) return false;
        uint8_t encoded[1400];
        size_t length{};
        CHECK(!mbedtls_base64_encode(encoded, sizeof(encoded), &length, package.data() + offset, count));
        frame = "LL1 DATA " + nonce + " " + std::to_string(offset) + " " + reinterpret_cast<char*>(encoded) + "\n";
        CHECK(frame.size() < 1500);
        used = 0;
        if (mode == Wire::Stale) frame[9] = 'f';
        if (mode == Wire::BadData) frame[frame.size() - 3] = '!';
        if (mode == Wire::Noise) frame.replace(0, 5, "LL1 S");
        if (mode == Wire::Repeat && offset == 1424) frame.replace(26, 4, "0400");
        if (mode == Wire::Truncated && offset >= 400) frame.pop_back();
        offset += count;
        return true;
    }
    bool wait_tx_done(uint32_t timeout) override {
        CHECK(!status.empty() && !waited && mode != Wire::StatusWriteError);
        CHECK(timeout && timeout <= 500);
        waited = true;
        return mode != Wire::DrainTimeout;
    }
    int read(void* buffer, size_t capacity, uint32_t timeout) override {
        CHECK(timeout && timeout <= 10000);
        if (mode == Wire::Slow) time += 3500;
        const auto count = std::min({capacity, frame.size() - used, size_t(61)});
        std::memcpy(buffer, frame.data() + used, count);
        used += count;
        return count;
    }
};

void usb_transfers(const Bytes& package) {
    for (auto role : {Role::Receiver, Role::Tracker}) {
        flash = {};
        Usb port(package, Wire::Normal);
        const auto outcome = usb_update(port, nonce, role, 1, owner);
        CHECK(outcome.result == UpdateResult::Selected && outcome.status_sent && port.waited);
        CHECK(port.status == "LL1 REBOOT " + nonce + "\n" && port.offset == package.size());
        CHECK(flash.selected && flash.data == Bytes(package.begin() + 112, package.end()));
    }
    for (auto mode : {Wire::Stale, Wire::Repeat, Wire::BadData, Wire::Noise, Wire::Truncated,
                      Wire::Slow, Wire::Deadline, Wire::WriteError}) {
        flash = {};
        Usb port(package, mode);
        const auto outcome = usb_update(port, nonce, Role::Tracker, 1, owner);
        CHECK(outcome.result == UpdateResult::Rejected && outcome.status_sent && port.waited);
        CHECK(port.status == "LL1 ERROR " + nonce + "\n" && !flash.selected && !flash.prefix);
        if (mode == Wire::Truncated || mode == Wire::Repeat || mode == Wire::Deadline) CHECK(flash.aborted);
        else CHECK(!flash.started);
    }
    for (size_t pos : {48, 144, 3000}) {
        flash = {};
        Bytes damaged = package;
        damaged[pos] ^= 1;
        Usb port(damaged, Wire::Normal);
        const auto outcome = usb_update(port, nonce, Role::Tracker, 1, owner);
        CHECK(outcome.result == UpdateResult::Rejected && outcome.status_sent && port.waited);
        CHECK(port.status == "LL1 ERROR " + nonce + "\n" && !flash.selected && !flash.prefix);
        if (pos == 3000) CHECK(flash.aborted);
        else CHECK(!flash.started);
    }
    // A lost REBOOT or ERROR must not change the actual slot selection.
    for (auto fail : {Fail::None, Fail::Select}) {
        for (auto mode : {Wire::Normal, Wire::StatusWriteError, Wire::DrainTimeout}) {
            flash = {};
            flash.fail = fail;
            Usb port(package, mode);
            const auto outcome = usb_update(port, nonce, Role::Receiver, 1, owner);
            CHECK(flash.selected == (fail == Fail::None));
            CHECK(outcome.result == (flash.selected ? UpdateResult::Selected : UpdateResult::Rejected));
            CHECK(port.status == (flash.selected ? "LL1 REBOOT " : "LL1 ERROR ") + nonce + "\n");
            CHECK(port.waited == (mode != Wire::StatusWriteError));
            CHECK(outcome.status_sent == (mode == Wire::Normal));
        }
    }
    flash = {};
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
    usb_transfers(package);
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
