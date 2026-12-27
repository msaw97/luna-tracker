#pragma once
#include "link.hpp"

namespace luna {
// Single task, no tracking while active. Restart even on timeout to tear down Wi-Fi.
[[noreturn]] void wireless_update(Role role, const char* password);
}  // namespace luna
