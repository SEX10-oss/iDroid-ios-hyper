// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of memorystatus_available_bytes (kernel/memlimit.h): XNU caps a process
// with no explicit Jetsam memory limit at INT_MAX rounded down to a MiB. A
// larger budget reads as negative through libsystem's int-sized
// os_proc_available_memory(), which HelloTalk saw as -1 (#1754).
//   scripts/test-host.sh
#include <cstdint>
#include <cstdio>
#include <cstdlib>

#include "../../kernel/memlimit.h"

using idroid::mig::memorystatus_available_bytes;

static void check(bool ok, const char* what) {
  if (ok) return;
  std::fprintf(stderr, "memlimittest: %s\n", what);
  std::exit(1);
}

int main() {
  constexpr uint64_t kCap = 0x7ff00000ull;
  check(memorystatus_available_bytes(0, 80, false, 0) == kCap, "no limit is XNU's INT_MAX cap");
  check(memorystatus_available_bytes(0, 80, false, 0) <= 0x7fffffffull, "fits a signed int");
  check(memorystatus_available_bytes(256ull << 20, 80, false, 0) == kCap - (256ull << 20),
        "the footprint is subtracted");
  check(memorystatus_available_bytes(kCap, 80, false, 0) == 0, "a full footprint leaves nothing");
  check(memorystatus_available_bytes(kCap + 1, 80, false, 0) == 0, "an over-limit footprint does not wrap");
  check(memorystatus_available_bytes(0, 24, true, 64ull << 20) == (64ull << 20),
        "host memory caps the budget under pressure");
  check(memorystatus_available_bytes(0, 25, true, 64ull << 20) == kCap,
        "host memory does not cap it without pressure");
  check(memorystatus_available_bytes(0, 24, false, 0) == kCap,
        "no cap when host memory is unknown");
  std::puts("memlimittest: done");
}
