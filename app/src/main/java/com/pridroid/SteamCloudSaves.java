package com.pridroid;

import android.content.Context;
import android.util.Log;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.enums.ESteamRealm;
import in.dragonbra.javasteam.steam.handlers.steamcloud.AppFileChangeList;
import in.dragonbra.javasteam.steam.handlers.steamcloud.AppFileInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileDownloadInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileUploadBlockDetails;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileUploadInfo;
import in.dragonbra.javasteam.steam.handlers.steamcloud.HttpHeaders;
import in.dragonbra.javasteam.steam.handlers.steamcloud.SteamCloud;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Steam Cloud saves of Prison Architect (app 233450), whole-instance sync in both directions. There is
 * no per-file choice and NO cloud delete anywhere in this class; nothing local is deleted either.
 *
 * <p>Signs in through the shared {@link SteamLogin} (the remembered session, or the account typed on
 * the Steam screen with Steam Mobile approval), like {@link SteamDownloadSpike}, and reports through
 * the same {@link SteamDownloadSpike.Listener} ({@link SteamDownloadState}), so the Steam screen's
 * progress, log, Cancel and keep-alive service work unchanged.
 *
 * <p>Two modes, each starting with one changelist request ({@code SteamCloud.getAppFileListChange})
 * whose files are logged under {@link #TAG}:
 * <ul>
 *   <li>PULL: EVERY cloud file whose local copy differs (by the cloud's SHA-1) is fetched
 *       ({@code SteamCloud.clientFileDownload} + an HTTP GET of the blob), unwrapped (Steam serves a
 *       one-entry ZIP), checked against the SHA-1 and written into a SCRATCH folder that mirrors the
 *       local paths. Then the connection is closed. Placing the files into the instance, and the one
 *       question about names that already exist there, happens afterwards on the screen, with no Steam
 *       session to keep alive ({@link #peekPendingPull()});</li>
 *   <li>PUSH: every file under the instance's {@code saves/} and {@code campaign/} whose cloud copy
 *       differs is uploaded in one batch (the protocol RimDroid's SteamCloudSpike proved on JavaSteam
 *       1.8.0). New names go up silently; names the cloud already holds with other content are asked
 *       about ONCE ({@link Question}) before anything is sent.</li>
 * </ul>
 *
 * <p>Never logged: the account name, the SteamID, the token, the signed download/upload URLs.
 * Run on a background thread (blocks in the callback loop).
 */
public final class SteamCloudSaves implements Runnable, Cancellable {

    /** The tag of every cloud line in logcat, and so in launcher.log. */
    public static final String TAG = "PriDroid/SteamCloud";

    private static final int APP_ID = SteamDownloadSpike.APP_ID;
    /** Distinct from the downloader's 149, so a cloud job never kicks a download session off. */
    private static final int LOGIN_ID = 151;
    private static final int MAX_AUTH_ATTEMPTS = 3;
    private static final int MAX_RECONNECTS = 8;
    private static final int MAX_FETCH_ATTEMPTS = 4;
    private static final int MAX_UPLOAD_ATTEMPTS = 4;
    /** The local folders (under {@code .Prison Architect}) an upload takes, whole. */
    private static final String[] SAVE_FOLDERS = {"saves", "campaign"};

    /** Answers to the upload clash question. */
    public static final int PUSH_CANCEL = 0, PUSH_OVERWRITE = 1, PUSH_ONLY_NEW = 2;

    /**
     * The one upload question: these cloud files (local paths) would be overwritten with different
     * content. Answer PUSH_OVERWRITE / PUSH_ONLY_NEW / PUSH_CANCEL. Called on the worker thread.
     */
    public interface Question {
        CompletableFuture<Integer> askOverwrite(List<String> names);
    }

    /** One cloud file, in plain terms the screen can render without touching JavaSteam types. */
    public static final class CloudFile {
        /** Exactly what Steam calls it: path prefix + filename. Used as is for download and overwrite. */
        public final String cloudPath;
        /** Where it goes, relative to the instance's {@code .Prison Architect} folder. */
        public final String localPath;
        /** True when the cloud path did not say clearly where it belongs (kept as is, see {@link #mapToLocal}). */
        public final boolean ambiguous;
        public final long rawSize;
        public final long timestampMs;
        final byte[] sha1;

        CloudFile(String cloudPath, String localPath, boolean ambiguous, long rawSize, long timestampMs,
                  byte[] sha1) {
            this.cloudPath = cloudPath; this.localPath = localPath; this.ambiguous = ambiguous;
            this.rawSize = rawSize; this.timestampMs = timestampMs; this.sha1 = sha1;
        }
    }

    /** Files a PULL left in its scratch folder, waiting to be placed into {@link #instanceName}. */
    public static final class PendingPull {
        public final File scratchDir;
        public final String instanceName;
        PendingPull(File scratchDir, String instanceName) {
            this.scratchDir = scratchDir; this.instanceName = instanceName;
        }
    }

    // Process-wide results: the job outlives the Steam screen, which picks them up when it is back.
    private static PendingPull pendingPull;

    /**
     * The finished pull waiting to be placed, or null. It stays pending until the screen has placed
     * it ({@link #finishPendingPull}), so a screen that goes away mid-question loses nothing.
     */
    public static synchronized PendingPull peekPendingPull() { return pendingPull; }

    /** The pull is placed: forget it and delete its scratch folder. */
    public static void finishPendingPull(PendingPull p) {
        synchronized (SteamCloudSaves.class) { if (pendingPull == p) pendingPull = null; }
        if (p != null) deleteRecursive(p.scratchDir);
    }

    private static synchronized void setPendingPull(PendingPull p) {
        // A newer pull replaces one never placed; the old scratch copy is ours to drop.
        if (pendingPull != null && pendingPull != p) deleteRecursive(pendingPull.scratchDir);
        pendingPull = p;
    }

    private enum Mode { PULL, PUSH }

    private final SteamLogin login;
    private final SteamDownloadSpike.Listener listener;
    private final Mode mode;
    private final String instanceName;   // PULL/PUSH: the instance
    private final File userDataDir;      // PULL/PUSH: its .Prison Architect
    private final File scratchDir;       // PULL: where the downloads land first
    private final Question question;     // PUSH: the one overwrite question

    private SteamClient steamClient;
    private CallbackManager manager;
    private SteamUser steamUser;

    private volatile boolean running;
    private volatile boolean cancelled;
    private volatile boolean doneEmitted;
    private volatile boolean jobStarted;
    private volatile boolean jobCompleted;
    private int authAttempts;
    private int reconnects;

    private SteamCloudSaves(SteamLogin login, Mode mode, String instanceName, File userDataDir,
                            File scratchDir, Question question, SteamDownloadSpike.Listener listener) {
        this.login = login;
        this.mode = mode;
        this.instanceName = instanceName;
        this.userDataDir = userDataDir;
        this.scratchDir = scratchDir;
        this.question = question;
        this.listener = listener;
    }

    /**
     * Sign in and download every cloud file that differs from the instance's copy into a fresh scratch
     * folder for {@code instanceName}. The files reach the instance only when the screen places them.
     */
    public static SteamCloudSaves pull(Context context, SteamLogin login, String instanceName,
                                       SteamDownloadSpike.Listener listener) {
        File scratch = new File(context.getApplicationContext().getCacheDir(),
                "cloud_pull/" + java.util.UUID.randomUUID());
        File userData = new com.pridroid.game.GameInstance(instanceName).getUserDataDir();
        return new SteamCloudSaves(login, Mode.PULL, instanceName, userData, scratch, null, listener);
    }

    /**
     * Sign in and upload every save file of {@code instanceName} whose cloud copy differs. Names the
     * cloud holds with other content are asked about once through {@code question}.
     */
    public static SteamCloudSaves push(SteamLogin login, String instanceName, Question question,
                                       SteamDownloadSpike.Listener listener) {
        File userData = new com.pridroid.game.GameInstance(instanceName).getUserDataDir();
        return new SteamCloudSaves(login, Mode.PUSH, instanceName, userData, null, question, listener);
    }

    /**
     * Every file an upload takes, relative to {@code .Prison Architect} ("saves/Jail.prison",
     * "campaign/..."), sorted. All files of a save travel: .prison/.campaign, .png, .desc.
     */
    public static List<String> localSaveFiles(File userDataDir) {
        List<String> out = new ArrayList<>();
        for (String folder : SAVE_FOLDERS) collectFiles(new File(userDataDir, folder), folder, out);
        Collections.sort(out);
        return out;
    }

    /** Regular files under {@code dir}, as "prefix/name" paths (recursing into sub-folders). */
    public static void collectFiles(File dir, String prefix, List<String> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String rel = prefix.isEmpty() ? k.getName() : prefix + "/" + k.getName();
            if (k.isDirectory()) collectFiles(k, rel, out);
            else if (k.isFile()) out.add(rel);
        }
    }

    private void progress(String m) {
        Log.i(TAG, m);
        if (listener != null) listener.onProgress(m);
    }

    private void done(String m) {
        if (doneEmitted) return;
        doneEmitted = true;
        Log.i(TAG, "DONE: " + m);
        if (listener != null) listener.onDone(m);
    }

    @Override
    public void cancel() {
        cancelled = true;
        running = false;
        jobCompleted = true;   // stop the disconnect handler from reconnecting
        try { if (steamClient != null) steamClient.disconnect(); } catch (Throwable ignored) {}
        done("Cancelled.");
    }

    @Override
    public void run() {
        try {
            steamClient = new SteamClient();
            manager = new CallbackManager(steamClient);
            steamUser = steamClient.getHandler(SteamUser.class);

            manager.subscribe(ConnectedCallback.class, this::onConnected);
            manager.subscribe(DisconnectedCallback.class, this::onDisconnected);
            manager.subscribe(LoggedOnCallback.class, this::onLoggedOn);

            running = true;
            progress("Connecting to Steam...");
            steamClient.connect();
            while (running) {
                manager.runWaitCallbacks(1000L);
            }
            if (!doneEmitted) done("Stopped before finishing — please try again (connection lost).");
        } catch (Throwable t) {
            Log.e(TAG, "cloud job crashed", t);
            done("crash: " + t);
        } finally {
            // Never leave an orphaned SteamClient: its ktor thread dies uncaught on a later network
            // change and takes the whole app with it (the downloader's lesson).
            try { if (steamClient != null) steamClient.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private void onConnected(ConnectedCallback cb) {
        if (!login.isCurrent()) {
            done("Sign-in failed: " + login.signInAgain());
            running = false;
            return;
        }
        try {
            if (!login.hasToken()) {
                authAttempts++;
                progress("Connected. Authenticating with Steam...");
            } else {
                progress("Logging in with the Steam session...");
            }
            var details = login.logOnDetails(steamClient, listener, LOGIN_ID);
            if (!cancelled) steamUser.logOn(details);
        } catch (Throwable t) {
            // The CM connection dropped while the player was in Steam Mobile approving: ask again.
            boolean connectionDropped =
                    (t instanceof java.util.concurrent.CancellationException)
                            || (t.getCause() instanceof java.util.concurrent.CancellationException);
            if (connectionDropped && !cancelled && authAttempts < MAX_AUTH_ATTEMPTS) {
                progress("Sign-in interrupted by a connection drop — reconnecting and asking you to "
                        + "approve again (attempt " + authAttempts + "/" + MAX_AUTH_ATTEMPTS + ")…");
            } else {
                done("Steam sign-in failed: " + SteamLogin.authError(t));
                running = false;
            }
        }
    }

    private void onDisconnected(DisconnectedCallback cb) {
        Log.i(TAG, "Disconnected (userInitiated=" + cb.isUserInitiated() + ")");
        if (cb.isUserInitiated() || jobCompleted
                || (!login.hasToken() && authAttempts >= MAX_AUTH_ATTEMPTS)
                || ++reconnects > MAX_RECONNECTS) {
            running = false;
            if (!jobCompleted && !cb.isUserInitiated()) done("Connection lost.");
            return;
        }
        // A job already started keeps running across the reconnect (its CM requests retry on the new
        // connection), so jobStarted stays set and onLoggedOn cannot start a second one beside it.
        progress("Connection lost — reconnecting...");
        try { Thread.sleep(2000L); } catch (InterruptedException ignored) {}
        if (!running) return;
        steamClient.connect();   // → onConnected reuses this run's token (no re-approval)
    }

    private void onLoggedOn(LoggedOnCallback cb) {
        if (cb.getResult() != EResult.OK) {
            done("Sign-in failed: " + login.logonRejected(cb.getResult()));
            running = false;
            return;
        }
        if (cancelled) return;
        String message = login.logonSucceeded();
        if (message != null) progress(message);
        // Start the job exactly once: onLoggedOn fires again after every reconnect.
        synchronized (this) {
            if (jobStarted || jobCompleted) return;
            jobStarted = true;
        }
        new Thread(this::job, "pd-steam-cloud").start();
    }

    private void job() {
        try {
            progress("Logged on. Asking Steam Cloud for the files of app " + APP_ID + "...");
            SteamCloud cloud = steamClient.getHandler(SteamCloud.class);
            AppFileChangeList list = cloud.getAppFileListChange(APP_ID, 0L, ioScope())
                    .get(60, TimeUnit.SECONDS);
            List<CloudFile> files = describe(list);

            switch (mode) {
                case PULL:
                    pullFiles(cloud, files);
                    return;
                case PUSH:
                    pushFiles(cloud, files);
                    return;
            }
        } catch (Throwable t) {
            Log.e(TAG, "cloud job failed", t);
            jobCompleted = true;
            done("Steam Cloud request failed: " + t);
        } finally {
            running = false;   // one-shot: end the callback loop either way
        }
    }

    /**
     * Turn the changelist into {@link CloudFile}s and log ALL of it under {@link #TAG}: the path
     * prefixes, then one line per file (cloud path, local path, size, timestamp, persist state, platforms).
     * This is how a first real run shows what Prison Architect keeps in the cloud.
     */
    private List<CloudFile> describe(AppFileChangeList list) {
        List<String> prefixes = list.getPathPrefixes();
        List<AppFileInfo> infos = list.getFiles();
        Log.i(TAG, "LISTING app " + APP_ID + ": changelist #" + list.getCurrentChangeNumber()
                + ", " + infos.size() + " file(s), " + prefixes.size() + " path prefix(es)");
        for (int i = 0; i < prefixes.size(); i++) Log.i(TAG, "LISTING prefix[" + i + "] = \"" + prefixes.get(i) + "\"");

        List<CloudFile> out = new ArrayList<>();
        long total = 0;
        int ambiguous = 0;
        for (int i = 0; i < infos.size(); i++) {
            AppFileInfo f = infos.get(i);
            int pi = f.getPathPrefixIndex();
            String prefix = (pi >= 0 && pi < prefixes.size()) ? prefixes.get(pi) : "";
            String cloudPath = prefix + f.getFilename();
            Mapping m = mapToLocal(cloudPath);
            long ts = f.getTimestamp() == null ? 0L : f.getTimestamp().getTime();
            out.add(new CloudFile(cloudPath, m.rel, m.ambiguous, f.getRawFileSize(), ts, f.getShaFile()));
            total += f.getRawFileSize();
            if (m.ambiguous) ambiguous++;
            Log.i(TAG, String.format(Locale.ROOT,
                    "LISTING [%d] cloud=\"%s\" prefix#%d -> local=\".Prison Architect/%s\"%s  %,d B  %s  persist=%s platforms=0x%x",
                    i, cloudPath, pi, m.rel, m.ambiguous ? " (AMBIGUOUS, kept the cloud path)" : "",
                    f.getRawFileSize(), ts == 0 ? "?" : iso(ts), f.getPersistState(), f.getPlatformsToSync()));
        }
        Log.i(TAG, String.format(Locale.ROOT, "LISTING total: %d file(s), %,d B, %d with an ambiguous path",
                infos.size(), total, ambiguous));
        progress("Steam Cloud: " + infos.size() + " file(s), " + String.format(Locale.ROOT, "%,d", total)
                + " bytes" + (ambiguous > 0 ? (" (" + ambiguous + " with an unclear folder, kept as named)") : "")
                + ".");
        return out;
    }

    /**
     * Fetch EVERY cloud file that differs from the instance's copy into the scratch folder, then hand
     * them to the screen to place. Identical files (by the cloud's SHA-1) are skipped unfetched.
     */
    private void pullFiles(SteamCloud cloud, List<CloudFile> files) {
        if (files.isEmpty()) {
            jobCompleted = true;
            done("Steam Cloud holds no files for Prison Architect.");
            return;
        }
        if (!scratchDir.isDirectory() && !scratchDir.mkdirs()) {
            jobCompleted = true;
            done("Cannot create the temporary folder " + scratchDir);
            return;
        }
        int ok = 0, same = 0, failed = 0;
        for (int i = 0; i < files.size() && running; i++) {
            CloudFile f = files.get(i);
            if (listener != null) listener.onPercent(i * 100 / files.size());
            // Already byte-for-byte here? The cloud's SHA-1 says so before any bandwidth is spent,
            // and the name-clash question stays for real differences.
            if (sameContent(new File(userDataDir, f.localPath), f.sha1)) {
                Log.i(TAG, "PULL skipped (same content): " + f.localPath + "  " + size(f.rawSize));
                progress("Unchanged, skipping: " + f.localPath);
                same++;
                continue;
            }
            byte[] raw = fetchAndDecode(cloud, f);
            if (raw == null) {   // fetchAndDecode said why
                Log.i(TAG, "PULL failed: " + f.localPath);
                failed++;
                continue;
            }
            File dest = new File(scratchDir, f.localPath);
            File parent = dest.getParentFile();
            if (parent != null && !parent.isDirectory()) //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            try (java.io.FileOutputStream os = new java.io.FileOutputStream(dest)) {
                os.write(raw);
            } catch (Throwable t) {
                Log.w(TAG, "PULL failed (write): " + f.localPath + ": " + t);
                failed++;
                continue;
            }
            // Keep the cloud's own date on the copy that is placed.
            if (f.timestampMs > 0) //noinspection ResultOfMethodCallIgnored
                dest.setLastModified(f.timestampMs);
            ok++;
            Log.i(TAG, "PULL downloaded: " + f.localPath + "  " + size(raw.length));
            progress("Downloaded: " + f.localPath + " (" + size(raw.length) + ")");
        }
        jobCompleted = true;
        if (cancelled) { deleteRecursive(scratchDir); return; }
        if (listener != null) listener.onPercent(100);
        if (ok > 0) setPendingPull(new PendingPull(scratchDir, instanceName));
        else deleteRecursive(scratchDir);
        Log.i(TAG, "PULL result: " + ok + " downloaded, " + same + " same, " + failed + " failed");
        done("Downloaded " + ok + " file(s)"
                + (same > 0 ? (", " + same + " already the same here") : "")
                + (failed > 0 ? (", " + failed + " failed") : "")
                + ". Disconnected from Steam.");
    }

    // ---- upload ----

    /** One local file to send, with the cloud path it goes to. */
    private static final class Upload {
        final File file;
        final String rel;          // relative to .Prison Architect
        final String cloudPath;    // exactly what beginFileUpload/commitFileUpload get
        final boolean replaces;    // the cloud already holds this name (with other content)
        Upload(File file, String rel, String cloudPath, boolean replaces) {
            this.file = file; this.rel = rel; this.cloudPath = cloudPath; this.replaces = replaces;
        }
    }

    /**
     * Upload every save file of the instance whose cloud copy differs. A name the cloud already holds
     * keeps ITS cloud path (so the PC sees the same file change); a new name gets the root the listing
     * uses for that folder ({@link #cloudRootFor}). Different content under an existing name is asked
     * about once; new names need no question. Nothing is ever deleted in the cloud.
     */
    private void pushFiles(SteamCloud cloud, List<CloudFile> files) {
        List<String> rels = localSaveFiles(userDataDir);
        if (rels.isEmpty()) {
            jobCompleted = true;
            done("No saves in this instance: nothing to upload.");
            return;
        }
        // Match by local path, ignoring case: the PC's file system does, Android's does not.
        java.util.Map<String, CloudFile> inCloud = new java.util.HashMap<>();
        for (CloudFile f : files) inCloud.put(f.localPath.toLowerCase(Locale.ROOT), f);

        List<Upload> fresh = new ArrayList<>(), changed = new ArrayList<>();
        int same = 0;
        for (String rel : rels) {
            File local = new File(userDataDir, rel);
            CloudFile cf = inCloud.get(rel.toLowerCase(Locale.ROOT));
            if (cf != null && sameContent(local, cf.sha1)) {
                Log.i(TAG, "UPLOAD skipped (same content): " + cf.cloudPath + "  " + size(local.length()));
                same++;
                continue;
            }
            if (cf != null) changed.add(new Upload(local, rel, cf.cloudPath, true));
            else fresh.add(new Upload(local, rel, cloudRootFor(rel, files) + rel, false));
        }
        if (same > 0) progress(same + " file(s) already match the cloud: skipping them.");
        if (fresh.isEmpty() && changed.isEmpty()) {
            jobCompleted = true;
            done("Nothing to upload: all " + same + " file(s) already match the cloud.");
            return;
        }

        if (!changed.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (Upload u : changed) names.add(u.rel);
            progress(changed.size() + " file(s) differ from the cloud copy: waiting for your answer…");
            int answer;
            try {
                answer = question == null ? PUSH_CANCEL
                        : question.askOverwrite(names).get(10, TimeUnit.MINUTES);
            } catch (Throwable t) {
                Log.w(TAG, "no answer to the overwrite question: " + t);
                answer = PUSH_CANCEL;
            }
            if (cancelled) return;
            Log.i(TAG, "UPLOAD answer: " + (answer == PUSH_OVERWRITE ? "overwrite"
                    : answer == PUSH_ONLY_NEW ? "only new" : "cancel"));
            if (answer == PUSH_CANCEL) {
                jobCompleted = true;
                done("Upload cancelled: nothing was sent.");
                return;
            }
            if (answer == PUSH_ONLY_NEW) {
                for (Upload u : changed)
                    Log.i(TAG, "UPLOAD skipped (kept the cloud copy): " + u.cloudPath + "  " + size(u.file.length()));
                changed.clear();
                if (fresh.isEmpty()) {
                    jobCompleted = true;
                    done("Nothing new to upload: every save is already in the cloud.");
                    return;
                }
            }
        }
        List<Upload> ups = new ArrayList<>(fresh);
        ups.addAll(changed);
        uploadBatch(cloud, ups, same);
    }

    /**
     * Where a NEW file goes in the cloud: the root (everything before the local path) that the listing
     * shows for files of the same top folder, else for any file, else none — i.e. "saves/x.prison",
     * the path the game writes through the Steam Cloud API. For an Auto-Cloud layout the root is the
     * tokened PC folder ("%WinAppDataLocal%Introversion/Prison Architect/"), as RimDroid's prefix.
     */
    static String cloudRootFor(String rel, List<CloudFile> files) {
        String top = rel.contains("/") ? rel.substring(0, rel.indexOf('/') + 1).toLowerCase(Locale.ROOT) : "";
        String any = null;
        for (CloudFile f : files) {
            if (f.ambiguous) continue;
            String cp = f.cloudPath.replace('\\', '/').toLowerCase(Locale.ROOT);
            String lp = f.localPath.toLowerCase(Locale.ROOT);
            if (!cp.endsWith(lp)) continue;
            String root = f.cloudPath.substring(0, cp.length() - lp.length());
            if (!root.isEmpty() && "/\\%".indexOf(root.charAt(root.length() - 1)) < 0) continue;   // not a boundary
            if (!top.isEmpty() && lp.startsWith(top)) return root;
            if (any == null) any = root;
        }
        return any != null ? any : "";
    }

    /**
     * Send the files in ONE batch, the protocol RimDroid's SteamCloudSpike proved: open the batch, then
     * per file declare name/sizes/SHA-1 and PUT the blocks Steam asks for, then commit the file; close
     * the batch in a finally. The payload is built the way the cloud hands files back: a one-entry ZIP,
     * {@code fileSize} = the archive, {@code rawFileSize} = the real file.
     */
    private void uploadBatch(SteamCloud cloud, List<Upload> ups, int same) {
        long batchId = 0;
        int created = 0, replaced = 0, failed = 0;
        try {
            List<String> names = new ArrayList<>();
            for (Upload u : ups) names.add(u.cloudPath);
            progress("Opening an upload batch for " + ups.size() + " file(s)…");
            batchId = cloud.beginAppUploadBatch(
                            APP_ID, "PriDroid", names, new ArrayList<>(),   // nothing to delete, ever
                            steamClient.getSteamID().convertToUInt64(),       // clientId (any stable id)
                            0L,                                               // appBuildId: not tracked
                            ioScope())
                    .get(60, TimeUnit.SECONDS)
                    .getBatchID();
            Log.i(TAG, "UPLOAD batch id=" + batchId + ", " + ups.size() + " file(s)");

            for (int i = 0; i < ups.size(); i++) {
                if (!running) break;
                Upload u = ups.get(i);
                if (listener != null) listener.onPercent(i * 100 / ups.size());
                if (uploadOne(cloud, u, batchId)) {
                    if (u.replaces) replaced++; else created++;
                } else {
                    failed++;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "upload batch failed", t);
            progress("Upload batch error: " + t);
            failed = ups.size() - created - replaced;
        } finally {
            if (batchId != 0) {
                try {
                    // Always OK, as in RimDroid's proven run: each file already committed its own result.
                    cloud.completeAppUploadBatch(APP_ID, batchId, EResult.OK, ioScope())
                            .get(60, TimeUnit.SECONDS);
                    Log.i(TAG, "UPLOAD batch id=" + batchId + " completed");
                } catch (Throwable t) {
                    Log.w(TAG, "completeAppUploadBatch: " + t);
                }
            }
            Log.i(TAG, "UPLOAD result: " + created + " created, " + replaced + " replaced, "
                    + same + " same, " + failed + " failed");
            jobCompleted = true;
            if (listener != null) listener.onPercent(100);
            done("Uploaded " + (created + replaced) + " file(s)"
                    + " (" + created + " new, " + replaced + " replaced)"
                    + (same > 0 ? (", " + same + " already the same") : "")
                    + (failed > 0 ? (", " + failed + " failed") : "") + "."
                    + (created + replaced > 0 ? " Steam on the PC picks them up at its next sync." : ""));
        }
    }

    /** Send one file: a fresh set of block URLs per attempt (they are one-shot), then commit. */
    private boolean uploadOne(SteamCloud cloud, Upload u, long batchId) {
        String what = u.replaces ? "replaced" : "created";
        try {
            byte[] raw = readFile(u.file);
            byte[] zip = zipSingleEntry(raw);
            byte[] sha = java.security.MessageDigest.getInstance("SHA-1").digest(raw);
            progress((u.replaces ? "Replacing " : "Creating ") + u.rel + " (" + size(raw.length) + ")…");
            boolean sent = false;
            for (int attempt = 1; attempt <= MAX_UPLOAD_ATTEMPTS && !sent && running; attempt++) {
                if (attempt > 1) {
                    progress("Retrying " + u.rel + " (" + attempt + "/" + MAX_UPLOAD_ATTEMPTS + ")…");
                    try { Thread.sleep(1500L); } catch (InterruptedException ignored) {}
                }
                try {
                    FileUploadInfo up = cloud.beginFileUpload(
                                    APP_ID, zip.length, raw.length, sha, new java.util.Date(u.file.lastModified()),
                                    u.cloudPath,
                                    -1,                                   // platformsToSync = all
                                    steamClient.getCellID() == null ? 0 : steamClient.getCellID(),
                                    false,                                // canEncrypt: keep the payload plain
                                    false,                                // isSharedFile
                                    null,                                 // deprecatedRealm
                                    batchId, ioScope())
                            .get(60, TimeUnit.SECONDS);
                    sent = putBlocks(up, zip);
                } catch (Throwable t) {
                    Log.w(TAG, "upload attempt " + attempt + " for " + u.rel + " failed: " + t);
                }
            }
            boolean committed = cloud.commitFileUpload(sent, APP_ID, sha, u.cloudPath, ioScope())
                    .get(60, TimeUnit.SECONDS);
            if (sent && committed) {
                Log.i(TAG, "UPLOAD " + what + ": " + u.cloudPath + "  " + size(raw.length)
                        + " (" + size(zip.length) + " zipped)");
                progress("Sent: " + u.rel);
                return true;
            }
            Log.i(TAG, "UPLOAD failed: " + u.cloudPath + " (sent=" + sent + " committed=" + committed + ")");
            progress("FAILED " + u.rel);
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "UPLOAD failed: " + u.cloudPath + ": " + t);
            progress("FAILED " + u.rel + ": " + t);
            return false;
        }
    }

    /** PUT/POST every block Steam asked for. False on the first block that does not take. */
    private boolean putBlocks(FileUploadInfo up, byte[] payload) {
        List<FileUploadBlockDetails> blocks = up.getBlockRequests();
        if (blocks == null || blocks.isEmpty()) {
            Log.w(TAG, "no upload blocks returned");
            return false;
        }
        for (int i = 0; i < blocks.size(); i++) {
            FileUploadBlockDetails b = blocks.get(i);
            String url = (b.getUseHttps() ? "https://" : "http://") + b.getUrlHost() + b.getUrlPath();
            // Steam either supplies the body itself, or wants a slice of our payload.
            byte[] body = (b.getExplicitBodyData() != null && b.getExplicitBodyData().length > 0)
                    ? b.getExplicitBodyData()
                    : java.util.Arrays.copyOfRange(payload, (int) b.getBlockOffset(),
                            Math.min(payload.length, (int) b.getBlockOffset() + b.getBlockLength()));
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setRequestMethod(httpMethodName(b.getHttpMethod()));
                c.setDoOutput(true);
                c.setConnectTimeout(30000);
                c.setReadTimeout(120000);
                c.setFixedLengthStreamingMode(body.length);
                if (b.getRequestHeaders() != null)
                    for (HttpHeaders h : b.getRequestHeaders()) c.setRequestProperty(h.getName(), h.getValue());
                try (java.io.OutputStream os = c.getOutputStream()) { os.write(body); }
                int code = c.getResponseCode();
                c.disconnect();
                // The host only: the path carries a signature that must not end up in a log.
                Log.i(TAG, "block " + (i + 1) + "/" + blocks.size() + " " + body.length + " B -> "
                        + b.getUrlHost() + " HTTP " + code);
                if (code / 100 != 2) return false;
            } catch (Throwable t) {
                Log.w(TAG, "block " + (i + 1) + " failed: " + t);
                return false;
            }
        }
        return true;
    }

    /** EHTTPMethod (SteamKit ordering) to the verb HttpURLConnection needs. */
    private static String httpMethodName(int m) {
        switch (m) {
            case 1: return "GET";
            case 2: return "HEAD";
            case 3: return "POST";
            case 5: return "DELETE";
            case 6: return "OPTIONS";
            default: return "PUT";   // 4, and the sane default for a block upload
        }
    }

    /** Wrap the bytes like the cloud does: one ZIP entry (its name is irrelevant). */
    private static byte[] zipSingleEntry(byte[] raw) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(raw.length / 8 + 1024);
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(bos)) {
            zos.setLevel(9);
            zos.putNextEntry(new java.util.zip.ZipEntry("z"));
            zos.write(raw);
            zos.closeEntry();
        }
        return bos.toByteArray();
    }

    private static byte[] readFile(File f) throws java.io.IOException {
        byte[] out = new byte[(int) f.length()];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(f))) {
            in.readFully(out);
        }
        return out;
    }

    // ---- cloud path → local path ----

    /** Where one cloud file goes, relative to {@code .Prison Architect}. */
    static final class Mapping {
        final String rel;
        final boolean ambiguous;
        Mapping(String rel, boolean ambiguous) { this.rel = rel; this.ambiguous = ambiguous; }
    }

    /**
     * Map a cloud path to a path under the instance's {@code .Prison Architect} folder.
     * <ul>
     *   <li>A path with a Steam root token ({@code %WinAppDataLocal%}, {@code %LinuxHome%}, ...) is an
     *       Auto-Cloud path: everything up to and including the "Prison Architect/" folder (Windows
     *       {@code Introversion/Prison Architect/}, Linux {@code .Prison Architect/}) is the game's user
     *       folder on that PC, the rest is the same path here.</li>
     *   <li>A path without a token (the game wrote it through the Steam Cloud API, root 0) is already
     *       relative to the game's user folder, e.g. {@code saves/x.prison}.</li>
     *   <li>A tokened path with no "Prison Architect/" in it is AMBIGUOUS: it is kept as named
     *       (minus the token) under {@code .Prison Architect}, and logged as such.</li>
     * </ul>
     * Backslashes become slashes; empty, "." and ".." segments never leave the target folder.
     */
    static Mapping mapToLocal(String cloudPath) {
        String p = cloudPath.replace('\\', '/');
        boolean tokened = false;
        if (p.startsWith("%")) {
            int end = p.indexOf('%', 1);
            if (end > 0) { p = p.substring(end + 1); tokened = true; }
        }
        boolean ambiguous = false;
        int at = p.toLowerCase(Locale.ROOT).lastIndexOf("prison architect/");
        if (at >= 0) {
            p = p.substring(at + "prison architect/".length());
        } else if (tokened) {
            ambiguous = true;
        }
        StringBuilder rel = new StringBuilder();
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) seg = "_";
            if (rel.length() > 0) rel.append('/');
            rel.append(seg);
        }
        if (rel.length() == 0) {
            rel.append("cloud-file");
            ambiguous = true;
        }
        return new Mapping(rel.toString(), ambiguous);
    }

    // ---- download ----

    /**
     * Fetch one cloud file and unwrap it (Steam serves a one-entry ZIP; plain bytes when the sizes
     * already match), then check the SHA-1 the changelist gave. Null on any failure, said in the log:
     * a file that does not match its SHA-1 is never written. Each attempt asks for a FRESH download
     * URL, since the signed blob URL is short-lived and mobile networks drop mid-transfer.
     */
    private byte[] fetchAndDecode(SteamCloud cloud, CloudFile f) {
        byte[] wire = null;
        FileDownloadInfo info = null;
        for (int attempt = 1; attempt <= MAX_FETCH_ATTEMPTS && wire == null && running; attempt++) {
            try {
                if (attempt > 1) progress("Retrying " + f.localPath + " (" + attempt + "/" + MAX_FETCH_ATTEMPTS + ")…");
                info = cloud.clientFileDownload(APP_ID, f.cloudPath, ESteamRealm.SteamGlobal, false, ioScope())
                        .get(60, TimeUnit.SECONDS);
                // The host only: the path carries a signature that must not end up in a log.
                Log.i(TAG, "download " + f.localPath + ": host=" + info.getUrlHost()
                        + " encrypted=" + info.getEncrypted() + " fileSize=" + info.getFileSize()
                        + " rawFileSize=" + info.getRawFileSize());
                String url = (info.getUseHttps() ? "https://" : "http://") + info.getUrlHost() + info.getUrlPath();
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(30000);
                conn.setReadTimeout(60000);
                if (info.getRequestHeaders() != null)
                    for (HttpHeaders h : info.getRequestHeaders()) conn.setRequestProperty(h.getName(), h.getValue());
                int code = conn.getResponseCode();
                if (code != 200) {
                    Log.w(TAG, "attempt " + attempt + ": HTTP " + code);
                    conn.disconnect();
                    Thread.sleep(1500L);
                    continue;
                }
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(Math.max(1024, info.getFileSize()));
                try (java.io.InputStream in = conn.getInputStream()) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
                } finally {
                    conn.disconnect();
                }
                byte[] got = bos.toByteArray();
                if (info.getFileSize() > 0 && got.length < info.getFileSize()) {
                    Log.w(TAG, "attempt " + attempt + ": short read " + got.length + "/" + info.getFileSize());
                    Thread.sleep(1500L);
                    continue;
                }
                wire = got;
            } catch (Throwable t) {
                Log.w(TAG, "attempt " + attempt + " failed: " + t);
                if (attempt < MAX_FETCH_ATTEMPTS) {
                    try { Thread.sleep(1500L); } catch (InterruptedException ignored) {}
                }
            }
        }
        if (wire == null || info == null) {
            if (running) progress("FAILED " + f.localPath + ": no complete download after " + MAX_FETCH_ATTEMPTS + " attempts.");
            return null;
        }
        if (info.getEncrypted()) {
            progress("FAILED " + f.localPath + ": the cloud copy is encrypted; skipping.");
            return null;
        }
        byte[] raw = unwrap(wire, (int) f.rawSize);
        if (raw == null) {
            progress("FAILED " + f.localPath + ": could not unpack the download.");
            return null;
        }
        if (f.sha1 != null && f.sha1.length > 0) {
            try {
                byte[] sha = java.security.MessageDigest.getInstance("SHA-1").digest(raw);
                if (!java.util.Arrays.equals(sha, f.sha1)) {
                    progress("FAILED " + f.localPath + ": SHA-1 mismatch; not written.");
                    return null;
                }
            } catch (java.security.NoSuchAlgorithmException e) {
                Log.w(TAG, "no SHA-1: " + e);
            }
        }
        return raw;
    }

    /** Plain when the sizes already match; else the first entry of a ZIP ("PK\3\4"); else zlib. */
    private static byte[] unwrap(byte[] wire, int rawSize) {
        if (wire.length == rawSize) return wire;
        boolean zip = wire.length >= 4 && wire[0] == 0x50 && wire[1] == 0x4b && wire[2] == 0x03 && wire[3] == 0x04;
        try {
            if (zip) {
                try (java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(
                        new java.io.ByteArrayInputStream(wire))) {
                    if (zin.getNextEntry() == null) return null;
                    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.max(1024, rawSize));
                    byte[] buf = new byte[1 << 16];
                    int m;
                    while ((m = zin.read(buf)) != -1) out.write(buf, 0, m);
                    return out.toByteArray();
                }
            }
            java.util.zip.Inflater inf = new java.util.zip.Inflater();
            try {
                inf.setInput(wire);
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.max(1024, rawSize));
                byte[] buf = new byte[1 << 16];
                while (!inf.finished()) {
                    int m = inf.inflate(buf);
                    if (m == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                    out.write(buf, 0, m);
                }
                return inf.finished() ? out.toByteArray() : null;
            } finally {
                inf.end();
            }
        } catch (Throwable t) {
            Log.w(TAG, "unwrap failed: " + t);
            return null;
        }
    }

    // ---- helpers ----

    /** Is this local file byte-for-byte the cloud copy? False whenever that cannot be told for sure. */
    static boolean sameContent(File local, byte[] cloudSha1) {
        if (local == null || !local.isFile() || cloudSha1 == null || cloudSha1.length == 0) return false;
        try (java.io.FileInputStream in = new java.io.FileInputStream(local)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            return java.util.Arrays.equals(md.digest(), cloudSha1);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Deletes our own scratch folder (never anything in an instance). */
    public static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String size(long bytes) {
        return String.format(Locale.ROOT, "%,d B", bytes);
    }

    private static String iso(long ms) {
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT);
        return fmt.format(new java.util.Date(ms));
    }

    private static kotlinx.coroutines.CoroutineScope ioScope() {
        return kotlinx.coroutines.CoroutineScopeKt.CoroutineScope(kotlinx.coroutines.Dispatchers.getIO());
    }
}
