package com.pridroid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class InstallerService extends Service {

    private static final String TAG      = "PriDroid/Installer";
    private static final int    NOTIF_ID = 1;
    private static final String CHANNEL  = "pridroid_install";

    // Task identifiers
    public static final String TASK_INSTALL_INSTANCE = "INSTALL_INSTANCE";
    public static final String TASK_INSTALL_DEPS     = "INSTALL_DEPS";

    // Intent extras
    public static final String EXTRA_TASK          = "task";
    public static final String EXTRA_ZIP_PATH      = "zip_path";
    public static final String EXTRA_INSTANCE_NAME = "instance_name";
    /** Optional String[]: GOG expansion installers to extract into the new instance after the game. */
    public static final String EXTRA_EXTRA_INSTALLERS = "extra_installers";

    // Broadcasts
    public static final String BROADCAST_PROGRESS = "com.pridroid.INSTALL_PROGRESS";
    public static final String BROADCAST_DONE     = "com.pridroid.INSTALL_DONE";
    public static final String BROADCAST_ERROR    = "com.pridroid.INSTALL_ERROR";
    public static final String EXTRA_MESSAGE      = "message";
    public static final String EXTRA_SUCCESS      = "success";

    private AppStorage storage;
    private LauncherPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** Screen-independent completion feedback (works regardless of which screen is open). */
    private void toast(String msg) {
        ui.post(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        storage = AppStorage.requireSingleton();
        prefs   = LauncherPreferences.requireSingleton();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String task = intent.getStringExtra(EXTRA_TASK);
        if (task == null) return START_NOT_STICKY;

        startForeground(NOTIF_ID, buildNotification("Installing..."));

        new Thread(() -> {
            try {
                switch (task) {
                    case TASK_INSTALL_INSTANCE: {
                        String zipPath      = intent.getStringExtra(EXTRA_ZIP_PATH);
                        String instanceName = intent.getStringExtra(EXTRA_INSTANCE_NAME);
                        String[] extras     = intent.getStringArrayExtra(EXTRA_EXTRA_INSTALLERS);
                        installInstance(zipPath, instanceName, extras);
                        break;
                    }
                    case TASK_INSTALL_DEPS:
                        installDepsFromAssets();
                        break;
                }
            } catch (Exception e) {
                Log.e(TAG, "Install failed", e);
                broadcastError(e.getMessage());
            } finally {
                stopForeground(true);
                stopSelf(startId);
            }
        }).start();

        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // =========================================================================
    // INSTALL INSTANCE FROM ZIP
    // =========================================================================

    private void installInstance(String zipPath, String instanceName, String[] extraInstallers)
            throws Exception {
        if (zipPath == null)      throw new Exception("No zip path");
        Result r = installFromZip(this, new File(zipPath), instanceName, extraInstallers,
                this::broadcastProgress);
        if (r.success) broadcastProgress("Instance installed.");
        broadcastDone(r.success, r.message);
    }

    /** Outcome of {@link #installFromZip}: a hard failure throws instead. */
    public static final class Result {
        public final boolean success;
        public final String message;
        Result(boolean success, String message) { this.success = success; this.message = message; }
    }

    /**
     * Install a new instance from a game archive: THE zip install, shared by the service (a zip the
     * player picked) and the Steam download (the zip it just saved in /Download/PriDroid, run on its
     * own worker so its log, keep-alive and driver advice stay in one place). Blocking; call it on a
     * background thread. Throws when nothing usable was installed; returns success=false when the
     * instance is in place but incomplete.
     */
    public static Result installFromZip(Context ctx, File zipFile, String instanceName,
                                        String[] extraInstallers, DatRepacker.Progress progress)
            throws Exception {
        if (instanceName == null || instanceName.isEmpty()) throw new Exception("No instance name");
        if (zipFile == null || !zipFile.exists()) throw new Exception("Zip not found: " + zipFile);
        AppStorage storage = AppStorage.requireSingleton();

        // Make sure the shared deps bundle is present AND at the current revision before setting up the
        // instance (which stamps deps-installed at the end). This guarantees e.g. the x86_64 X11 client
        // libs are laid down for a fresh install even if the user jumps straight to "Add Instance", and
        // re-extracts for updaters whose on-disk deps predate a bundle bump. Idempotent + quick (~24 MB).
        if (!LauncherPreferences.requireSingleton().areDependenciesInstalled())
            ensureDepsExtracted(ctx, progress);

        File instanceDir = storage.getInstanceDir(instanceName);
        // NEVER overwrite an existing instance — that silently wiped the user's data when a new
        // instance was given a name that already existed (e.g. auto-filled from the zip filename).
        // Require a unique name; the user must delete the old instance first if they really mean to.
        File[] existing = instanceDir.exists() ? instanceDir.listFiles() : null;
        if (existing != null && existing.length > 0) {
            throw new Exception("Instance '" + instanceName + "' already exists — pick another name "
                    + "(or delete it first).");
        }

        // Two input shapes:
        //  (1) GOG DRM-free installer(s): a single .sh, or a .zip bundling the base game + DLC .sh
        //      installers. Extracted by GogInstallerExtractor (strips the data/noarch/game/ prefix,
        //      merges DLC into Data/), yielding RimWorldLinux at the instance root directly.
        //  (2) our normal RimWorld .zip: RimWorldLinux somewhere inside → extract + re-root.
        boolean gog = GogInstallerExtractor.looksLikeGogBundle(zipFile);
        if (gog) {
            progress.report("Extracting GOG installer(s)...");
            GogInstallerExtractor.extract(zipFile, instanceDir,
                    new File(storage.getCachePath()), progress::report);
        } else {
            // Validate the archive BEFORE creating any folders (Zomdroid-style): it must contain the
            // RimWorldLinux binary somewhere. Otherwise we'd extract a non-RimWorld archive and leave
            // an orphaned instance folder that the launcher silently hides (fails isInstalled()).
            progress.report("Checking archive...");
            if (!zipContainsEntry(zipFile, C.files.GAME_BIN)) {
                throw new Exception(C.files.GAME_BIN + " not found in the archive — this doesn't look "
                        + "like a Prison Architect Linux build (nor a GOG installer). Nothing was installed.");
            }
            instanceDir.mkdirs();
            progress.report("Extracting instance...");
            extractZip(zipFile, instanceDir);
        }

        // Re-root (wrapper folders) and the exec bit, see placeGameAtRoot.
        placeGameAtRoot(instanceDir, progress);

        // Expansion installers handed over with the game (the GOG downloader sends every DLC already
        // on the phone). Their payload is game-relative, so they go into the instance root now that
        // the game is in place - the same thing the install screen does for an existing instance. A
        // broken one fails the whole install and removes the instance: a half-extracted DLC would
        // break the game in ways far harder to trace.
        if (extraInstallers != null) {
            for (String path : extraInstallers) {
                java.io.File dlc = new java.io.File(path);
                try {
                    if (!dlc.isFile()) throw new java.io.IOException("file not found");
                    progress.report("Adding " + dlc.getName() + "...");
                    GogInstallerExtractor.extract(dlc, instanceDir,
                            new java.io.File(storage.getCachePath()), progress::report);
                } catch (Exception e) {
                    deleteDir(instanceDir);
                    throw new Exception("Could not add " + dlc.getName() + ": " + e.getMessage()
                            + ". Nothing was installed.");
                }
            }
        }

        // The rest of the setup every install source shares (fast-loading .dat repack, launch markers,
        // game-fix assets, last-instance pref), then the completeness gate.
        java.util.List<String> missing = finishInstance(ctx, instanceDir, instanceName, progress);
        // Completeness gate: an archive can contain the game binary yet miss the base content, and the
        // game then dies at startup long after a bare "Installed" would have told the user everything is
        // fine. Warn HERE with the exact missing files so they know it's their game copy, not the app.
        // The instance is left in place (they may want to add the files) but we do NOT claim success.
        // See GameInstance.missingCoreFiles().
        if (!missing.isEmpty()) {
            return new Result(false, "Instance '" + instanceName + "' is INCOMPLETE — this copy of the game "
                    + "is missing: " + String.join(", ", missing) + ". Prison Architect can't start "
                    + "without them. Use a complete copy — the in-app GOG or Steam download gives a "
                    + "clean one.");
        }
        return new Result(true, "Instance '" + instanceName + "' installed — ready to launch");
    }

    // =========================================================================
    // SHARED FINISHING STEPS (every install source ends in installFromZip)
    // =========================================================================

    /**
     * Lift the game to the instance root and make the binary executable. The game files may sit
     * inside a wrapper folder (e.g. "game/PrisonArchitect.x86_64") at any depth: find the binary and
     * move its folder's contents to the instance top, dropping the wrappers, so isInstalled() (which
     * checks the root) passes. If the binary is missing altogether, the whole instance directory is
     * deleted - never leave an orphaned, hidden instance - and this throws.
     */
    public static void placeGameAtRoot(File instanceDir, DatRepacker.Progress progress) throws Exception {
        File bin = new File(instanceDir, C.files.GAME_BIN);
        if (!bin.exists()) {
            File found = findFile(instanceDir, C.files.GAME_BIN);
            if (found == null) {
                deleteDir(instanceDir);
                throw new Exception(C.files.GAME_BIN + " not found after extraction — nothing was installed.");
            }
            File gameRoot = found.getParentFile();
            if (gameRoot != null && !gameRoot.equals(instanceDir)) {
                progress.report("Flattening directory structure...");
                reRoot(gameRoot, instanceDir);
            }
            bin = new File(instanceDir, C.files.GAME_BIN);
        }
        bin.setExecutable(true);
    }

    /**
     * Everything an instance needs once its game files are at the root, whatever brought them there
     * (ZIP, GOG installer, Steam download), so every source launches the same way. Returns the
     * required files still missing (empty = complete); the caller decides how to report that.
     */
    public static java.util.List<String> finishInstance(Context ctx, File instanceDir, String instanceName,
                                                        DatRepacker.Progress progress) throws Exception {
        // One-time load-time optimization: the .dat archives are solid RARs that the game
        // unpacks with its embedded unrar on EVERY launch (~46 s under box64 on a Snapdragon
        // 8 Elite). Converting them to stored zips here makes that phase near-instant; see
        // DatRepacker for the full story. Non-fatal on failure.
        DatRepacker.repackAll(instanceDir, progress);

        // Game-fix reference assets (the Steam build's libsteam_api stand-in) must exist before the
        // first launch. Idempotent; normally a no-op after first app start.
        RimWorldInstanceSetup.ensureGameFixAssets(ctx.getApplicationContext());
        RimWorldInstanceSetup.configureDetected(instanceDir);

        // Install-time save fix (Assembly-CSharp bspatch) DISABLED 2026-07-14: the save-bug root
        // (box64's broken Android qsort mis-building Mono IMT tables) is fixed at the root in
        // box64/wrappedlibc.c, so the IL bypass is redundant. Code + assets kept for rollback.

        LauncherPreferences prefs = LauncherPreferences.requireSingleton();
        prefs.setLastInstanceName(instanceName);
        prefs.setDependenciesInstalled(true);
        return new com.pridroid.game.GameInstance(instanceName).missingCoreFiles();
    }

    // =========================================================================
    // INSTALL DEPS FROM ASSETS (libs.tar.xz)
    // =========================================================================

    /** TASK_INSTALL_DEPS entry point: extract the bundle, then signal completion to the UI. */
    private void installDepsFromAssets() throws Exception {
        ensureDepsExtracted(this, this::broadcastProgress);
        broadcastDone(true, "Renderer libraries installed");
    }

    /**
     * Extract assets/bundles/libs.tar.xz into the deps dir (renderer libs, x86_64 game + X11 client libs,
     * Vulkan drivers, fmod, …) and stamp the current bundle revision. Overwrites in place, so it also
     * refreshes an older on-disk bundle after a BUNDLE_VERSION bump. No broadcastDone — safe to call as a
     * sub-step of another install task. Static and serialized: the Steam download runs it from its own
     * thread, and it must not interleave with the service's TASK_INSTALL_DEPS.
     */
    public static synchronized void ensureDepsExtracted(Context ctx, DatRepacker.Progress progress) throws Exception {
        progress.report("Installing renderer libraries from assets...");
        AppStorage storage = AppStorage.requireSingleton();
        File depsDir = new File(storage.getHomePath(), C.deps.ROOT);
        depsDir.mkdirs();
        try (InputStream in = ctx.getAssets().open(C.assets.BUNDLES_LIBS)) {
            File tarFile = new File(storage.getCachePath(), "libs.tar.xz");
            copyStream(in, tarFile);
            extractTarXz(tarFile, depsDir);
            tarFile.delete();
        }
        LauncherPreferences.requireSingleton().setDependenciesInstalled(true);
    }

    private static void extractTarXz(File tarXz, File destDir) throws Exception {
        destDir.mkdirs();
        try (InputStream fin = new FileInputStream(tarXz);
             XZCompressorInputStream xzIn = new XZCompressorInputStream(new BufferedInputStream(fin));
             TarArchiveInputStream tarIn = new TarArchiveInputStream(new BufferedInputStream(xzIn, 1024 * 1024))) {
            TarArchiveEntry entry;
            while ((entry = tarIn.getNextEntry()) != null) {
                File out = new File(destDir, entry.getName());
                if (!out.getCanonicalPath().startsWith(destDir.getCanonicalPath()))
                    throw new Exception("Path traversal in archive: " + entry.getName());
                if (entry.isSymbolicLink()) {
                    Files.createSymbolicLink(out.toPath(),
                            java.nio.file.Paths.get(entry.getLinkName()));
                } else if (entry.isDirectory()) {
                    out.mkdirs();
                } else {
                    File parent = out.getParentFile();
                    if (parent != null && !parent.isDirectory()) parent.mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        byte[] buf = new byte[65536];
                        int len;
                        while ((len = tarIn.read(buf)) != -1) fos.write(buf, 0, len);
                    }
                }
            }
        }
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private static void extractZip(File zipFile, File destDir) throws IOException {
        destDir.mkdirs();
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zipFile))) {
            ZipEntry entry;
            byte[] buf = new byte[65536];
            while ((entry = zis.getNextEntry()) != null) {
                File out = new File(destDir, entry.getName());
                if (entry.isDirectory()) {
                    out.mkdirs();
                } else {
                    out.getParentFile().mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int len;
                        while ((len = zis.read(buf)) != -1) fos.write(buf, 0, len);
                    }
                }
                zis.closeEntry();
            }
        }
    }

    /** True if the archive contains an entry whose file name (last path segment) equals {@code fileName}.
     *  Uses ZipFile (reads the central directory directly) so it's instant even for a ~200MB game zip. */
    private static boolean zipContainsEntry(File zipFile, String fileName) throws IOException {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zipFile)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                int slash = n.lastIndexOf('/');
                String base = (slash >= 0) ? n.substring(slash + 1) : n;
                if (base.equals(fileName)) return true;
            }
        }
        return false;
    }

    /**
     * Move every child of {@code gameRoot} up to {@code instanceDir}, then remove the now-empty wrapper
     * folders between them. {@code gameRoot} must be a descendant of {@code instanceDir}. This lifts a
     * nested game ("instance/game/RimWorldLinux*") to the instance root so isInstalled() passes.
     */
    private static void reRoot(File gameRoot, File instanceDir) throws IOException {
        File[] kids = gameRoot.listFiles();
        if (kids != null) {
            for (File k : kids) {
                File target = new File(instanceDir, k.getName());
                if (target.exists())
                    throw new IOException("Name clash while flattening: " + k.getName());
                if (!k.renameTo(target))
                    throw new IOException("Could not move " + k.getName() + " to the instance root");
            }
        }
        // Delete the wrapper chain from gameRoot up to (but not including) instanceDir.
        File p = gameRoot;
        while (p != null && !p.equals(instanceDir)) {
            File parent = p.getParentFile();
            deleteDir(p);
            p = parent;
        }
    }

    private static File findFile(File dir, String name) {
        if (!dir.isDirectory()) return null;
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (f.isFile() && f.getName().equals(name)) return f;
            if (f.isDirectory()) {
                File found = findFile(f, name);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void deleteDir(File dir) {
        if (dir == null) return;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) {
            if (f.isDirectory()) deleteDir(f);
            else f.delete();
        }
        dir.delete();
    }

    private static void copyStream(InputStream in, File dest) throws IOException {
        dest.getParentFile().mkdirs();
        byte[] buf = new byte[65536];
        try (FileOutputStream out = new FileOutputStream(dest)) {
            int len;
            while ((len = in.read(buf)) != -1) out.write(buf, 0, len);
        }
    }

    // =========================================================================
    // BROADCASTS
    // =========================================================================

    private void broadcastProgress(String msg) {
        Log.d(TAG, msg);
        Intent i = new Intent(BROADCAST_PROGRESS);
        i.setPackage(getPackageName());   // explicit target so RECEIVER_NOT_EXPORTED receivers get it
        i.putExtra(EXTRA_MESSAGE, msg);
        sendBroadcast(i);
    }

    private void broadcastDone(boolean success, String msg) {
        Log.i(TAG, msg);
        toast("✓ " + msg);   // ✓ — always visible, even on other screens
        Intent i = new Intent(BROADCAST_DONE);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_SUCCESS, success);
        i.putExtra(EXTRA_MESSAGE, msg);
        sendBroadcast(i);
    }

    private void broadcastError(String msg) {
        Log.e(TAG, "ERROR: " + msg);
        toast("Install failed: " + (msg != null ? msg : "unknown error"));
        Intent i = new Intent(BROADCAST_ERROR);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_MESSAGE, msg);
        sendBroadcast(i);
    }

    // =========================================================================
    // NOTIFICATION
    // =========================================================================

    private void createNotificationChannel() {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL, "Installation", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        return new NotificationCompat.Builder(this, CHANNEL)
                .setContentTitle("PriDroid")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setOngoing(true)
                .build();
    }

    // =========================================================================
    // STATIC STARTERS
    // =========================================================================

    public static void startInstallInstance(Context ctx, String zipPath, String instanceName) {
        startInstallInstance(ctx, zipPath, instanceName, null);
    }

    /** @param extraInstallers GOG expansion installers to add after the game; null or empty for none. */
    public static void startInstallInstance(Context ctx, String zipPath, String instanceName,
                                            String[] extraInstallers) {
        Intent i = new Intent(ctx, InstallerService.class);
        i.putExtra(EXTRA_TASK, TASK_INSTALL_INSTANCE);
        i.putExtra(EXTRA_ZIP_PATH, zipPath);
        i.putExtra(EXTRA_INSTANCE_NAME, instanceName);
        if (extraInstallers != null && extraInstallers.length > 0)
            i.putExtra(EXTRA_EXTRA_INSTALLERS, extraInstallers);
        ctx.startForegroundService(i);
    }

    public static void startInstallDeps(Context ctx) {
        Intent i = new Intent(ctx, InstallerService.class);
        i.putExtra(EXTRA_TASK, TASK_INSTALL_DEPS);
        ctx.startForegroundService(i);
    }
}
