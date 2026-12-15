// SPDX-License-Identifier: GPL-3.0-or-later

// The per-process memory budget TASK_VM_INFO and os_proc_available_memory report.
#pragma once
#include <cstdint>

namespace idroid::mig {

// XNU's memorystatus_available_memory_internal: a process with no explicit
// Jetsam limit gets INT_MAX rounded down to a MiB, not a share of the device's
// RAM. libsystem keeps os_proc_available_memory() in a signed int, so a budget
// above INT_MAX reads as a negative value, and then as -1, which callers such
// as HelloTalk take for a failed inquiry (#1754).
inline uint64_t memorystatus_available_bytes(uint64_t phys_footprint, int32_t level,
                                             bool host_available_known,
                                             uint64_t host_available) {
  constexpr uint64_t kNoLimit = 0x7fffffffull & ~((uint64_t{1} << 20) - 1);
  uint64_t remaining = kNoLimit > phys_footprint ? kNoLimit - phys_footprint : 0;
  if (level < 25 && host_available_known && host_available < remaining) remaining = host_available;
  return remaining;
}

}  // namespace idroid::mig
