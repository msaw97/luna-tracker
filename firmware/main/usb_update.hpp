#pragma once

#include "transfer.hpp"

namespace luna {
// Exclusive use of USB Serial/JTAG after physical approval. Writes include LF.
struct UpdatePort {
    virtual uint64_t now() = 0;
    virtual bool write(std::string_view bytes) = 0;
    virtual bool wait_tx_done(uint32_t timeout_ms) = 0;
    virtual int read(void* buffer, size_t capacity, uint32_t timeout_ms) = 0;
};

struct UsbUpdateResult {
    UpdateResult result;
    bool status_sent; // TX drained, not proof the phone processed the status.
};

// One attempt. Restart after the final response, including on failure: never
// return unread upload bytes to the station command parser.
UsbUpdateResult usb_update(UpdatePort& port, std::string_view nonce, Role role, uint32_t current,
                           const uint8_t (&owner)[65]);
}  // namespace luna
