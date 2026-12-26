#pragma once

#include <stdint.h>

namespace luna {

struct Fix {
    int32_t lat_e7;
    int32_t lon_e7;
    uint64_t unix_ms;
};

class Gnss {
public:
    // Feed raw UART bytes; use the same monotonic millisecond clock for both calls.
    void feed(char c, uint64_t now_ms);
    // Leaves out untouched on loss of fix or more than 2500 ms after reception.
    bool latest(uint64_t now_ms, Fix &out) const;

private:
    void finish(uint64_t now_ms);

    Fix fix_{};
    uint64_t received_ms_ = 0;
    bool active_ = false;
    uint8_t used_ = 0;
    char line_[96]{};
};

} // namespace luna
