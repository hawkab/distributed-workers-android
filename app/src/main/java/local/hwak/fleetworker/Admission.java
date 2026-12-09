package local.hwak.fleetworker;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.health.SystemHealthManager;
import java.io.BufferedReader;
import java.io.FileReader;
import org.json.JSONObject;

final class Admission {
    private static final long BYTES_PER_JOB = 64L << 20;
    static final long TV_LANE_BYTES = 32L << 20;
    private long priorTotal = -1, priorIdle;
    private long priorTime, priorAppCpu;
    private boolean procReadable = true, headroomSupported = true;
    private int previous = 1;

    static int capacity(int cores, long heapFree, long heapMax, long systemFree, boolean lowMemory,
                        boolean plugged, boolean foreground, boolean tv, int thermal,
                        Double cpu, Double headroom, double appCores, int active, int previous) {
        long reserve = heapMax / 4;
        if (lowMemory || heapFree <= reserve || systemFree <= 0 || thermal >= 2) return 0;
        long room = Math.min(heapFree - reserve, systemFree);
        long laneBytes = tv ? TV_LANE_BYTES : BYTES_PER_JOB;
        long memory = Math.min((heapMax - reserve) / laneBytes, active + room / laneBytes);
        if (memory < 1) return 0;
        if (tv) {
            // Reserve CPU capacity for the system and decoder even when no session is playing.
            int maximum = plugged && !foreground && thermal == 0 && cores >= 3 ? 2 : 1;
            if (cpu != null || headroom != null) {
                double idleCores = cores * (cpu != null ? 1 - cpu : headroom);
                maximum = Math.min(maximum, Math.max(0, active + (int)Math.floor(idleCores)));
            }
            return (int)Math.min(memory, Math.min(maximum, previous + 1));
        }
        int maximum = plugged && !foreground && thermal == 0 ? Math.max(1, cores / 2) : 1;
        double share = plugged ? .35 : .15;
        if (cpu != null) {
            maximum = Math.min(maximum, byLoad(cores, active, share, cpu));
        } else if (headroom != null) {
            // The performance hint is available capacity, not system-wide CPU utilisation.
            int affordable = (int)Math.floor(cores * headroom * share);
            maximum = Math.min(maximum, Math.max(headroom > 0 ? 1 : 0, affordable));
        } else {
            // System-wide utilisation is unavailable to many Android apps. Admit a
            // second low-priority lane only on idle, plugged-in handhelds.
            maximum = Math.min(maximum, appCores >= share * cores ? 1 : 2);
        }
        return Math.max(0, (int)Math.min(memory, Math.min(maximum, previous + 1)));
    }
    private static int byLoad(int cores, int active, double share, double cpu) {
        int n = active + (int)Math.floor((share - cpu) * cores);
        return active == 0 && cpu < share ? Math.max(1, n) : n;
    }
    JSONObject sample(Context c, int active, TvPlaybackMonitor playback) throws Exception {
        ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
        c.getSystemService(ActivityManager.class).getMemoryInfo(m);
        PowerManager power = c.getSystemService(PowerManager.class);
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        boolean plugged = b != null && (!b.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)
                || b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0);
        boolean tv = playback != null;
        int thermal = Build.VERSION.SDK_INT >= 29 ? power.getCurrentThermalStatus() : 0;
        Runtime r = Runtime.getRuntime();
        long free = r.maxMemory() - (r.totalMemory() - r.freeMemory());
        Double cpu = cpu();
        boolean foreground = power.isPowerSaveMode() || (tv ? playback.restricted() : power.isInteractive());
        Double headroom = plugged && !foreground && thermal == 0 && cpu == null ? headroom(c) : null;
        long now = SystemClock.elapsedRealtime(), used = android.os.Process.getElapsedCpuTime();
        double appCores = priorTime > 0 && now > priorTime ? (double)(used - priorAppCpu)/(now - priorTime) : 0;
        priorTime = now;
        priorAppCpu = used;
        previous = capacity(r.availableProcessors(), free, r.maxMemory(), m.availMem - m.threshold,
                m.lowMemory, plugged, foreground, tv, thermal, cpu, headroom, appCores, active, previous);
        return new JSONObject().put("max_concurrent_jobs", previous)
                .put("mode", tv ? "television" : plugged ? "mobile_charging" : "mobile_battery")
                .put("cpu_utilization", cpu == null ? JSONObject.NULL : cpu)
                .put("memory_reserve_bytes", r.maxMemory()/4);
    }
    private Double headroom(Context c) {
        if (Build.VERSION.SDK_INT < 36 || !headroomSupported) return null;
        try {
            SystemHealthManager health = c.getSystemService(SystemHealthManager.class);
            if (health == null) { headroomSupported = false; return null; }
            float value = health.getCpuHeadroom(null);
            return value >= 0 && value <= 100 ? value / 100.0 : null;
        } catch (UnsupportedOperationException | SecurityException unsupported) {
            headroomSupported = false;
        } catch (IllegalStateException temporarilyUnavailable) { }
        return null;
    }
    private Double cpu() {
        if (!procReadable) return null;
        try (BufferedReader in = new BufferedReader(new FileReader("/proc/stat"))) {
            String line = in.readLine();
            if (line == null || !line.startsWith("cpu ")) return null;
            String[] words = line.trim().split("\\s+");
            long total = 0, idle = 0;
            for (int i = 1; i < Math.min(words.length, 9); i++) {
                long v = Long.parseLong(words[i]);
                total += v;
                if (i == 4 || i == 5) idle += v;
            }
            Double load = priorTotal >= 0 && total > priorTotal
                    ? Math.max(0, Math.min(1, 1.0 - (double)(idle-priorIdle)/(total-priorTotal))) : null;
            priorTotal = total;
            priorIdle = idle;
            return load;
        } catch (java.io.FileNotFoundException | SecurityException unavailable) {
            procReadable = false;
        } catch (java.io.IOException | NumberFormatException unavailable) { }
        return null;
    }
}
