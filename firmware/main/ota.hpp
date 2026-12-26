#pragma once

namespace luna {
enum class BootImage { Unknown, Stable, Trial };

// Inspect the on-device table before opening llstate. Only a trial may change otadata.
BootImage boot_image();
bool finish_startup(BootImage image, bool healthy);
}  // namespace luna
