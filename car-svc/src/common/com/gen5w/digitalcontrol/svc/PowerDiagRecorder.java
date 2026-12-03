package com.gen5w.digitalcontrol.svc;

import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Persistent root-level power, Binder, network, wakelock, and logcat flight recorder for Gen5W.
 *
 * Designed specifically to diagnose head-unit sleep / 12V drain behavior with ZERO wake side effects:
 *  - Continuous flight recorder in /data/nemesis/digital-control/power-flight-recorder.log (rotates 1 MB x 3).
 *  - Passive sysfs/procfs sampling (wake_lock, wlan0 rx/tx bytes, uptime vs elapsedRealtime) with zero process forks.
 *  - Non-volatile milestone system snapshots (logcat main/system/events, dumpsys power/wifi/alarm, getprop,
 *    open TCP/UDP sockets mapped to process names, dmesg) saved to /data/nemesis/digital-control/diag-snapshots/
 *    at Climate ON, Climate OFF, +2m/+6m/+15m/+30m post-Ign-Off if still awake, and pre-shutdown.
 *  - Automatic export to any inserted FAT32/exFAT USB stick (/DigitalControlLogs/) + manual USB & BT export.
 */
final class PowerDiagRecorder {
    private static final long FLIGHT_LOG_MAX_BYTES = 1024L * 1024L; // 1 MB x 3 files = 3 MB history
    private static final int MAX_SNAPSHOT_DIRS = 14;
    private static final long HEARTBEAT_LOG_INTERVAL_MS = 30_000L;
    private static final long USB_CHECK_INTERVAL_MS = 6_000L;

    private static final long[] AWAKE_MILESTONE_MS = new long[] {
            2L * 60_000L,
            6L * 60_000L,
            15L * 60_000L,
            30L * 60_000L,
            55L * 60_000L
    };
    private static final String[] AWAKE_MILESTONE_NAMES = new String[] {
            "still_awake_02m",
            "still_awake_06m",
            "still_awake_15m",
            "still_awake_30m",
            "still_awake_55m"
    };

    private static final Object FILE_LOCK = new Object();
    private static volatile File baseDataDir;
    private static volatile File flightLogFile;
    private static volatile File snapshotsRootDir;
    private static volatile File aidlCatalogFile;

    private static final ExecutorService snapExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "digctl-diag-snap");
            t.setDaemon(true);
            return t;
        }
    });

    // State-change & milestone tracking
    private static String lastStateSignature = "";
    private static long lastHeartbeatElapsedMs = 0L;
    private static long lastWlanRxBytes = -1L;
    private static long lastWlanTxBytes = -1L;

    private static volatile long ignOffWatchStartElapsedMs = 0L;
    private static volatile String ignOffWatchReason = "";
    private static int completedMilestoneMask = 0;
    private static boolean capturedShutdownThisCycle = false;

    // USB auto-dump tracking (dumps once per newly inserted USB mount session)
    private static long lastUsbScanElapsedMs = 0L;
    private static final Set<String> dumpedUsbMounts = new LinkedHashSet<String>();

    static final class ExportResult {
        final boolean ok;
        final String message;
        final String path;

        ExportResult(boolean ok, String message, String path) {
            this.ok = ok;
            this.message = message == null ? "" : message;
            this.path = path == null ? "" : path;
        }
    }

    private PowerDiagRecorder() {}

    static void init(File dataDir) {
        if (dataDir == null) return;
        baseDataDir = dataDir;
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }
        flightLogFile = new File(dataDir, "power-flight-recorder.log");
        snapshotsRootDir = new File(dataDir, "diag-snapshots");
        if (!snapshotsRootDir.exists()) {
            snapshotsRootDir.mkdirs();
        }
        aidlCatalogFile = new File(dataDir, "aidl-interface-catalog.txt");

        long up = SystemClock.uptimeMillis();
        long el = SystemClock.elapsedRealtime();
        record("BOOT-INIT", "PowerDiagRecorder v1.1.4 initialized | uptimeMs=" + up
                + " elapsedMs=" + el + " deepSleepSoFarMs=" + (el - up));

        // Only skip immediate boot-time USB auto-export during the first 75s of cold boot on an installer stick
        // so NEMESIS can finish installing cleanly, while still auto-exporting whenever the user plugs in ANY USB stick
        // (including their NEMESIS stick!) after testing.
        if (el < 75_000L) {
            for (File usb : findMountedUsbDirs()) {
                if (new File(usb, "NEMESIS.data").isFile() && !new File(usb, "DigitalControlLogs").isDirectory()) {
                    dumpedUsbMounts.add(usb.getAbsolutePath());
                }
            }
        }
    }

    static void purgeAll() {
        synchronized (FILE_LOCK) {
            if (flightLogFile != null) {
                for (String sfx : new String[] { "", ".1", ".2" }) {
                    File f = new File(flightLogFile.getAbsolutePath() + sfx);
                    if (f.exists()) f.delete();
                }
            }
            if (snapshotsRootDir != null && snapshotsRootDir.exists()) {
                deleteRecursive(snapshotsRootDir);
                snapshotsRootDir.mkdirs();
            }
            if (aidlCatalogFile != null && aidlCatalogFile.exists()) {
                aidlCatalogFile.delete();
            }
        }
    }

    static void record(String category, String detail) {
        appendFlightLine("[" + category + "] " + (detail == null ? "" : detail), false);
    }

    static void recordSyncFlush(String category, String detail) {
        appendFlightLine("[" + category + "] " + (detail == null ? "" : detail), true);
    }

    /**
     * Starts or resets the post-remote-climate / post-IGN-off sleep watch window so we capture
     * snapshots at +2m, +6m, +15m, +30m, and +55m if the head unit remains powered on.
     */
    static void armSleepWatchWindow(String reason) {
        ignOffWatchStartElapsedMs = SystemClock.elapsedRealtime();
        ignOffWatchReason = reason == null ? "ign_off" : reason;
        completedMilestoneMask = 0;
        capturedShutdownThisCycle = false;
        record("SLEEP-WATCH-ARMED", "reason=" + ignOffWatchReason
                + " | Will capture full system snapshots at +2m/+6m/+15m/+30m/+55m if head unit stays awake");
    }

    static void disarmSleepWatchWindow(String reason) {
        if (ignOffWatchStartElapsedMs > 0L) {
            long durSec = (SystemClock.elapsedRealtime() - ignOffWatchStartElapsedMs) / 1000L;
            record("SLEEP-WATCH-DISARMED", "reason=" + reason + " after " + durSec + "s");
            ignOffWatchStartElapsedMs = 0L;
            completedMilestoneMask = 0;
        }
    }

    /**
     * Called once per poll cycle from ControlDaemon with zero child-process spawns during normal operation.
     * Logs immediate state transitions, 30s heartbeats, sleep-watch milestones, and USB stick auto-exports.
     */
    static void onPollTick(
            Map<String, String> snapValues,
            String bridgeInternalSummary,
            long nextPollWaitMs,
            PmHelper pmHelper,
            boolean screenAwake) {
        long nowElapsed = SystemClock.elapsedRealtime();
        long nowUptime = SystemClock.uptimeMillis();
        long deepSleepMs = Math.max(0L, nowElapsed - nowUptime);

        String accSt = val(snapValues, "power.acc_status");
        String ign = val(snapValues, "power.ign");
        String rdy = val(snapValues, "hv.ready");
        String util = val(snapValues, "hv.utility_mode");
        String ig3 = val(snapValues, "hv.ig3");
        String climOn = val(snapValues, "climate.on");
        String hscanAc = val(snapValues, "hscan.ac_raw");
        String chg = val(snapValues, "charging");
        String aux12v = val(snapValues, "battery12v.soc");
        String hvSoc = val(snapValues, "hv.soc");

        String wlanState = readSingleLineFile("/sys/class/net/wlan0/operstate", "down");
        long rxBytes = readLongFile("/sys/class/net/wlan0/statistics/rx_bytes", -1L);
        long txBytes = readLongFile("/sys/class/net/wlan0/statistics/tx_bytes", -1L);
        long dRx = (lastWlanRxBytes >= 0L && rxBytes >= lastWlanRxBytes) ? (rxBytes - lastWlanRxBytes) : 0L;
        long dTx = (lastWlanTxBytes >= 0L && txBytes >= lastWlanTxBytes) ? (txBytes - lastWlanTxBytes) : 0L;
        lastWlanRxBytes = rxBytes;
        lastWlanTxBytes = txBytes;

        String wakeLocks = readSingleLineFile("/sys/power/wake_lock", "").trim();
        if (wakeLocks.length() > 260) {
            wakeLocks = wakeLocks.substring(0, 260) + "...";
        }

        String stateSig = "acc=" + accSt + "|ign=" + ign + "|rdy=" + rdy + "|util=" + util
                + "|ig3=" + ig3 + "|clim=" + climOn + "|hscanAc=" + hscanAc
                + "|chg=" + chg + "|wlan=" + wlanState + "|wl=" + wakeLocks
                + "|br=(" + bridgeInternalSummary + ")";

        boolean changed = !stateSig.equals(lastStateSignature);
        boolean heartbeatDue = (lastHeartbeatElapsedMs == 0L)
                || ((nowElapsed - lastHeartbeatElapsedMs) >= HEARTBEAT_LOG_INTERVAL_MS);

        if (changed || heartbeatDue) {
            String prevSig = lastStateSignature;
            lastStateSignature = stateSig;
            lastHeartbeatElapsedMs = nowElapsed;
            String tag = changed ? "STATE-CHG" : "HEARTBEAT";
            record(tag, stateSig
                    + "|12v=" + aux12v + "%|hv=" + hvSoc + "%"
                    + "|wlanDeltaRx=" + dRx + "B|wlanDeltaTx=" + dTx + "B"
                    + "|pollWaitMs=" + nextPollWaitMs
                    + "|upMs=" + nowUptime + "|elMs=" + nowElapsed + "|sleepMs=" + deepSleepMs);

            // Arm/disarm sleep watch automatically when IGN/ACCON transitions to off
            boolean vehicleAwakeByDriver = "1".equals(ign) || "2".equals(util) || "0".equals(accSt);
            if (vehicleAwakeByDriver) {
                if (ignOffWatchStartElapsedMs > 0L && ("1".equals(ign) || "0".equals(accSt))) {
                    disarmSleepWatchWindow("driver_ign_or_accon");
                }
                capturedShutdownThisCycle = false;
            } else if (ignOffWatchStartElapsedMs == 0L && !"7".equals(accSt) && !"255".equals(accSt)) {
                armSleepWatchWindow("acc_left_accon(acc=" + accSt + ")");
            }

            // Capture immediate pre-shutdown snapshot if MICOM enters PRESYSTEMOFF(7) or OFF(255)
            if (("7".equals(accSt) || "255".equals(accSt)) && !capturedShutdownThisCycle) {
                capturedShutdownThisCycle = true;
                recordSyncFlush("SHUTDOWN-DETECTED", "MICOM AccStatus=" + accSt + " prev=(" + prevSig + ")");
                captureMilestoneSnapshotAsync("entering_shutdown_acc" + accSt, bridgeInternalSummary);
            }
        }

        // Check post-Climate-Off / post-IGN-Off awake milestones (+2m, +6m, +15m, +30m, +55m)
        if (ignOffWatchStartElapsedMs > 0L && !"1".equals(ign) && !"0".equals(accSt)) {
            long awakeDurMs = nowElapsed - ignOffWatchStartElapsedMs;
            for (int i = 0; i < AWAKE_MILESTONE_MS.length; i++) {
                int bit = 1 << i;
                if ((completedMilestoneMask & bit) == 0 && awakeDurMs >= AWAKE_MILESTONE_MS[i]) {
                    completedMilestoneMask |= bit;
                    String mName = AWAKE_MILESTONE_NAMES[i];
                    record("SLEEP-WATCH-MILESTONE", mName + " reached (" + (awakeDurMs / 1000L)
                            + "s since " + ignOffWatchReason + ") — capturing full system snapshot!");
                    captureMilestoneSnapshotAsync(mName, bridgeInternalSummary);
                }
            }
        }

        // Check for newly inserted USB stick every 6s so user can simply plug in a USB drive to grab all logs!
        if ((nowElapsed - lastUsbScanElapsedMs) >= USB_CHECK_INTERVAL_MS) {
            lastUsbScanElapsedMs = nowElapsed;
            checkUsbAutoExport(bridgeInternalSummary, pmHelper, screenAwake);
        }
    }

    static void captureMilestoneSnapshotAsync(final String label, final String bridgeSummary) {
        snapExecutor.execute(new Runnable() {
            @Override
            public void run() {
                captureSystemSnapshotSync(label, bridgeSummary);
            }
        });
    }

    static void captureAidlCatalogOnce(ClassLoader hscanLoader) {
        final File out = aidlCatalogFile;
        if (out == null || out.isFile()) return;
        String[] ifaces = new String[] {
                "com.hkmc.power.IMicomPowerService",
                "com.hkmc.micom.ISystemService",
                "com.hkmc.tmu.ITMUService",
                "com.hkmc.hev.IHEVService",
                "com.hkmc.bcm.IBCMService",
                "com.hkmc.datc.IDATCService",
                "com.hkmc.cluster.IClusterService",
                "com.hkmc.vr.IVRService",
                "com.hkmc.telematics.hscan.tm_interface.ITM_HSCANService"
        };
        StringBuilder sb = new StringBuilder(8192);
        sb.append("=== Gen5W Firmware AIDL Interface Method Catalog ===\n");
        sb.append("Captured at: ").append(formatNow()).append("\n\n");
        ClassLoader baseCl = PowerDiagRecorder.class.getClassLoader();
        for (String iface : ifaces) {
            sb.append("------------------------------------------------------------\n");
            sb.append("Interface: ").append(iface).append("\n");
            try {
                ClassLoader cl = (iface.contains("hscan") && hscanLoader != null) ? hscanLoader : baseCl;
                Class<?> cls = Class.forName(iface, false, cl);
                Method[] methods = cls.getDeclaredMethods();
                Arrays.sort(methods, new Comparator<Method>() {
                    @Override
                    public int compare(Method a, Method b) {
                        return a.getName().compareTo(b.getName());
                    }
                });
                for (Method m : methods) {
                    sb.append("  ").append(m.getReturnType().getSimpleName())
                            .append(' ').append(m.getName()).append('(');
                    Class<?>[] pts = m.getParameterTypes();
                    for (int i = 0; i < pts.length; i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(pts[i].getSimpleName());
                    }
                    sb.append(")\n");
                }
            } catch (Throwable t) {
                sb.append("  [unavailable: ").append(t).append("]\n");
            }
            sb.append('\n');
        }
        writeUtf8File(out, sb.toString(), false);
    }

    private static synchronized File captureSystemSnapshotSync(String label, String bridgeSummary) {
        if (snapshotsRootDir == null) return null;
        try {
            if (!snapshotsRootDir.exists()) snapshotsRootDir.mkdirs();
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            String safeLabel = (label == null ? "snap" : label).replaceAll("[^a-zA-Z0-9_\\-]", "_");
            File dir = new File(snapshotsRootDir, stamp + "_" + safeLabel);
            dir.mkdirs();

            long up = SystemClock.uptimeMillis();
            long el = SystemClock.elapsedRealtime();
            StringBuilder meta = new StringBuilder(4096);
            meta.append("Snapshot Label : ").append(safeLabel).append('\n');
            meta.append("Wall Clock     : ").append(formatNow()).append('\n');
            meta.append("elapsedRealtime: ").append(el).append(" ms (").append(el / 1000L).append(" s)\n");
            meta.append("uptimeMillis   : ").append(up).append(" ms (").append(up / 1000L).append(" s)\n");
            meta.append("deepSleepTotal : ").append(Math.max(0L, el - up)).append(" ms\n");
            meta.append("Bridge Summary : ").append(bridgeSummary == null ? "" : bridgeSummary).append('\n');
            meta.append("wlan0 operstate: ").append(readSingleLineFile("/sys/class/net/wlan0/operstate", "down")).append('\n');
            meta.append("wlan0 rx_bytes : ").append(readLongFile("/sys/class/net/wlan0/statistics/rx_bytes", -1L)).append('\n');
            meta.append("wlan0 tx_bytes : ").append(readLongFile("/sys/class/net/wlan0/statistics/tx_bytes", -1L)).append('\n');
            meta.append("\n--- /sys/power/wake_lock ---\n");
            meta.append(readBoundedFileText(new File("/sys/power/wake_lock"), 16384)).append('\n');
            meta.append("\n--- /sys/power/wake_unlock ---\n");
            meta.append(readBoundedFileText(new File("/sys/power/wake_unlock"), 16384)).append('\n');
            meta.append("\n--- Open Internet Sockets (/proc/net/tcp*, udp* -> PID/Process) ---\n");
            meta.append(buildOpenNetworkSocketsReport());
            writeUtf8File(new File(dir, "01-overview-and-sockets.txt"), meta.toString(), true);

            // Capture Android logcat (main + system + events + radio)
            captureCommandToFile(
                    new String[] { "/system/bin/logcat", "-b", "main", "-b", "system", "-b", "events", "-v", "threadtime", "-d" },
                    new File(dir, "02-logcat-main-system-events.log"),
                    1536 * 1024,
                    6000L);

            // Capture dumpsys power, wifi, alarm, connectivity
            StringBuilder sysDump = new StringBuilder();
            sysDump.append("================ DUMPSYS POWER ================\n");
            sysDump.append(captureCommandToString(new String[] { "/system/bin/dumpsys", "power" }, 196 * 1024, 4000L));
            sysDump.append("\n\n================ DUMPSYS WIFI ================\n");
            sysDump.append(captureCommandToString(new String[] { "/system/bin/dumpsys", "wifi" }, 196 * 1024, 4000L));
            sysDump.append("\n\n================ DUMPSYS ALARM ================\n");
            sysDump.append(captureCommandToString(new String[] { "/system/bin/dumpsys", "alarm" }, 196 * 1024, 4000L));
            writeUtf8File(new File(dir, "03-dumpsys-power-wifi-alarm.txt"), sysDump.toString(), false);

            // Capture system properties, running processes, and kernel wakelocks
            StringBuilder propsAndPs = new StringBuilder();
            propsAndPs.append("================ GETPROP ================\n");
            propsAndPs.append(captureCommandToString(new String[] { "/system/bin/getprop" }, 128 * 1024, 3500L));
            propsAndPs.append("\n\n================ PS ================\n");
            propsAndPs.append(captureCommandToString(new String[] { "/system/bin/ps" }, 128 * 1024, 3500L));
            File procWl = new File("/proc/wakelocks");
            if (procWl.canRead()) {
                propsAndPs.append("\n\n================ /proc/wakelocks ================\n");
                propsAndPs.append(readBoundedFileText(procWl, 128 * 1024));
            }
            writeUtf8File(new File(dir, "04-getprop-ps-wakelocks.txt"), propsAndPs.toString(), false);

            // Capture kernel dmesg tail
            captureCommandToFile(
                    new String[] { "/system/bin/dmesg" },
                    new File(dir, "05-dmesg.log"),
                    512 * 1024,
                    4000L);

            pruneOldSnapshots();
            record("SNAPSHOT-SAVED", safeLabel + " -> " + dir.getName());
            return dir;
        } catch (Throwable t) {
            record("SNAPSHOT-ERR", label + ": " + t);
            return null;
        }
    }

    private static void pruneOldSnapshots() {
        if (snapshotsRootDir == null) return;
        File[] dirs = snapshotsRootDir.listFiles();
        if (dirs == null || dirs.length <= MAX_SNAPSHOT_DIRS) return;
        Arrays.sort(dirs, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (int i = 0; i < dirs.length - MAX_SNAPSHOT_DIRS; i++) {
            deleteRecursive(dirs[i]);
        }
    }

    private static void checkUsbAutoExport(String bridgeSummary, PmHelper pmHelper, boolean screenAwake) {
        List<File> currentMounts = findMountedUsbDirs();
        Set<String> activePaths = new LinkedHashSet<String>();
        for (File m : currentMounts) {
            activePaths.add(m.getAbsolutePath());
        }
        // Forget mounts that were unplugged so re-inserting the USB stick triggers a fresh auto-export!
        dumpedUsbMounts.retainAll(activePaths);

        for (File usb : currentMounts) {
            String path = usb.getAbsolutePath();
            if (!dumpedUsbMounts.contains(path)) {
                dumpedUsbMounts.add(path);
                final File targetUsb = usb;
                final String bSum = bridgeSummary;
                final PmHelper pm = pmHelper;
                final boolean awake = screenAwake;
                snapExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        ExportResult res = exportBundleToDirectorySync(targetUsb, "usb_auto_insert", bSum);
                        if (res.ok && pm != null && awake) {
                            pm.showToast("Digital Control+: Saved diagnostic logs to USB (" + res.path + ")");
                        }
                    }
                });
            }
        }
    }

    static ExportResult exportDiagnosticsNow(String bridgeSummary) {
        List<File> usbDirs = findMountedUsbDirs();
        if (!usbDirs.isEmpty()) {
            return exportBundleToDirectorySync(usbDirs.get(0), "manual_usb_export", bridgeSummary);
        }
        // Fallback if no USB stick is inserted: still save a fresh snapshot & export folder in /sdcard/DigitalControlLogs if writable
        File sdcard = new File("/sdcard");
        if (sdcard.isDirectory() && sdcard.canWrite()) {
            ExportResult sdRes = exportBundleToDirectorySync(sdcard, "manual_sdcard_export", bridgeSummary);
            if (sdRes.ok) {
                return new ExportResult(true,
                        "No USB stick detected — saved to internal /sdcard/DigitalControlLogs (plug in a FAT32 USB stick to auto-copy to USB!)",
                        sdRes.path);
            }
        }
        File snap = captureSystemSnapshotSync("manual_internal_snapshot", bridgeSummary);
        return new ExportResult(false,
                "No USB stick detected (saved snapshot internally at "
                        + (snap != null ? snap.getName() : "/data/nemesis/digital-control")
                        + " — plug in any FAT32 USB stick or use Phone 'Save Car Logs')",
                snap != null ? snap.getAbsolutePath() : "");
    }

    private static synchronized ExportResult exportBundleToDirectorySync(
            File mountRoot,
            String triggerLabel,
            String bridgeSummary) {
        try {
            captureSystemSnapshotSync(triggerLabel, bridgeSummary);

            File logsRoot = new File(mountRoot, "DigitalControlLogs");
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            File bundleDir = new File(logsRoot, "diag-" + stamp);
            if (!bundleDir.mkdirs() && !bundleDir.isDirectory()) {
                return new ExportResult(false, "Cannot create directory on " + mountRoot.getAbsolutePath(), "");
            }

            // 1. Combined summary & quick report
            String quickReport = buildCompactTextBundle(bridgeSummary, 360 * 1024, false);
            writeUtf8File(new File(bundleDir, "00-QUICK-REPORT.txt"), quickReport, true);
            writeUtf8File(new File(logsRoot, "LATEST-REPORT.txt"), quickReport, true);

            // 2. Copy flight recorder logs (oldest -> newest)
            if (flightLogFile != null) {
                for (String sfx : new String[] { ".2", ".1", "" }) {
                    File src = new File(flightLogFile.getAbsolutePath() + sfx);
                    if (src.isFile()) {
                        copyFileRaw(src, new File(bundleDir, "power-flight-recorder.log" + sfx));
                    }
                }
            }

            // 3. Copy daemon event logs
            if (baseDataDir != null) {
                for (String name : new String[] { "digital-control.log.1", "digital-control.log", "aidl-interface-catalog.txt" }) {
                    File src = new File(baseDataDir, name);
                    if (src.isFile()) {
                        copyFileRaw(src, new File(bundleDir, name));
                    }
                }
            }

            // 4. Copy all saved milestone snapshots
            if (snapshotsRootDir != null && snapshotsRootDir.isDirectory()) {
                File dstSnaps = new File(bundleDir, "snapshots");
                dstSnaps.mkdirs();
                File[] snaps = snapshotsRootDir.listFiles();
                if (snaps != null) {
                    Arrays.sort(snaps, new Comparator<File>() {
                        @Override
                        public int compare(File a, File b) {
                            return a.getName().compareTo(b.getName());
                        }
                    });
                    for (File sDir : snaps) {
                        if (sDir.isDirectory()) {
                            File sub = new File(dstSnaps, sDir.getName());
                            sub.mkdirs();
                            File[] kids = sDir.listFiles();
                            if (kids != null) {
                                for (File k : kids) {
                                    if (k.isFile()) {
                                        copyFileRaw(k, new File(sub, k.getName()));
                                    }
                                }
                            }
                        }
                    }
                }
            }

            syncFilesystem();
            record("USB-EXPORT-OK", "Saved full diagnostic bundle to " + bundleDir.getAbsolutePath());
            return new ExportResult(true, "Saved logs to " + bundleDir.getAbsolutePath(), bundleDir.getAbsolutePath());
        } catch (Throwable t) {
            record("USB-EXPORT-ERR", String.valueOf(t));
            return new ExportResult(false, "Export error: " + t.getMessage(), "");
        }
    }

    /**
     * Builds a single self-contained text report (for Bluetooth download to the Phone app or quick inspection)
     * containing live socket/wakelock state, full recent flight recorder timeline, and key milestone excerpts!
     */
    static String buildCompactTextBundle(String bridgeSummary, int maxChars, boolean captureFreshSnapshotFirst) {
        if (captureFreshSnapshotFirst) {
            captureSystemSnapshotSync("phone_bt_pull", bridgeSummary);
        }
        StringBuilder sb = new StringBuilder(Math.min(maxChars, 262144));
        long up = SystemClock.uptimeMillis();
        long el = SystemClock.elapsedRealtime();
        sb.append("========================================================================\n");
        sb.append("  DIGITAL CONTROL+ HEAD-UNIT POWER & SLEEP DIAGNOSTIC REPORT (v1.1.4)\n");
        sb.append("========================================================================\n");
        sb.append("Generated      : ").append(formatNow()).append('\n');
        sb.append("elapsedRealtime: ").append(el).append(" ms (").append(el / 1000L).append(" s)\n");
        sb.append("uptimeMillis   : ").append(up).append(" ms (").append(up / 1000L).append(" s)\n");
        sb.append("deepSleepTotal : ").append(Math.max(0L, el - up)).append(" ms\n");
        sb.append("Bridge State   : ").append(bridgeSummary == null ? "" : bridgeSummary).append('\n');
        sb.append("wlan0 State    : ").append(readSingleLineFile("/sys/class/net/wlan0/operstate", "down"))
                .append(" (rx=").append(readLongFile("/sys/class/net/wlan0/statistics/rx_bytes", -1L))
                .append(" tx=").append(readLongFile("/sys/class/net/wlan0/statistics/tx_bytes", -1L)).append(")\n");
        sb.append("Active WakeLock: ").append(readSingleLineFile("/sys/power/wake_lock", "<none>")).append('\n');

        sb.append("\n---------------- LIVE OPEN NETWORK SOCKETS ----------------\n");
        sb.append(buildOpenNetworkSocketsReport());

        sb.append("\n---------------- POWER FLIGHT RECORDER (CHRONOLOGICAL) ----------------\n");
        if (flightLogFile != null) {
            File prev1 = new File(flightLogFile.getAbsolutePath() + ".1");
            if (prev1.isFile()) {
                sb.append(readTailUtf8(prev1, maxChars / 5));
            }
            if (flightLogFile.isFile()) {
                sb.append(readTailUtf8(flightLogFile, maxChars / 3));
            }
        }

        sb.append("\n---------------- DAEMON EVENT LOG ----------------\n");
        if (baseDataDir != null) {
            File dLog = new File(baseDataDir, "digital-control.log");
            if (dLog.isFile()) {
                sb.append(readTailUtf8(dLog, 24 * 1024));
            }
        }

        // Append key excerpts from the most recent saved milestone snapshots (especially post_climate_off & still_awake_*)
        if (snapshotsRootDir != null && snapshotsRootDir.isDirectory()) {
            File[] snaps = snapshotsRootDir.listFiles();
            if (snaps != null && snaps.length > 0) {
                Arrays.sort(snaps, new Comparator<File>() {
                    @Override
                    public int compare(File a, File b) {
                        return b.getName().compareTo(a.getName()); // newest first
                    }
                });
                int included = 0;
                for (File sDir : snaps) {
                    if (!sDir.isDirectory()) continue;
                    if (sb.length() >= maxChars - 16384 || included >= 4) break;
                    included++;
                    sb.append("\n================ SNAPSHOT: ").append(sDir.getName()).append(" ================\n");
                    File ov = new File(sDir, "01-overview-and-sockets.txt");
                    if (ov.isFile()) {
                        sb.append(readTailUtf8(ov, 12 * 1024)).append('\n');
                    }
                    File pwr = new File(sDir, "03-dumpsys-power-wifi-alarm.txt");
                    if (pwr.isFile()) {
                        sb.append("--- dumpsys power/wifi/alarm (head) ---\n");
                        sb.append(readBoundedFileText(pwr, 18 * 1024)).append('\n');
                    }
                    File lc = new File(sDir, "02-logcat-main-system-events.log");
                    if (lc.isFile()) {
                        sb.append("--- Filtered Power/Telematics/MICOM/HSCAN/Wifi Logcat Lines ---\n");
                        sb.append(extractRelevantLogcatLines(lc, 28 * 1024)).append('\n');
                    }
                }
            }
        }

        if (sb.length() > maxChars) {
            return sb.substring(sb.length() - maxChars);
        }
        return sb.toString();
    }

    private static String extractRelevantLogcatLines(File logcatFile, int maxBytes) {
        String raw = readTailUtf8(logcatFile, 512 * 1024);
        if (raw.isEmpty()) return "<empty>\n";
        StringBuilder matched = new StringBuilder(Math.min(maxBytes, 32768));
        String[] lines = raw.split("\\r?\\n");
        for (String line : lines) {
            String low = line.toLowerCase(Locale.US);
            if (low.contains("micom") || low.contains("power") || low.contains("ig3")
                    || low.contains("tapp") || low.contains("telematics") || low.contains("tmu")
                    || low.contains("hscan") || low.contains("hev") || low.contains("datc")
                    || low.contains("bcm") || low.contains("shutdown") || low.contains("sleep")
                    || low.contains("suspend") || low.contains("wakelock") || low.contains("wifi")
                    || low.contains("wlan") || low.contains("dhcd") || low.contains("digctl")
                    || low.contains("digitalcontrol")) {
                matched.append(line).append('\n');
            }
        }
        if (matched.length() == 0) {
            return readTailUtf8(logcatFile, maxBytes);
        }
        if (matched.length() > maxBytes) {
            return matched.substring(matched.length() - maxBytes);
        }
        return matched.toString();
    }

    /**
     * Maps active /proc/net/tcp, tcp6, udp, udp6 socket inodes directly to owning PID & process cmdline!
     */
    private static String buildOpenNetworkSocketsReport() {
        StringBuilder out = new StringBuilder(4096);
        try {
            Map<String, String> inodeToProc = new LinkedHashMap<String, String>();
            File procDir = new File("/proc");
            File[] entries = procDir.listFiles();
            if (entries != null) {
                for (File p : entries) {
                    String pid = p.getName();
                    if (pid.isEmpty() || pid.charAt(0) < '0' || pid.charAt(0) > '9') continue;
                    File fdDir = new File(p, "fd");
                    File[] fds = fdDir.listFiles();
                    if (fds == null) continue;
                    String cmdline = null;
                    for (File fd : fds) {
                        try {
                            String canon = fd.getCanonicalPath();
                            if (canon != null && canon.contains("socket:[")) {
                                int s = canon.indexOf("socket:[") + 8;
                                int e = canon.indexOf(']', s);
                                if (e > s) {
                                    if (cmdline == null) {
                                        cmdline = readSingleLineFile(new File(p, "cmdline").getAbsolutePath(), "")
                                                .replace('\0', ' ').trim();
                                        if (cmdline.isEmpty()) {
                                            cmdline = readSingleLineFile(new File(p, "comm").getAbsolutePath(), "pid-" + pid);
                                        }
                                    }
                                    inodeToProc.put(canon.substring(s, e), "pid=" + pid + "(" + cmdline + ")");
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }

            for (String proto : new String[] { "tcp", "tcp6", "udp", "udp6" }) {
                File nf = new File("/proc/net/" + proto);
                if (!nf.canRead()) continue;
                String txt = readBoundedFileText(nf, 65536);
                String[] lines = txt.split("\\r?\\n");
                for (int i = 1; i < lines.length; i++) {
                    String ln = lines[i].trim();
                    if (ln.isEmpty()) continue;
                    String[] cols = ln.split("\\s+");
                    if (cols.length < 10) continue;
                    String localHex = cols[1];
                    String remHex = cols[2];
                    String stHex = cols[3];
                    String uid = cols[7];
                    String inode = cols[9];
                    String owner = inodeToProc.get(inode);
                    out.append(proto.toUpperCase(Locale.US))
                            .append(" st=").append(stHex)
                            .append(" local=").append(decodeProcAddr(localHex))
                            .append(" rem=").append(decodeProcAddr(remHex))
                            .append(" uid=").append(uid)
                            .append(" ").append(owner != null ? owner : ("inode=" + inode))
                            .append('\n');
                }
            }
        } catch (Throwable t) {
            out.append("Socket scan error: ").append(t).append('\n');
        }
        return out.length() == 0 ? "<no active internet sockets>\n" : out.toString();
    }

    private static String decodeProcAddr(String hexAddrPort) {
        try {
            int colon = hexAddrPort.indexOf(':');
            if (colon < 0) return hexAddrPort;
            String ipHex = hexAddrPort.substring(0, colon);
            int port = Integer.parseInt(hexAddrPort.substring(colon + 1), 16);
            if (ipHex.length() == 8) {
                long v = Long.parseLong(ipHex, 16);
                return (v & 0xFF) + "." + ((v >> 8) & 0xFF) + "." + ((v >> 16) & 0xFF) + "." + ((v >> 24) & 0xFF)
                        + ":" + port;
            }
            return ipHex + ":" + port;
        } catch (Throwable ignored) {
            return hexAddrPort;
        }
    }

    private static List<File> findMountedUsbDirs() {
        Set<String> candidates = new LinkedHashSet<String>();
        // 1. Parse /proc/mounts for actual mounted USB filesystems
        String mounts = readBoundedFileText(new File("/proc/mounts"), 32768);
        if (!mounts.isEmpty()) {
            for (String line : mounts.split("\\r?\\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 3) {
                    String mp = parts[1];
                    String fs = parts[2].toLowerCase(Locale.US);
                    String mpLow = mp.toLowerCase(Locale.US);
                    if ((mpLow.contains("usb") || mpLow.startsWith("/mnt/media_rw/"))
                            && ("vfat".equals(fs) || "exfat".equals(fs) || "fuse".equals(fs) || "sdcardfs".equals(fs) || "texfat".equals(fs))) {
                        candidates.add(mp);
                    }
                }
            }
        }
        // 2. Standard Gen5W fallback paths if mounted & non-empty/writable
        for (String std : new String[] {
                "/storage/usb0", "/storage/usb1", "/mnt/media_rw/usb0", "/mnt/media_rw/usb1",
                "/mnt/usb_storage", "/storage/usbdisk"
        }) {
            if (mounts.contains(" " + std + " ")) {
                candidates.add(std);
            }
        }

        List<File> writable = new ArrayList<File>();
        for (String p : candidates) {
            File d = new File(p);
            if (d.isDirectory() && d.canWrite()) {
                writable.add(d);
            }
        }
        return writable;
    }

    private static void appendFlightLine(String msg, boolean forceSync) {
        File f = flightLogFile;
        String line = formatNow() + " [el=" + (SystemClock.elapsedRealtime() / 1000L) + "s] " + msg + "\n";
        if (f == null) return;
        synchronized (FILE_LOCK) {
            FileOutputStream fos = null;
            try {
                if (f.exists() && f.length() > FLIGHT_LOG_MAX_BYTES) {
                    File f2 = new File(f.getAbsolutePath() + ".2");
                    File f1 = new File(f.getAbsolutePath() + ".1");
                    if (f2.exists()) f2.delete();
                    if (f1.exists()) f1.renameTo(f2);
                    f.renameTo(f1);
                }
                fos = new FileOutputStream(f, true);
                fos.write(line.getBytes("UTF-8"));
                if (forceSync) {
                    fos.getFD().sync();
                }
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(fos);
            }
        }
    }

    private static void captureCommandToFile(String[] cmd, File outFile, int maxBytes, long timeoutMs) {
        String text = captureCommandToString(cmd, maxBytes, timeoutMs);
        writeUtf8File(outFile, text, false);
    }

    private static String captureCommandToString(String[] cmd, final int maxBytes, long timeoutMs) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            final InputStream is = p.getInputStream();
            final ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 32768));
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = is.read(buf)) > 0) {
                            if (bos.size() < maxBytes) {
                                int keep = Math.min(n, maxBytes - bos.size());
                                bos.write(buf, 0, keep);
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        closeQuietly(is);
                    }
                }
            }, "diag-cmd-read");
            reader.setDaemon(true);
            reader.start();

            long deadline = System.currentTimeMillis() + Math.max(500L, timeoutMs);
            boolean finished = false;
            while (System.currentTimeMillis() < deadline) {
                try {
                    p.exitValue();
                    finished = true;
                    break;
                } catch (IllegalThreadStateException running) {
                    Thread.sleep(40L);
                }
            }
            if (!finished) {
                p.destroy();
            }
            reader.join(400L);
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "[command failed: " + t + "]\n";
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String readSingleLineFile(String path, String fallback) {
        BufferedReader br = null;
        try {
            File f = new File(path);
            if (!f.canRead()) return fallback;
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line = br.readLine();
            return line == null ? fallback : line.trim();
        } catch (Throwable ignored) {
            return fallback;
        } finally {
            closeQuietly(br);
        }
    }

    private static long readLongFile(String path, long fallback) {
        String s = readSingleLineFile(path, "");
        if (s.isEmpty()) return fallback;
        try {
            return Long.parseLong(s);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String readBoundedFileText(File f, int maxBytes) {
        if (f == null || !f.canRead()) return "";
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
            byte[] buf = new byte[4096];
            int n;
            while (bos.size() < maxBytes && (n = fis.read(buf, 0, Math.min(buf.length, maxBytes - bos.size()))) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable ignored) {
            return "";
        } finally {
            closeQuietly(fis);
        }
    }

    private static String readTailUtf8(File f, int maxTailBytes) {
        if (f == null || !f.isFile()) return "";
        FileInputStream fis = null;
        try {
            long len = f.length();
            fis = new FileInputStream(f);
            if (len > maxTailBytes) {
                long skip = len - maxTailBytes;
                while (skip > 0) {
                    long s = fis.skip(skip);
                    if (s <= 0) break;
                    skip -= s;
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(len, maxTailBytes));
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable ignored) {
            return "";
        } finally {
            closeQuietly(fis);
        }
    }

    private static void writeUtf8File(File f, String content, boolean syncDisk) {
        FileOutputStream fos = null;
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            fos = new FileOutputStream(f, false);
            fos.write((content == null ? "" : content).getBytes("UTF-8"));
            fos.flush();
            if (syncDisk) {
                fos.getFD().sync();
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(fos);
        }
    }

    private static void copyFileRaw(File src, File dst) {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            File parent = dst.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            in = new FileInputStream(src);
            out = new FileOutputStream(dst, false);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            out.getFD().sync();
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    private static void syncFilesystem() {
        try {
            PmHelper.runCommandCapture(new String[] { "/system/bin/sync" }, 2500L);
        } catch (Throwable ignored) {
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                deleteRecursive(k);
            }
        }
        f.delete();
    }

    private static String val(Map<String, String> m, String key) {
        if (m == null) return "--";
        String v = m.get(key);
        return (v == null || v.isEmpty()) ? "--" : v;
    }

    private static String formatNow() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try { c.close(); } catch (Throwable ignored) {}
        }
    }
}
