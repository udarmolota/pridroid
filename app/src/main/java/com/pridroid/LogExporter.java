package com.pridroid;

import com.pridroid.game.GameInstance;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Collects the Prison Architect + PriDroid diagnostics needed for a useful bug report.
 *
 * <p>The first entry is report.txt ({@link ReportInfo}: device, build id, install location, RAM,
 * instance state), followed by the launcher's own session logs ({@link LauncherLog}), so a launcher
 * that crashed before the game ever started still produces a useful zip — with or without a game
 * instance. Files are added by name only; directories are never swept. Missing files are skipped.
 */
public final class LogExporter {

    /** Ship only this much of the end of an append-forever log (a fault storm can grow it to tens of MB). */
    private static final long TAIL_BYTES = 256 * 1024;

    /** launcher.log copies: the head (the device header) plus this much of the end. */
    private static final long LAUNCHER_TAIL_BYTES = 2L * 1024 * 1024;
    private static final long LAUNCHER_HEAD_BYTES = 32 * 1024;

    private LogExporter() {}

    public static final class Result {
        public final List<String> items = new ArrayList<>();
        public long bytes;
        public String error;
        public boolean ok() { return error == null && !items.isEmpty(); }
    }

    private static void put(java.util.Map<String, File> m, String entryName, File f) {
        if (f != null && f.isFile()) m.put(entryName, f);
    }

    /**
     * Build the report zip. {@code gi} may be null — no instance yet, or the player has none — and
     * the zip is still worth sending then: report.txt and launcher.log are exactly what a launcher
     * that crashed before the game started leaves behind. Instance-scoped files are skipped then.
     */
    public static Result export(android.content.Context ctx, @androidx.annotation.Nullable GameInstance gi,
                                OutputStream rawOut) {
        Result r = new Result();

        File home = new File(AppStorage.requireSingleton().getHomePath());
        // Global (not instance-scoped) uncaught-crash log — e.g. an in-app Steam download that
        // hard-crashed the app. Lives in the app's private files dir.
        File crashLog = new File(home, PriDroidApplication.CRASH_LOG);

        // Zip entry name -> file, in zip order.
        java.util.LinkedHashMap<String, File> candidates = new java.util.LinkedHashMap<>();
        // Entry name -> {head bytes, tail bytes} for files shipped only in part.
        java.util.HashMap<String, long[]> caps = new java.util.HashMap<>();
        // The launcher's session logs (LauncherLog): header + logcat from app start + milestones.
        // The only record of a launcher that died before the game started. The .prev generations
        // matter because players relaunch the app after a crash before reporting it.
        for (String n : new String[] { LauncherLog.FILE, LauncherLog.PREV, LauncherLog.PREV2 }) {
            put(candidates, n, new File(home, n));
            caps.put(n, new long[] { LAUNCHER_HEAD_BYTES, LAUNCHER_TAIL_BYTES });
        }
        if (gi != null) {
            File gamePath = new File(gi.getGamePath());
            File userDir  = gi.getUserDataDir();
            // Prison Architect's own log. Unlike RimWorld/Unity it does not create Player.log.
            put(candidates, "debug.txt", new File(userDir, "debug.txt"));
            put(candidates, "pridroid.log", new File(gamePath, "pridroid.log"));
            // stderr of the standalone-exec path (pridroid.c), when that path is used.
            put(candidates, "pridroid_game.log", new File(gamePath, "pridroid_game.log"));
            put(candidates, "box64.log", new File(gamePath, "box64.log"));
            put(candidates, "emulate_trace.log", new File(gamePath, "emulate_trace.log"));
            caps.put("emulate_trace.log", new long[] { 0, TAIL_BYTES });
            // box64 appends one line per SIGSEGV here (raw write(), so it survives a hard crash and
            // keeps the history of every run) with the guest RIP/RSP, the native pc and the tid —
            // often the only crash locator we get, since pridroid.log can lose its tail and a
            // non-root app cannot read the system tombstone. Written to $HOME = the instance dir.
            // Only the tail ships: one repeating fault can grow it endlessly, and the newest runs
            // are at the end.
            put(candidates, "sigsegv_fault.log", new File(gamePath, "sigsegv_fault.log"));
            caps.put("sigsegv_fault.log", new long[] { 0, TAIL_BYTES });
            // PA settings include active mod names and all graphics/gameplay options.
            put(candidates, "preferences.txt", new File(userDir, "preferences.txt"));
            put(candidates, "settings.txt", new File(userDir, "settings.txt"));
            put(candidates, "continue_game.json", new File(userDir, "continue_game.json"));
            // PriDroid's generated display-size record, separate from PA's own preferences.
            put(candidates, "Prefs.xml", new File(gamePath, "Config/Prefs.xml"));
        }
        // Appended forever (every uncaught exception of every session): the newest are at the end.
        put(candidates, PriDroidApplication.CRASH_LOG, crashLog);
        caps.put(PriDroidApplication.CRASH_LOG, new long[] { 0, TAIL_BYTES });

        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(rawOut))) {
            byte[] buf = new byte[65536];
            // report.txt FIRST: device, build id, install location, RAM, free space, instance state
            // and log ages. Built here, on the export worker thread (it probes the GPU).
            if (ctx != null) addReport(ctx, zos, gi, r);
            if (gi != null) addPriDroidInfo(ctx, gi, zos, r);
            for (java.util.Map.Entry<String, File> e : candidates.entrySet()) {
                File f = e.getValue();
                if (f == null || !f.isFile()) continue;
                zos.putNextEntry(new ZipEntry(e.getKey()));
                try (FileInputStream in = new FileInputStream(f)) {
                    long[] cap = caps.get(e.getKey());
                    long len = f.length();
                    if (cap != null && len > cap[0] + cap[1]) {
                        // Head (e.g. launcher.log's device header) + marker + tail.
                        r.bytes += copy(in, zos, buf, cap[0]);
                        long skip = len - cap[1] - cap[0];
                        byte[] mark = ("\n... [" + skip + " bytes skipped by the report] ...\n")
                                .getBytes(StandardCharsets.UTF_8);
                        if (cap[0] > 0) { zos.write(mark); r.bytes += mark.length; }
                        while (skip > 0) {
                            long s = in.skip(skip);
                            if (s <= 0) break;
                            skip -= s;
                        }
                    }
                    r.bytes += copy(in, zos, buf, Long.MAX_VALUE);
                }
                zos.closeEntry();
                r.items.add(e.getKey());
            }
            addLogcat(zos, buf, r);
            if (ctx != null) addExitInfo(ctx, zos, buf, r);
        } catch (Exception e) {
            r.error = e.getMessage();
            return r;
        }
        if (r.items.isEmpty()) r.error = "No logs found yet (run the game first).";
        return r;
    }

    /** Copy at most {@code max} bytes of {@code in} into the zip; returns the bytes written. */
    private static long copy(InputStream in, ZipOutputStream zos, byte[] buf, long max)
            throws java.io.IOException {
        long done = 0;
        while (done < max) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, max - done));
            if (n <= 0) break;
            zos.write(buf, 0, n);
            done += n;
        }
        return done;
    }

    /** report.txt: the ReportInfo header. A failing probe is written into the entry, never thrown. */
    private static void addReport(android.content.Context ctx, ZipOutputStream zos, GameInstance gi,
                                  Result r) throws java.io.IOException {
        final String name = "report.txt";
        String text;
        try {
            text = ReportInfo.header(ctx, gi);
        } catch (Throwable t) {
            text = "report header failed: " + android.util.Log.getStackTraceString(t);
        }
        byte[] out = text.getBytes(StandardCharsets.UTF_8);
        zos.putNextEntry(new ZipEntry(name));
        zos.write(out);
        zos.closeEntry();
        r.bytes += out.length;
        r.items.add(name);
    }

    /** The instance's launcher settings (renderer, driver, scale, toggles): pridroid_info.txt. */
    private static void addPriDroidInfo(android.content.Context ctx, GameInstance gi,
                                        ZipOutputStream zos, Result r) throws java.io.IOException {
        File game = new File(gi.getGamePath(), C.files.GAME_BIN);
        StringBuilder b = new StringBuilder(1024);
        b.append("PriDroid ").append(BuildConfig.VERSION_NAME)
         .append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
         .append("Package: ").append(ctx != null ? ctx.getPackageName() : "com.pridroid").append('\n')
         .append("Device: ").append(android.os.Build.MANUFACTURER).append(' ')
         .append(android.os.Build.MODEL).append('\n')
         .append("Android: ").append(android.os.Build.VERSION.RELEASE)
         .append(" / API ").append(android.os.Build.VERSION.SDK_INT).append('\n')
         .append("ABIs: ").append(java.util.Arrays.toString(android.os.Build.SUPPORTED_ABIS)).append('\n')
         .append("Instance: ").append(gi.getName()).append('\n')
         .append("Game binary: ").append(game.isFile() ? game.length() + " bytes" : "missing").append('\n');

        // Diagnostics must never prevent the diagnostics archive itself from being created. In
        // particular, getEnvVars() legitimately returns null when the advanced field is unset;
        // calling isEmpty() on it used to abort before the first ZIP entry and leave a valid but
        // completely empty 22-byte archive. Treat every settings read as best-effort so a stale or
        // malformed preference is reported here instead of making bug reporting fail again.
        try {
            InstanceSettings s = gi.settings();
            String envVars = s.getEnvVars();
            b.append("Renderer: ").append(s.getRenderer()).append('\n')
             .append("Vulkan driver: ")
             .append(VulkanDriverPolicy.displayName(s.getVulkanDriverSo())).append('\n')
             .append("Render scale: ").append(s.getRenderScalePercent()).append("%\n")
             .append("Fixed resolution mode: ").append(s.getFixedResMode()).append('\n')
             .append("FPS cap: ").append(s.getFpsCap()).append('\n')
             .append("Texture profile: ").append(s.getTexTier()).append('\n')
             .append("Drag-to-pan: ").append(s.isDragPan()).append('\n')
             .append("Compatibility mode: ").append(s.isCompatibilityMode()).append('\n')
             .append("Interpreter: ").append(s.isInterpreter()).append('\n')
             .append("Debug mode: ").append(s.isDebug()).append('\n')
             .append("Custom driver present: ").append(CustomDriverInstaller.isInstalled()).append('\n')
             .append("Extra env vars: ")
             .append(envVars == null || envVars.trim().isEmpty() ? "none" : "set (redacted)")
             .append('\n');
        } catch (Throwable t) {
            b.append("Settings diagnostics failed: ")
             .append(t.getClass().getName());
            if (t.getMessage() != null && !t.getMessage().isEmpty()) {
                b.append(": ").append(t.getMessage());
            }
            b.append('\n');
        }
        byte[] data = b.toString().getBytes(StandardCharsets.UTF_8);
        zos.putNextEntry(new ZipEntry("pridroid_info.txt"));
        zos.write(data);
        zos.closeEntry();
        r.bytes += data.length;
        r.items.add("pridroid_info.txt");
    }

    /**
     * Adds the system's ApplicationExitInfo history (API 30+ == our minSdk): timestamp, process,
     * decoded reason (ANR / CRASH_NATIVE / LOW_MEMORY / USER_REQUESTED / ...), signal, and memory
     * at death for the last dozen deaths of our package's processes. For entries where the system
     * stored a trace (ANR thread dumps, some native tombstones) the trace is appended, capped, so
     * a "game froze then closed" report carries the actual stack of the hang — the missing piece
     * when the Prison Architect debug log ends mid-flight with no cause at all.
     * Capture failure is recorded inside the entry and never blocks the rest of the export.
     */
    private static void addExitInfo(android.content.Context ctx, ZipOutputStream zos, byte[] buf,
                                    Result r) throws java.io.IOException {
        final String name = "exit_info.txt";
        long written = 0;
        zos.putNextEntry(new ZipEntry(name));
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                    ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            List<android.app.ApplicationExitInfo> exits =
                    am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 12);
            java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US);
            StringBuilder sb = new StringBuilder(1024);
            sb.append("Process exit history (newest first) for ").append(ctx.getPackageName())
              .append(" — Android ").append(android.os.Build.VERSION.RELEASE)
              .append(" / API ").append(android.os.Build.VERSION.SDK_INT).append('\n').append('\n');
            if (exits.isEmpty()) sb.append("(none recorded)\n");
            for (android.app.ApplicationExitInfo e : exits) {
                sb.append(fmt.format(new java.util.Date(e.getTimestamp())))
                  .append("  proc=").append(e.getProcessName())
                  .append("  reason=").append(exitReasonName(e.getReason()))
                  .append("  status=").append(e.getStatus()).append(signalName(e))
                  .append("  pss=").append(e.getPss()).append("kB rss=").append(e.getRss())
                  .append("kB\n");
                String d = e.getDescription();
                if (d != null && !d.isEmpty()) sb.append("    desc: ").append(d).append('\n');
            }
            byte[] head = sb.toString().getBytes(StandardCharsets.UTF_8);
            zos.write(head);
            written += head.length;
            int traces = 0;
            for (android.app.ApplicationExitInfo e : exits) {
                if (traces >= 2) break;   // the two most recent stored traces are plenty
                try (InputStream in = e.getTraceInputStream()) {
                    if (in == null) continue;
                    byte[] hdr = ("\n===== stored trace: "
                            + fmt.format(new java.util.Date(e.getTimestamp())) + " "
                            + exitReasonName(e.getReason()) + " =====\n")
                            .getBytes(StandardCharsets.UTF_8);
                    zos.write(hdr);
                    written += hdr.length;
                    long cap = 262144;   // 256 kB per trace keeps the zip mailable
                    int n;
                    while ((n = in.read(buf)) != -1 && cap > 0) {
                        int w = (int)Math.min(n, cap);
                        zos.write(buf, 0, w);
                        written += w;
                        cap -= w;
                    }
                    traces++;
                } catch (Exception ignored) { /* per-entry trace is best-effort */ }
            }
        } catch (Exception e) {
            byte[] msg = ("exit-info capture failed: " + e + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            zos.write(msg);
            written += msg.length;
        } finally {
            zos.closeEntry();
        }
        r.bytes += written;
        r.items.add(name);
    }

    private static String exitReasonName(int reason) {
        switch (reason) {
            case android.app.ApplicationExitInfo.REASON_ANR: return "ANR (hang)";
            case android.app.ApplicationExitInfo.REASON_CRASH: return "CRASH (java)";
            case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCY_DIED";
            case android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE_USAGE";
            case android.app.ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
            case android.app.ApplicationExitInfo.REASON_FREEZER: return "FREEZER";
            case android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "INITIALIZATION_FAILURE";
            case android.app.ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY (LMK)";
            case android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "PERMISSION_CHANGE";
            case android.app.ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case android.app.ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED (swipe/force-stop)";
            case android.app.ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED";
            case android.app.ApplicationExitInfo.REASON_OTHER: return "OTHER";
            default: return "UNKNOWN(" + reason + ")";
        }
    }

    /** Human name for the kill signal, appended after the raw status where it applies. */
    private static String signalName(android.app.ApplicationExitInfo e) {
        if (e.getReason() != android.app.ApplicationExitInfo.REASON_SIGNALED
                && e.getReason() != android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) return "";
        switch (e.getStatus()) {
            case 3:  return " (SIGQUIT)";
            case 6:  return " (SIGABRT)";
            case 9:  return " (SIGKILL)";
            case 11: return " (SIGSEGV)";
            default: return "";
        }
    }

    /** A logcat snapshot this few lines long means the command was refused or the ROM hides the buffers. */
    private static final int LOGCAT_MIN_LINES = 100;

    /**
     * Adds recent logcat lines visible to this app UID. Android normally hides other apps' logs,
     * but Java, native and box64 output from PriDroid remains available. "-b all" is refused
     * outright on some strict ROMs (it asks for buffers that need READ_LOGS) or returns next to
     * nothing; then the default buffer set is tried, which logcat filters to what this UID may read.
     * The command that produced the entry is its first line, so an empty-looking snapshot says why.
     * A capture failure is recorded inside the entry instead of preventing the regular log files
     * from being exported. The live session record is launcher.log.
     */
    private static void addLogcat(ZipOutputStream zos, byte[] buf, Result r)
            throws java.io.IOException {
        final String name = "logcat.txt";
        String[][] commands = {
                { "logcat", "-b", "all", "-d", "-v", "threadtime", "-t", "8000" },
                { "logcat", "-d", "-v", "threadtime", "-t", "8000" },
        };
        StringBuilder notes = new StringBuilder();
        byte[] best = null;
        String bestCmd = null;
        int bestLines = -1;
        for (String[] cmd : commands) {
            String cmdStr = String.join(" ", cmd);
            Process process = null;
            try {
                process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(1 << 20);
                try (InputStream in = process.getInputStream()) {
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                }
                int exitCode = process.waitFor();
                byte[] data = bo.toByteArray();
                int lines = 0;
                for (byte b : data) if (b == '\n') lines++;
                notes.append("# ").append(cmdStr).append(" -> exit ").append(exitCode)
                     .append(", ").append(lines).append(" lines\n");
                if (lines > bestLines) { best = data; bestCmd = cmdStr; bestLines = lines; }
                if (exitCode == 0 && lines >= LOGCAT_MIN_LINES) break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                notes.append("# ").append(cmdStr).append(" -> interrupted\n");
                break;
            } catch (Exception e) {
                notes.append("# ").append(cmdStr).append(" -> failed: ").append(e).append('\n');
            } finally {
                if (process != null) process.destroy();
            }
        }
        long written = 0;
        zos.putNextEntry(new ZipEntry(name));
        try {
            byte[] head = ("# command: " + (bestCmd != null ? bestCmd : "(none succeeded)") + "\n"
                    + notes).getBytes(StandardCharsets.UTF_8);
            zos.write(head);
            written += head.length;
            if (best != null && best.length > 0) {
                zos.write(best);
                written += best.length;
            } else {
                byte[] msg = "logcat returned no accessible entries.\n".getBytes(StandardCharsets.UTF_8);
                zos.write(msg);
                written += msg.length;
            }
        } finally {
            zos.closeEntry();
        }
        r.bytes += written;
        r.items.add(name);
    }
}
