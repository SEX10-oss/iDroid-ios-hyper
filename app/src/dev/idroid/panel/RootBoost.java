// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.util.concurrent.TimeUnit;

/**
 * Optional Magisk root performance boost: unlocks SurfaceFlinger 120/90 Hz mode,
 * sets zRAM page-cluster=0, raises Adreno devfreq floor, and boosts I/O priority.
 */
final class RootBoost {
    private static final String TAG = "iDroid";
    static final String PREF = "root_boost";

    private RootBoost() { }

    static boolean isEnabled(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREF, false);
    }

    static void setEnabled(Context c, boolean enabled) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(PREF, enabled).apply();
        if (enabled) applyAsync(c);
    }

    static void applyAsync(Context c) {
        if (!isEnabled(c)) return;
        final Gpu.RefreshMode mode = Gpu.RefreshMode.current(c);
        final String pkg = c.getPackageName();
        Thread t = new Thread(() -> apply(mode, pkg), "ismooth-root-boost");
        t.setDaemon(true);
        t.start();
    }

    private static void apply(Gpu.RefreshMode mode, String pkg) {
        String sfCmd = "";
        if (mode == Gpu.RefreshMode.HZ120) {
            sfCmd = "service call SurfaceFlinger 1035 i32 1 >/dev/null 2>&1; ";
        } else if (mode == Gpu.RefreshMode.HZ90) {
            sfCmd = "service call SurfaceFlinger 1035 i32 2 >/dev/null 2>&1; ";
        }
        String script = sfCmd
                + "sysctl -w vm.page-cluster=0 vm.swappiness=60 vm.vfs_cache_pressure=50 >/dev/null 2>&1; "
                + "if [ -w /sys/class/kgsl/kgsl-3d0/devfreq/min_freq ] && grep -q 490000000 /sys/class/kgsl/kgsl-3d0/devfreq/available_frequencies 2>/dev/null; then "
                + "echo 490000000 > /sys/class/kgsl/kgsl-3d0/devfreq/min_freq 2>/dev/null; fi; "
                + "echo 1209600 > /sys/devices/system/cpu/cpu4/cpufreq/scaling_min_freq 2>/dev/null; "
                + "echo 1344000 > /sys/devices/system/cpu/cpu7/cpufreq/scaling_min_freq 2>/dev/null; "
                + "for p in $(pgrep -f " + pkg + "); do ionice -c 2 -n 0 -p \"$p\" 2>/dev/null; done";
        try {
            Process p = new ProcessBuilder("su", "-c", script)
                    .redirectErrorStream(true)
                    .start();
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                Log.w(TAG, "root boost timed out");
            } else if (p.exitValue() == 0) {
                Log.i(TAG, "root boost applied");
            }
        } catch (Throwable e) {
            Log.w(TAG, "root boost unavailable", e);
        }
    }
}
