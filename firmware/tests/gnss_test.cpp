#include "gnss.hpp"

#include <cstdio>
#include <cstdlib>
#include <initializer_list>
#include <string_view>

namespace {

using luna::Fix;
using luna::Gnss;
using std::string_view;

void check(bool ok, const char *expression, int line) {
    if (!ok) {
        std::fprintf(stderr, "gnss_test.cpp:%d: %s failed\n", line, expression);
        std::exit(EXIT_FAILURE);
    }
}
#define CHECK(expr) check((expr), #expr, __LINE__)

void bytes(Gnss &gnss, uint64_t now, string_view data) {
    for (char c : data) gnss.feed(c, now);
}

// Give even malformed payloads a valid checksum to exercise the parser.
void sentence(Gnss &gnss, uint64_t now, string_view payload) {
    constexpr char hex[] = "0123456789ABCDEF";
    unsigned sum = 0;
    for (char c : payload) sum ^= static_cast<uint8_t>(c);
    gnss.feed('$', now);
    bytes(gnss, now, payload);
    gnss.feed('*', now);
    gnss.feed(hex[sum >> 4], now);
    gnss.feed(hex[sum & 15], now);
    bytes(gnss, now, "\r\n");
}

void stream() {
    Gnss gnss;
    Fix fix{1, 2, 3};
    CHECK(!gnss.latest(0, fix));
    CHECK(fix.lat_e7 == 1 && fix.lon_e7 == 2 && fix.unix_ms == 3);
    constexpr string_view line = "$GNRMC,123519.125,A,4807.038,N,01131.000,E,022.4,084.4,290224,003.1,W,A,V";
    for (auto ending : {"\n", "*7\n", "*7C\n", "*7Z\n", "*7B0\n", "*7B*7B\n"}) {
        bytes(gnss, 1, line);
        bytes(gnss, 1, ending);
        CHECK(!gnss.latest(1, fix));
    }
    bytes(gnss, 2, line.substr(1)); // Missing '$'.
    bytes(gnss, 2, "*7B\n$");
    for (int i = 0; i < 512; ++i) gnss.feed('x', 2);
    bytes(gnss, 2, "\nnoise$GPRMC,");
    gnss.feed('\0', 2);
    bytes(gnss, 2, "$GNRMC,partial");
    bytes(gnss, 3, line);
    bytes(gnss, 3, "*7b");
    CHECK(!gnss.latest(3, fix));
    gnss.feed('\n', 4);
    CHECK(gnss.latest(4, fix));
    CHECK(fix.unix_ms == 1709210119125 && fix.lat_e7 == 481173000 && fix.lon_e7 == 115166667);

    sentence(gnss, 5, "GPRMC,000000.5,A,3351.12345,S,15112.98765,W,,,010324,,,A");
    CHECK(gnss.latest(5, fix));
    CHECK(fix.unix_ms == 1709251200500 && fix.lat_e7 == -338520575 && fix.lon_e7 == -1512164608);
}

void freshness() {
    Gnss gnss;
    Fix fix{};
    constexpr string_view first = "GNRMC,000000,A,0000.000,N,00100.000,E,,,010124,,,A";
    constexpr string_view next = "GLRMC,000000.01,A,0100.0,S,00000.0,W,,,010124,,,D";
    sentence(gnss, 100, first);
    CHECK(!gnss.latest(99, fix));
    CHECK(gnss.latest(100, fix));
    CHECK(fix.unix_ms == 1704067200000 && fix.lat_e7 == 0 && fix.lon_e7 == 10000000);
    sentence(gnss, 101, next);
    sentence(gnss, 1500, first); // Older measurement.
    sentence(gnss, 2500, "GPRMC,000000.010,A,0200.0,N,00100.0,E,,,010124,,,A");
    CHECK(gnss.latest(2601, fix));
    CHECK(fix.unix_ms == 1704067200010 && fix.lat_e7 == -10000000 && fix.lon_e7 == 0);
    CHECK(!gnss.latest(2602, fix));
    sentence(gnss, 5000, next);
    CHECK(!gnss.latest(5000, fix));

    sentence(gnss, 6000, "GARMC,235959.9999,A,9000.0000,S,18000.0000,W,,,311299,,,A");
    CHECK(gnss.latest(6000, fix));
    CHECK(fix.unix_ms == 4102444799999 && fix.lat_e7 == -900000000 && fix.lon_e7 == -1800000000);
}

void loss() {
    Gnss gnss;
    Fix fix{};
    constexpr string_view active = "GNRMC,123456,A,5000.0,N,01000.0,E,,,010125,,,A";
    sentence(gnss, 0, active);
    bytes(gnss, 1, "$GNRMC,,V,,,,,,,,,,N*00\r\n"); // Corrupt void.
    sentence(gnss, 2, "GNGGA,,V,,,,,,,,,,N");
    CHECK(gnss.latest(2, fix));
    sentence(gnss, 3, "GNRMC,,V,,,,,,,,,");
    CHECK(!gnss.latest(3, fix));
    sentence(gnss, 4, active);
    CHECK(!gnss.latest(4, fix));
    sentence(gnss, 5, "GPRMC,123457,A,5000.0,N,01000.0,E,,,010125,,");
    CHECK(gnss.latest(5, fix));
    sentence(gnss, 6, "GPRMC,123458,A,5000.0,N,01000.0,E,,,010125,,,N");
    CHECK(!gnss.latest(6, fix));
}

void malformed() {
    constexpr string_view invalid[] = {
        "GNGGA,120000,A,5000.0,N,01000.0,E,,,010124",
        "G1RMC,120000,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,120000,AA,5000.0,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,01000.0,E",
        "GNRMC,,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,240000,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,006000,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,000060,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,12345,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,123456.,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,123456.001x,A,5000.0,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,311223",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,290225",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,310424",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,011324",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,000124",
        "GNRMC,120000,A,5000.0,N,01000.0,E,,,0101240",
        "GNRMC,120000,A,0000.0,N,00000.0,W,,,010124",
        "GNRMC,120000,A,9000.00000001,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,18001.0,E,,,010124",
        "GNRMC,120000,A,5060.0,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,01060.0,E,,,010124",
        "GNRMC,120000,A,5000.0,E,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,01000.0,,,010124",
        "GNRMC,120000,A,5000.0,N,01000.0,WW,,,010124",
        "GNRMC,120000,A,500.0,N,01000.0,E,,,010124",
        "GNRMC,120000,A,5000.0,N,-1000.0,E,,,010124",
        "GNRMC,120000,A,5000.0x,N,01000.0,E,,,010124",
    };
    for (auto payload : invalid) {
        Gnss gnss;
        Fix fix{};
        sentence(gnss, 0, payload);
        if (gnss.latest(0, fix)) {
            std::fprintf(stderr, "Accepted invalid sentence: %s\n", payload.data());
            std::exit(EXIT_FAILURE);
        }
    }
}

} // namespace

int main() {
    stream();
    freshness();
    loss();
    malformed();
    std::puts("GNSS tests passed");
}
