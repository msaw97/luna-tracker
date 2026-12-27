#pragma once

#include "link.hpp"

namespace luna {
struct UpdateStream {
    // Fill exactly size bytes within the maintenance deadline or return false.
    virtual bool read(void* buffer, size_t size) = 0;
};
enum class UpdateResult { Probe, Rejected, Selected };
UpdateResult receive_update(UpdateStream& stream, Role role, uint32_t current, const uint8_t (&owner)[65]);
}  // namespace luna
