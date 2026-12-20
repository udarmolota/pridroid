package com.pridroid;

import android.content.Context;
import android.util.Log;

import in.dragonbra.javasteam.enums.EDepotFileFlag;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.cdn.Client;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.steam.handlers.steamapps.License;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSProductInfo;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest;
import in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.DepotKeyCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.LicenseListCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSTokensCallback;
import in.dragonbra.javasteam.steam.handlers.steamcontent.CDNAuthToken;
import in.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.types.AsyncJobMultiple;
import in.dragonbra.javasteam.types.ChunkData;
import in.dragonbra.javasteam.types.DepotManifest;
import in.dragonbra.javasteam.types.FileData;
import in.dragonbra.javasteam.types.KeyValue;

import com.pridroid.game.GameInstanceManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import kotlinx.coroutines.Deferred;
import kotlinx.coroutines.GlobalScope;

/**
 * The Steam side of PriDroid: sign in, read the account's licences, and download the Steam (Linux
 * 64-bit) build of Prison Architect into a new instance. Ported from ValDroid's downloader; the
 * RimWorld-era version this replaces (pinned 1.5 manifests, DLC zips, logged-in Workshop mode) is gone.
 *
 * <p>Two modes, one sign-in path:
 * <ul>
 *   <li>{@link #signIn} - log on (a saved session, or the password approved in Steam Mobile / a Steam
 *       Guard code, see {@link SteamLogin}), read which of Prison Architect and its DLC the account
 *       owns, store the DLC list (SteamOwnedDlc) and log off. With "Remember" the session is saved.</li>
 *   <li>the constructor - the same, then download app {@value #APP_ID}: the Linux 64-bit game depot
 *       ({@value #LINUX_DEPOT}, about 525 MB) at the newest public manifest, plus any Linux depot
 *       of an owned DLC that PICS lists under the base app (its "dlcappid"). Every depot PICS shows is
 *       logged, so a real run tells whether DLC have depots of their own at all.</li>
 * </ul>
 *
 * <p>Where the files go, as in RimDroid: the depots download into a staging folder in the app's own
 * storage (files/steam_staging/233453_&lt;build&gt;), are packed into
 * /Download/PriDroid/prison_architect_steam_&lt;build&gt;.zip (written as .part, renamed when complete),
 * the staging folder goes, and the instance is installed from that zip by the same code a zip picked
 * by hand goes through (InstallerService.installFromZip). The zip stays as the player's pristine copy:
 * a later download of the same build skips straight to installing from it.
 *
 * <p>Resume: a per-depot list of fully written files in the staging folder lets the next run of the
 * same build skip them, whatever instance name it is given; files already there with the manifest's
 * SHA-1 are kept too. Staging folders of older builds are dropped, since only the newest public build
 * is ever downloaded. No instance folder exists until the install, so nothing half-done shows up in
 * the launcher.
 *
 * <p>Chunks are fetched by our own small worker pool instead of JavaSteam's DepotDownloader, which
 * pre-allocates every file and buffers chunks in parallel and ran out of heap on multi-GB games in
 * ValDroid. The CM connection is re-established on a drop (the Steam Mobile approval excursion is the
 * usual cause) and the download retried up to {@link #MAX_DOWNLOAD_ATTEMPTS} times.
 *
 * <p>Never logged: the password, the refresh token, the SteamID. Run on a BACKGROUND thread.
 */
public class SteamDownloadSpike implements Runnable, Cancellable {

    private static final String TAG = "PriDroid/SteamDL";

    /** Prison Architect on Steam. */
    public static final int APP_ID = 233450;
    /** Its Linux 64-bit game depot (DepotDownloader -app 233450 -os linux -osarch 64 fetches only this). */
    public static final int LINUX_DEPOT = 233453;

    private static final int MAX_DOWNLOAD_ATTEMPTS = 3;
    /** Re-tries of the INITIAL sign-in if the CM connection drops mid-approval (Steam-Mobile excursion). */
    private static final int MAX_AUTH_ATTEMPTS = 3;
    /** Reconnects of one operation in all, so a connection that never holds cannot loop forever. */
    private static final int MAX_RECONNECTS = 8;

    public interface Listener {
        /** Steam Guard code prompt (only if the account is not approved via the Steam Mobile push). */
        CompletableFuture<String> requestSteamGuardCode(boolean previousWrong, String email);
        /** Human-readable progress line for an on-screen status view (NOT a toast). */
        void onProgress(String message);
        /** Overall progress 0..100 (for a determinate progress bar). */
        default void onPercent(int percent) {}
        /** Terminal message (success or error). */
        void onDone(String message);
    }

    // Chunks in flight. The wall clock of a depot download is CDN round-trips, not disk or CPU, so a
    // dozen requests at once multiplies throughput; memory stays at one chunk buffer per worker.
    private static final int MAX_WORKERS = 12;
    /** Steam's CDN edge nodes 503 under load; retry patiently on another server rather than fail. */
    private static final int MAX_CHUNK_TRIES = 30;

    private final Context appCtx;
    private final SteamLogin login;
    private final boolean signInOnly;
    private final String instanceName;   // GAME mode: the instance installed from the zip
    private final Listener listener;

    private SteamClient steamClient;
    private CallbackManager manager;
    private SteamUser steamUser;
    private List<License> licenseList;

    private volatile boolean running;
    private volatile Thread workerThread;          // the job thread (interrupted on cancel)
    private volatile boolean cancelled;
    private volatile boolean doneEmitted;          // ensure exactly one terminal onDone
    private volatile boolean jobStarted;           // a job is queued/running this connection
    private volatile boolean jobInProgress;
    private volatile boolean jobCompleted;         // succeeded or gave up for good — stop everything
    private volatile Throwable lastError;
    /** Steam build id of the public branch being downloaded (for the log). */
    private volatile long buildId;
    private int attempts;
    private int authAttempts;
    private int reconnects;

    /** GAME mode: download Prison Architect, save it as a zip in /Download/PriDroid, install &lt;name&gt; from it. */
    public SteamDownloadSpike(Context context, SteamLogin login, String instanceName, Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.login = login;
        this.signInOnly = false;
        this.instanceName = instanceName;
        this.listener = listener;
    }

    private SteamDownloadSpike(Context context, SteamLogin login, Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.login = login;
        this.signInOnly = true;
        this.instanceName = null;
        this.listener = listener;
    }

    /** SIGN-IN mode: log on, refresh the owned-DLC list (and save the session with "Remember"). */
    public static SteamDownloadSpike signIn(Context context, SteamLogin login, Listener listener) {
        return new SteamDownloadSpike(context, login, listener);
    }

    private void progress(String m) {
        Log.i(TAG, m);
        if (listener != null) listener.onProgress(m);
    }

    private void done(String m) {
        if (doneEmitted) return;     // exactly one terminal message (cancel + a late retry-finish can race)
        doneEmitted = true;
        Log.i(TAG, "DONE: " + m);
        if (listener != null) listener.onDone(m);
    }

    /** {@link Cancellable}: stop — break the blocking waits and the CM loop. */
    @Override
    public void cancel() {
        cancelled = true;
        running = false;
        jobCompleted = true;                 // prevent the disconnect handler from reconnecting/retrying
        Thread w = workerThread;
        if (w != null) w.interrupt();
        try { if (steamClient != null) steamClient.disconnect(); } catch (Throwable ignored) {}
        done(signInOnly ? "Sign-in cancelled." : "Download cancelled.");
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
            manager.subscribe(LicenseListCallback.class, this::onLicenseList);

            running = true;
            if (!signInOnly)
                progress("Tip: stay on ONE network (Wi-Fi or mobile) until the download finishes — "
                        + "switching mid-download can drop the sign-in.");
            progress("Connecting to Steam...");
            steamClient.connect();
            while (running) {
                manager.runWaitCallbacks(1000L);
            }
            // The download is in, and packing + installing need no Steam: a connection drop during
            // them ends the loop above, so wait for the job here rather than report it as stopped.
            Thread job = workerThread;
            if (job != null && jobCompleted && !cancelled && job != Thread.currentThread()) {
                try { job.join(); } catch (InterruptedException ignored) { }
            }
            // Safety net: never leave the UI stuck in "busy" if the loop ended without a result.
            if (!doneEmitted) done("Stopped before finishing — please try again (connection lost).");
        } catch (Throwable t) {
            Log.e(TAG, "SteamDownloadSpike crashed", t);
            done("crash: " + t);
        } finally {
            // ALWAYS tear the connection down on the way out: an orphaned SteamClient keeps a ktor
            // reader thread whose socket dies on the next network change and throws an UNCAUGHT
            // exception on its own thread, which takes the whole app down.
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
            var details = login.logOnDetails(steamClient, listener, 149);
            if (!cancelled) steamUser.logOn(details);
        } catch (Throwable t) {
            // A CancellationException here = the CM connection DROPPED while we waited for the Steam
            // Mobile approval (the player switched to the Steam app to approve), not a real auth
            // failure. Keep `running` so onDisconnected reconnects and asks again, up to MAX_AUTH_ATTEMPTS.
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
        if (cb.isUserInitiated() || jobCompleted || attempts >= MAX_DOWNLOAD_ATTEMPTS
                || (!login.hasToken() && authAttempts >= MAX_AUTH_ATTEMPTS)
                || ++reconnects > MAX_RECONNECTS) {
            running = false;
            if (!jobCompleted && !cb.isUserInitiated()) {
                done("Connection lost; gave up after " + attempts + " attempt(s). "
                        + (lastError != null ? describe(lastError) : ""));
            }
            return;
        }
        // Transient drop — reconnect and let onLicenseList start the job again.
        progress("Connection lost — reconnecting (attempt " + (attempts + 1) + ")...");
        jobStarted = false;
        try { Thread.sleep(2000L); } catch (InterruptedException ignored) {}
        if (!running) return;   // cancelled while waiting to reconnect
        steamClient.connect();   // → onConnected reuses the token from this run (no re-approval)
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
        progress("Logged on. Waiting for the licence list...");
    }

    private void onLicenseList(LicenseListCallback cb) {
        if (cb.getResult() != EResult.OK) {
            done("Licence list failed: " + cb.getResult());
            running = false;
            return;
        }
        licenseList = cb.getLicenseList();
        progress("Got " + (licenseList == null ? 0 : licenseList.size()) + " licences.");

        // Start exactly one job per (re)connect; never while one is in flight or done.
        if (jobStarted || jobInProgress || jobCompleted) return;
        jobStarted = true;
        Thread t = new Thread(signInOnly ? this::checkAccount : this::download, "pd-steam-job");
        workerThread = t;
        t.start();
    }

    // =========================================================================
    // OWNERSHIP (both modes)
    // =========================================================================

    /** One depot of app 233450 as PICS describes it. */
    private static final class DepotInfo {
        final int id, dlcAppId;
        final String os, arch;
        final long gid;   // public manifest, 0 = none
        DepotInfo(int id, int dlcAppId, String os, String arch, long gid) {
            this.id = id; this.dlcAppId = dlcAppId; this.os = os; this.arch = arch; this.gid = gid;
        }
        boolean linux64() {
            return (os.isEmpty() || os.contains("linux")) && (arch.isEmpty() || arch.equals("64"));
        }
    }

    /** What one PICS query says about the account and the game. */
    private static final class Ownership {
        final Set<Integer> ownedApps = new HashSet<>();
        final List<DepotInfo> depots = new ArrayList<>();
        DepotInfo depot(int id) {
            for (DepotInfo d : depots) if (d.id == id) return d;
            return null;
        }
    }

    /**
     * One PICS query: the app ids in every licence package the account holds, and the depots of app
     * 233450 (os, arch, dlcappid, public manifest). Each depot is logged, which is how a first real
     * run shows whether owned DLC come as depots of their own. Null when Steam did not answer.
     */
    private Ownership resolveOwnership() {
        try {
            SteamApps apps = steamClient.getHandler(SteamApps.class);
            long appToken = 0L;
            try {
                PICSTokensCallback tk = apps.picsGetAccessTokens(
                        Collections.singletonList(APP_ID), Collections.<Integer>emptyList())
                        .toFuture().get(30, TimeUnit.SECONDS);
                Long t = tk.getAppTokens().get(APP_ID);
                if (t != null) appToken = t;
            } catch (Throwable ignored) { /* try without a token */ }

            List<PICSRequest> appReqs = Collections.singletonList(new PICSRequest(APP_ID, appToken));
            List<PICSRequest> pkgReqs = new ArrayList<>();
            if (licenseList != null)
                for (License l : licenseList) pkgReqs.add(new PICSRequest(l.getPackageID(), l.getAccessToken()));

            AsyncJobMultiple.ResultSet<PICSProductInfoCallback> rs =
                    apps.picsGetProductInfo(appReqs, pkgReqs).toFuture().get(90, TimeUnit.SECONDS);

            Ownership o = new Ownership();
            for (PICSProductInfoCallback cb : rs.getResults()) {
                for (PICSProductInfo pkg : cb.getPackages().values()) {
                    for (KeyValue a : pkg.getKeyValues().get("appids").getChildren())
                        o.ownedApps.add(a.asInteger(0));
                }
                PICSProductInfo app = cb.getApps().get(APP_ID);
                if (app == null) continue;
                KeyValue depots = app.getKeyValues().get("depots");
                long build = depots.get("branches").get("public").get("buildid").asLong(0L);
                if (build > 0) buildId = build;
                for (KeyValue depot : depots.getChildren()) {
                    int id;
                    try { id = Integer.parseInt(depot.getName()); }
                    catch (NumberFormatException e) { continue; }   // "branches", "baselanguages", ...
                    String os = lower(depot.get("config").get("oslist").asString());
                    String arch = lower(depot.get("config").get("osarch").asString());
                    int dlc = depot.get("dlcappid").asInteger(0);
                    KeyValue pub = depot.get("manifests").get("public");
                    String gidStr = pub.get("gid").asString();
                    if (gidStr == null || gidStr.isEmpty()) gidStr = pub.asString();   // older PICS layout
                    long gid = 0L;
                    try { if (gidStr != null && !gidStr.isEmpty()) gid = Long.parseUnsignedLong(gidStr); }
                    catch (NumberFormatException ignored) { }
                    o.depots.add(new DepotInfo(id, dlc, os, arch, gid));
                    String line = "PICS depot " + id + ": os=" + (os.isEmpty() ? "any" : os)
                            + " arch=" + (arch.isEmpty() ? "any" : arch)
                            + " dlcappid=" + (dlc > 0 ? String.valueOf(dlc) : "-")
                            + " manifest=" + (gid != 0L ? "yes" : "no");
                    Log.i(TAG, line);
                    if (!signInOnly) progress(line);
                }
            }
            Log.i(TAG, "PICS: " + o.ownedApps.size() + " owned apps, " + o.depots.size()
                    + " depots of " + APP_ID + ", public build " + buildId);
            return o;
        } catch (Throwable t) {
            Log.w(TAG, "resolveOwnership failed", t);
            progress("Could not read the licences from Steam: " + describe(t));
            return null;
        }
    }

    /** Store the owned DLC and say what the account owns. */
    private void recordOwnership(Ownership o) {
        if (o.ownedApps.isEmpty()) {
            // No package answered: not "owns nothing". Keep the list from the last good sign-in.
            progress("Steam listed no licences this time; the owned-DLC list was left as it was.");
            return;
        }
        SteamOwnedDlc.save(appCtx, o.ownedApps);
        int n = 0;
        for (SteamOwnedDlc.Dlc d : SteamOwnedDlc.ALL) {
            boolean owned = o.ownedApps.contains(d.appId);
            if (owned) n++;
            progress((owned ? "  ✓ " : "  – ") + d.name + " (" + d.appId + ")");
        }
        progress("Owned DLC: " + n + " of " + SteamOwnedDlc.ALL.size() + ".");
    }

    /** SIGN-IN mode: ownership only, retried in place a few times if Steam does not answer. */
    private void checkAccount() {
        jobInProgress = true;
        try {
            while (running && !jobCompleted) {
                attempts++;
                progress("Reading what this account owns...");
                Ownership o = resolveOwnership();
                if (o != null && !o.ownedApps.isEmpty()) {
                    jobCompleted = true;
                    recordOwnership(o);
                    boolean game = o.ownedApps.contains(APP_ID);
                    done("Signed in. Prison Architect " + (game ? "is" : "is NOT") + " on this account; "
                            + SteamOwnedDlc.owned(appCtx).size() + " of " + SteamOwnedDlc.ALL.size()
                            + " DLC owned.");
                    running = false;
                    try { steamUser.logOff(); } catch (Throwable ignored) {}
                    return;
                }
                if (attempts >= MAX_DOWNLOAD_ATTEMPTS) {
                    jobCompleted = true;
                    done("Signed in, but could not read the licences — try again.");
                    running = false;
                    try { steamUser.logOff(); } catch (Throwable ignored) {}
                    return;
                }
                Thread.sleep(3000L);
            }
        } catch (InterruptedException cancelled) {
            // cancel() already reported it.
        } finally {
            jobInProgress = false;
        }
    }

    // =========================================================================
    // GAME DOWNLOAD
    // =========================================================================

    /**
     * GAME mode job. Every way out of runPipeline is terminal (done/fail); an exception is a transient
     * failure (CDN, a dropped connection), retried here up to MAX_DOWNLOAD_ATTEMPTS times. If the CM
     * connection itself dropped, onDisconnected has reconnected by the time the next attempt runs.
     */
    private void download() {
        jobInProgress = true;
        try {
            while (running && !jobCompleted) {
                attempts++;
                lastError = null;
                progress("[attempt " + attempts + "] newest public build → instance '" + instanceName + "'");
                try {
                    runPipeline();
                    return;
                } catch (Throwable t) {
                    if (!running) { done("Download cancelled."); return; }
                    Log.e(TAG, "download attempt failed", t);
                    lastError = t;
                    progress("attempt " + attempts + " failed: " + describe(t));
                    if (attempts >= MAX_DOWNLOAD_ATTEMPTS) {
                        fail("Download FAILED after " + attempts + " attempts: " + describe(t)
                                + " Tap Download game again to resume.");
                        return;
                    }
                    try { Thread.sleep(5000L); } catch (InterruptedException e) { return; }
                }
            }
        } finally {
            jobInProgress = false;
        }
    }

    /** One depot to fetch: its id, manifest, key and file list. */
    private static final class DepotJob {
        final int depot;
        final long gid;
        final byte[] key;
        final DepotManifest manifest;
        DepotJob(int depot, long gid, byte[] key, DepotManifest manifest) {
            this.depot = depot; this.gid = gid; this.key = key; this.manifest = manifest;
        }
    }

    /** Stops with a terminal message; the download does not retry after one. */
    private void fail(String message) {
        jobCompleted = true;
        done(message);
        running = false;
        try { steamUser.logOff(); } catch (Throwable ignored) {}
    }

    /**
     * Ownership, the depots to fetch (the game's, plus owned DLC depots if PICS lists any), their
     * manifests, then every file through a small worker pool into the staging folder, then the zip in
     * /Download/PriDroid and the instance installed from it.
     *
     * A free worker first takes a CHUNK of a file already started, and only with none left opens the
     * next file: most of the game's bytes sit in a few big .dat files, which one worker per file would
     * fetch over a single connection. A name is recorded as done only once the whole file is written.
     * Chunk requests round-robin over Steam's CDN servers on every attempt.
     */
    private void runPipeline() throws Exception {
        SteamApps apps = steamClient.getHandler(SteamApps.class);
        SteamContent content = steamClient.getHandler(SteamContent.class);

        // 1) Ownership. The download needs app 233450 on the account; say so plainly if it is not.
        //    When PICS does not answer, the depot key below is the ownership check.
        Ownership o = resolveOwnership();
        if (o != null) {
            recordOwnership(o);
            if (!o.ownedApps.isEmpty() && !o.ownedApps.contains(APP_ID)) {
                fail("Cannot download: this Steam account does not own Prison Architect (app "
                        + APP_ID + "). Sign in with the account that bought it.");
                return;
            }
        }

        // 2) Never into someone else's instance: the name must be free (the zip install checks again).
        File instDir = AppStorage.requireSingleton().getInstanceDir(instanceName);
        String[] existing = instDir.isDirectory() ? instDir.list() : null;
        if (existing != null && existing.length > 0) {
            fail("Cannot download: an instance named '" + instanceName + "' already exists. "
                    + "Pick another name (or delete that instance first).");
            return;
        }

        // 3) Which build: it names the zip, so a build already in /Download/PriDroid is caught here,
        //    before a byte is fetched, and a restart resumes the same staging folder.
        DepotInfo base = o != null ? o.depot(LINUX_DEPOT) : null;
        long baseGid = base != null && base.gid != 0L ? base.gid : resolveBaseManifest();
        if (baseGid == 0L) throw new java.io.IOException("Could not resolve the newest Prison Architect build.");
        String label = buildLabel(buildId, baseGid);
        File zip = gameZip(label);
        File staging = new File(stagingRoot(), LINUX_DEPOT + "_" + label);
        if (zip.isFile()) {
            jobCompleted = true;
            progress("Build " + label + " is already downloaded: " + zip.getAbsolutePath()
                    + " — skipping the download and installing from it.");
            deleteRecursive(staging);
            installFromZip(zip);
            return;
        }
        dropOtherStagings(staging);
        if (attempts == 1 && hasContent(staging)) progress("Found a partial download — resuming where it stopped…");
        if (!staging.isDirectory() && !staging.mkdirs()) {
            fail("Cannot create the download folder: " + staging);
            return;
        }

        // 4) Depots: the game's Linux depot, plus Linux depots of owned DLC listed under the base app.
        List<Integer> wanted = new ArrayList<>();
        Map<Integer, Long> gids = new HashMap<>();
        wanted.add(LINUX_DEPOT);
        gids.put(LINUX_DEPOT, baseGid);
        if (o != null) {
            for (DepotInfo d : o.depots) {
                if (d.dlcAppId <= 0 || d.id == LINUX_DEPOT) continue;
                String why = null;
                if (!o.ownedApps.contains(d.dlcAppId)) why = "DLC not owned";
                else if (!d.linux64()) why = "not Linux 64-bit";
                else if (d.gid == 0L) why = "no public manifest";
                if (why != null) {
                    progress("DLC depot " + d.id + " (DLC " + d.dlcAppId + ") skipped: " + why + ".");
                    continue;
                }
                progress("DLC depot " + d.id + " (DLC " + d.dlcAppId + ") will be downloaded too.");
                wanted.add(d.id);
                gids.put(d.id, d.gid);
            }
        }
        progress("Build " + label + ": " + wanted.size() + " depot(s) → " + zip.getName());

        // 5) CDN servers, then key + manifest per depot.
        Client cdn = new Client(steamClient);
        List<Server> servers = awaitDeferred(
                content.getServersForSteamPipe(null, null, GlobalScope.INSTANCE), 30000);
        if (servers == null || servers.isEmpty()) throw new java.io.IOException("No CDN servers available.");
        Map<String, String> tokenCache = new HashMap<>();
        List<DepotJob> jobs = new ArrayList<>();
        int serverIdx = 0;
        for (int depot : wanted) {
            long gid = gids.get(depot);
            byte[] key = getDepotKey(apps, depot);
            if (key == null) {
                if (depot == LINUX_DEPOT) {
                    if (!hasContent(staging)) deleteRecursive(staging);
                    fail("Cannot download: Steam gave no key for the game depot — is Prison Architect "
                            + "owned on this account?");
                    return;
                }
                progress("DLC depot " + depot + " skipped: no key.");
                continue;
            }
            long requestCode = awaitDeferred(
                    content.getManifestRequestCode(depot, APP_ID, gid, "public", null, GlobalScope.INSTANCE), 30000);
            DepotManifest manifest = null;
            Exception lastErr = null;
            for (int i = 0; i < servers.size(); i++) {
                Server srv = servers.get((serverIdx + i) % servers.size());
                try {
                    manifest = cdn.downloadManifestFuture(depot, gid, requestCode, srv, key, null,
                            cdnTokenFor(content, depot, srv, tokenCache)).get(120, TimeUnit.SECONDS);
                    serverIdx = (serverIdx + i) % servers.size();
                    break;
                } catch (Exception e) {
                    lastErr = e;
                    Log.w(TAG, "manifest " + depot + " via " + srv.getHost() + " failed: " + describe(e));
                }
            }
            if (manifest == null) throw new java.io.IOException("Manifest " + depot + ": " + describe(lastErr));
            jobs.add(new DepotJob(depot, gid, key, manifest));
        }

        long totalBytes = 0;
        int fileCount = 0;
        for (DepotJob j : jobs)
            for (FileData f : j.manifest.getFiles())
                if (!f.getFlags().contains(EDepotFileFlag.Directory)) { totalBytes += f.getTotalSize(); fileCount++; }
        progress("Manifests OK: " + fileCount + " files, " + (totalBytes / (1024 * 1024)) + " MB.");

        // 6) Files, into the staging folder.
        final AtomicLong doneBytes = new AtomicLong(0);
        final AtomicInteger serverCursor = new AtomicInteger(serverIdx);
        final AtomicInteger lastPct = new AtomicInteger(-1);
        final AtomicLong lastEmit = new AtomicLong(0);
        for (DepotJob j : jobs) {
            if (!running) { done("Download cancelled."); return; }
            fetchDepot(j, staging, cdn, content, servers, tokenCache, serverCursor,
                    doneBytes, totalBytes, lastPct, lastEmit);
        }
        if (!running) { done("Download cancelled."); return; }
        if (listener != null) listener.onPercent(100);

        // 7) The zip, then the instance from it. No Steam from here on: no more retries.
        jobCompleted = true;
        if (!pack(staging, zip, totalBytes)) return;
        deleteRecursive(staging);   // the zip is the copy now; frees ~525 MB before the install
        installFromZip(zip);
    }

    // ---- staging folder and game zip ----

    /** Prefix of the per-depot resume lists kept in the staging folder (never packed). */
    private static final String DONE_LIST_PREFIX = ".pridroid_complete_";

    /** files/steam_staging: one folder per build being downloaded. */
    private static File stagingRoot() {
        return new File(AppStorage.requireSingleton().getHomePath(), "steam_staging");
    }

    /** The build id, or the game manifest when PICS gave no build id. */
    private static String buildLabel(long build, long gid) {
        return build > 0 ? Long.toString(build) : "m" + Long.toUnsignedString(gid);
    }

    /** /Download/PriDroid/prison_architect_steam_&lt;build&gt;.zip */
    private static File gameZip(String label) {
        return new File(AppStorage.requireSingleton().getDownloadsDir(),
                "prison_architect_steam_" + label + ".zip");
    }

    /**
     * The build of a game download that stopped before it was packed (its staging folder has files),
     * or null. The Game tab offers it: the next Download continues it if it is still the newest build.
     */
    public static String stoppedDownloadBuild() {
        File[] dirs = stagingRoot().listFiles(File::isDirectory);
        if (dirs == null) return null;
        for (File d : dirs) {
            if (!hasContent(d)) continue;
            String n = d.getName();
            int us = n.indexOf('_');
            return us >= 0 ? n.substring(us + 1) : n;
        }
        return null;
    }

    private static boolean hasContent(File dir) {
        String[] kids = dir.isDirectory() ? dir.list() : null;
        return kids != null && kids.length > 0;
    }

    /** Only the newest build is ever downloaded, so other builds' staging folders cannot resume. */
    private void dropOtherStagings(File keep) {
        File[] dirs = stagingRoot().listFiles();
        if (dirs == null) return;
        for (File d : dirs) {
            if (d.equals(keep)) continue;
            progress("Removing an unfinished download of an older build (" + d.getName() + ").");
            deleteRecursive(d);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /**
     * The downloaded build → its zip in /Download/PriDroid (written as .part and renamed once complete,
     * so a half-written archive never passes for a finished one). The game root is the zip root, as the
     * ZIP installer expects. False when it did not get there; the terminal message is already out and
     * the staging folder is kept, so Download game packs it again without fetching anything.
     */
    private boolean pack(File staging, File zip, long totalBytes) {
        if (!new File(staging, C.files.GAME_BIN).isFile()) {
            fail("Download failed: " + C.files.GAME_BIN + " is not in it. Tap Download game again.");
            return false;
        }
        File dir = zip.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            fail("Cannot create " + dir + " — grant PriDroid \"All files access\" and tap Download game "
                    + "again (the download is kept).");
            return false;
        }
        File part = new File(zip.getPath() + ".part");
        //noinspection ResultOfMethodCallIgnored
        part.delete();
        progress("Download complete. Saving the game as " + zip.getAbsolutePath() + "…");
        final AtomicInteger lastPct = new AtomicInteger(-1);
        try {
            boolean whole = ZipUtil.zipGameDir(staging, part,
                    rel -> rel.startsWith(DONE_LIST_PREFIX),
                    packed -> {
                        int pct = totalBytes > 0 ? (int) Math.min(100, packed * 100 / totalBytes) : 0;
                        if (pct != lastPct.getAndSet(pct) && listener != null) listener.onPercent(pct);
                    },
                    () -> !cancelled);
            if (!whole) throw new java.io.IOException("stopped");
            if (!part.renameTo(zip)) throw new java.io.IOException("cannot rename " + part.getName());
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            if (cancelled) return false;   // cancel() already reported it
            Log.e(TAG, "packing the game failed", t);
            fail("Saving the game zip failed: " + describe(t) + ". Free some space (or grant "
                    + "\"All files access\") and tap Download game again — the download is kept.");
            return false;
        }
        progress("Saved: " + zip.getAbsolutePath() + " (" + (zip.length() / (1024 * 1024)) + " MB).");
        return true;
    }

    /**
     * The instance from the game zip, through the ZIP install every other source uses
     * (InstallerService.installFromZip): renderer deps, extract, game at the root + exec bit, .dat
     * repack, launch markers, game-fix assets, last-instance pref, completeness check. Terminal.
     */
    private void installFromZip(File zip) {
        String result;
        try {
            progress("Installing instance '" + instanceName + "' from " + zip.getName()
                    + " (converting the game archives takes a minute — keep the app open)...");
            InstallerService.Result r = InstallerService.installFromZip(appCtx, zip, instanceName, null,
                    this::progress);
            result = r.success
                    ? "Instance '" + instanceName + "' installed from " + zip.getName() + " — ready to launch."
                    : "Install incomplete, the game cannot start: " + r.message;
        } catch (Throwable t) {
            Log.e(TAG, "install from the game zip failed", t);
            result = "The game is saved as " + zip.getAbsolutePath() + ", but installing it failed: "
                    + describe(t) + ". Tap Download game again to retry the install.";
        }
        try { GameInstanceManager.requireSingleton().reload(); } catch (Throwable ignored) { }
        jobCompleted = true;
        done(result);
        running = false;
        try { steamUser.logOff(); } catch (Throwable ignored) {}
    }

    /** Fallback when the full PICS query failed: just the public manifest of the game depot. */
    private long resolveBaseManifest() {
        try {
            SteamApps apps = steamClient.getHandler(SteamApps.class);
            long token = 0L;
            try {
                PICSTokensCallback tk = apps.picsGetAccessTokens(List.of(APP_ID), Collections.emptyList())
                        .toFuture().get(20, TimeUnit.SECONDS);
                Long t = tk.getAppTokens().get(APP_ID);
                if (t != null) token = t;
            } catch (Throwable ignored) { }
            AsyncJobMultiple.ResultSet<PICSProductInfoCallback> rs =
                    apps.picsGetProductInfo(List.of(new PICSRequest(APP_ID, token)), Collections.emptyList())
                            .toFuture().get(40, TimeUnit.SECONDS);
            for (PICSProductInfoCallback cb : rs.getResults()) {
                PICSProductInfo info = cb.getApps().get(APP_ID);
                if (info == null) continue;
                KeyValue depots = info.getKeyValues().get("depots");
                buildId = depots.get("branches").get("public").get("buildid").asLong(0L);
                KeyValue pub = depots.get(String.valueOf(LINUX_DEPOT)).get("manifests").get("public");
                String gid = pub.get("gid").asString();
                if (gid == null || gid.isEmpty()) gid = pub.asString();
                if (gid != null && !gid.isEmpty()) return Long.parseUnsignedLong(gid);
            }
        } catch (Throwable t) {
            Log.w(TAG, "resolveBaseManifest failed", t);
        }
        return 0L;
    }

    /** One depot's files through the worker pool. Throws on the first error a worker hits. */
    private void fetchDepot(DepotJob job, File outDir, Client cdn, SteamContent content,
                            List<Server> servers, Map<String, String> tokenCache,
                            AtomicInteger serverCursor, AtomicLong doneBytes, long totalBytes,
                            AtomicInteger lastPct, AtomicLong lastEmit) throws Exception {
        List<FileData> files = job.manifest.getFiles();
        // Resume: names already written in full during an earlier run of this same manifest.
        File doneList = new File(outDir, doneListName(job.depot, job.gid));
        Set<String> doneSet = loadDoneSet(doneList);

        final List<FileData> pending = new ArrayList<>();
        for (FileData f : files) {
            String rel = sanitizeRel(f.getFileName());
            if (rel == null) continue;
            File outFile = new File(outDir, rel);
            if (f.getFlags().contains(EDepotFileFlag.Directory)) { outFile.mkdirs(); continue; }
            if (doneSet.contains(rel) && outFile.isFile() && outFile.length() == f.getTotalSize()) {
                doneBytes.addAndGet(f.getTotalSize());
                continue;
            }
            pending.add(f);
        }
        if (!doneSet.isEmpty())
            progress("Depot " + job.depot + ": resuming — " + (files.size() - pending.size())
                    + " files already downloaded.");
        progress("Depot " + job.depot + ": downloading " + pending.size() + " files with "
                + MAX_WORKERS + " workers…");

        final AtomicReference<Throwable> firstError = new AtomicReference<>();
        final java.util.concurrent.ConcurrentLinkedQueue<FileData> queue =
                new java.util.concurrent.ConcurrentLinkedQueue<>(pending);
        final java.util.concurrent.ConcurrentLinkedQueue<ChunkJob> chunks =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        final Set<OpenFile> open = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final AtomicInteger opening = new AtomicInteger(0);
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(MAX_WORKERS);
        final List<Thread> pool = new ArrayList<>(MAX_WORKERS);
        for (int w = 0; w < MAX_WORKERS; w++) {
            Thread t = new Thread(() -> {
                try {
                    while (running && firstError.get() == null) {
                        ChunkJob cj = chunks.poll();
                        if (cj != null) {
                            downloadChunk(job, cj, open, doneList, cdn, content, servers, tokenCache,
                                    serverCursor, doneBytes, totalBytes, lastPct, lastEmit);
                            continue;
                        }
                        // Counted before the poll: a file being opened still brings chunks, and a
                        // worker leaving now would leave a big last file to fewer connections.
                        opening.incrementAndGet();
                        FileData f = queue.poll();
                        if (f != null) {
                            try {
                                openFile(f, outDir, doneList, chunks, open, doneBytes, totalBytes, lastPct, lastEmit);
                            } finally {
                                opening.decrementAndGet();
                            }
                            continue;
                        }
                        if (opening.decrementAndGet() == 0 && chunks.isEmpty()) return;
                        Thread.sleep(20);
                    }
                } catch (InterruptedException interrupted) {
                    // The running flag says so.
                } catch (Throwable e) {
                    firstError.compareAndSet(null, e);
                } finally {
                    latch.countDown();
                }
            }, "pd-depot-dl-" + w);
            t.setDaemon(true);
            pool.add(t);
            t.start();
        }
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            running = false;
            for (Thread t : pool) t.interrupt();
            boolean drained = false;
            while (!drained) {
                try { latch.await(); drained = true; } catch (InterruptedException ignored) { }
            }
        }
        for (OpenFile of : open) of.close();   // what a failure or a cancel left half written
        if (firstError.get() != null) throw new Exception(describe(firstError.get()), firstError.get());
    }

    private static String doneListName(int depot, long gid) {
        return DONE_LIST_PREFIX + depot + "_" + Long.toUnsignedString(gid);
    }

    private byte[] getDepotKey(SteamApps apps, int depot) {
        try {
            DepotKeyCallback dk = apps.getDepotDecryptionKey(depot, APP_ID).toFuture().get(30, TimeUnit.SECONDS);
            if (dk.getResult() == EResult.OK && dk.getDepotKey() != null && dk.getDepotKey().length == 32)
                return dk.getDepotKey();
            Log.w(TAG, "depot " + depot + " key result=" + dk.getResult());
        } catch (Throwable t) {
            Log.e(TAG, "getDepotKey " + depot + " failed", t);
        }
        return null;
    }

    /** A file being written: open until its last chunk is in, so only a few are open at a time. */
    private static final class OpenFile {
        final String rel;
        final RandomAccessFile raf;
        final AtomicInteger chunksLeft;
        OpenFile(String rel, RandomAccessFile raf, int chunks) {
            this.rel = rel; this.raf = raf; this.chunksLeft = new AtomicInteger(chunks);
        }
        void close() {
            try { raf.close(); } catch (Exception ignored) { }
        }
    }

    private static final class ChunkJob {
        final OpenFile file;
        final ChunkData chunk;
        ChunkJob(OpenFile file, ChunkData chunk) { this.file = file; this.chunk = chunk; }
    }

    /** Keeps the file if the phone already has this version of it, otherwise queues its chunks. */
    private void openFile(FileData f, File outDir, File doneListFile,
                          java.util.Queue<ChunkJob> chunks, Set<OpenFile> open, AtomicLong doneBytes,
                          long totalBytes, AtomicInteger lastPct, AtomicLong lastEmit) throws Exception {
        String rel = sanitizeRel(f.getFileName());
        if (rel == null) return;
        File outFile = new File(outDir, rel);
        File parent = outFile.getParentFile();
        if (parent != null) parent.mkdirs();

        if (sameFile(outFile, f)) {
            appendDone(doneListFile, rel);
            emitProgress(doneBytes.addAndGet(f.getTotalSize()), totalBytes, lastPct, lastEmit);
            return;
        }
        RandomAccessFile raf = new RandomAccessFile(outFile, "rw");
        raf.setLength(f.getTotalSize());
        List<ChunkData> list = f.getChunks();
        if (list.isEmpty()) {
            try { raf.close(); } catch (Exception ignored) { }
            appendDone(doneListFile, rel);
            return;
        }
        OpenFile o = new OpenFile(rel, raf, list.size());
        open.add(o);
        for (ChunkData c : list) chunks.add(new ChunkJob(o, c));
    }

    /** Whether the file on the phone is the manifest's: same size, same SHA-1. */
    private boolean sameFile(File file, FileData f) {
        byte[] want = f.getFileHash();
        if (want == null || want.length == 0 || f.getTotalSize() == 0
                || !file.isFile() || file.length() != f.getTotalSize()) return false;
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            java.security.MessageDigest sha1 = java.security.MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[256 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) {
                if (!running) return false;
                sha1.update(buf, 0, n);
            }
            return java.util.Arrays.equals(sha1.digest(), want);
        } catch (Exception e) {
            return false;
        }
    }

    /** One chunk, written at its offset. Runs on a pool thread. */
    private void downloadChunk(DepotJob depot, ChunkJob job, Set<OpenFile> open, File doneListFile,
                               Client cdn, SteamContent content, List<Server> servers,
                               Map<String, String> tokenCache, AtomicInteger serverCursor,
                               AtomicLong doneBytes, long totalBytes,
                               AtomicInteger lastPct, AtomicLong lastEmit) throws Exception {
        ChunkData chunk = job.chunk;
        byte[] dest = new byte[Math.max(chunk.getCompressedLength(), chunk.getUncompressedLength())];
        int written = -1;
        Exception chunkErr = null;
        for (int t = 0; t < MAX_CHUNK_TRIES && written < 0; t++) {
            if (!running) return;
            // Round-robin per attempt: sticky servers would point every worker at one edge
            // node, and a retry would land on the node that just failed.
            Server srv = servers.get(Math.floorMod(serverCursor.getAndIncrement(), servers.size()));
            try {
                written = cdn.downloadDepotChunkFuture(depot.depot, chunk, srv, dest, depot.key, null,
                        cdnTokenFor(content, depot.depot, srv, tokenCache)).get(120, TimeUnit.SECONDS);
            } catch (Exception e) {
                chunkErr = e;
                Log.w(TAG, "chunk via " + srv.getHost() + " failed (try " + (t + 1) + "/"
                        + MAX_CHUNK_TRIES + "): " + describe(e));
                long now = System.currentTimeMillis();
                long prev = lastEmit.get();
                if (now - prev > 1500 && lastEmit.compareAndSet(prev, now))
                    progress("Steam CDN busy — retrying… (" + (doneBytes.get() / (1024 * 1024))
                            + " / " + (totalBytes / (1024 * 1024)) + " MB)");
                long backoff = Math.min(10000L, 500L * (1L << Math.min(t, 4)));
                try { Thread.sleep(backoff); } catch (InterruptedException ignored) { return; }
            }
        }
        if (written < 0) throw chunkErr != null ? chunkErr : new java.io.IOException("chunk download failed");
        // Positional: other workers write other chunks of this file at the same time.
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(dest, 0, written);
        long pos = chunk.getOffset();
        while (buf.hasRemaining()) pos += job.file.raf.getChannel().write(buf, pos);
        emitProgress(doneBytes.addAndGet(written), totalBytes, lastPct, lastEmit);

        if (job.file.chunksLeft.decrementAndGet() == 0) {
            job.file.close();
            open.remove(job.file);
            if (running) appendDone(doneListFile, job.file.rel);
        }
    }

    private void emitProgress(long total, long totalBytes, AtomicInteger lastPct, AtomicLong lastEmit) {
        long now = System.currentTimeMillis();
        int pct = totalBytes > 0 ? (int) (total * 100 / totalBytes) : 0;
        long prev = lastEmit.get();
        if (pct != lastPct.get() && now - prev > 500 && lastEmit.compareAndSet(prev, now)) {
            lastPct.set(pct);
            progress(pct + "%  (" + (total / (1024 * 1024)) + " / " + (totalBytes / (1024 * 1024)) + " MB)");
            if (listener != null) listener.onPercent(pct);
        }
    }

    private String cdnTokenFor(SteamContent content, int depot, Server s, Map<String, String> cache) {
        String host = s.getHost() != null ? s.getHost() : s.getVHost();
        if (host == null) return null;
        String key = depot + "@" + host;   // CDN auth tokens are per depot and host
        // Guarded rather than a ConcurrentHashMap: a null token is a real cached answer, and that map
        // forbids null values. The lock is held across the fetch on purpose — every worker wants the
        // same host's token at the same moment, and one request beats a dozen identical ones.
        synchronized (cache) {
            if (cache.containsKey(key)) return cache.get(key);
            String token = null;
            try {
                CDNAuthToken tok = awaitDeferred(content.getCDNAuthToken(APP_ID, depot, host, GlobalScope.INSTANCE), 15000);
                if (tok != null && tok.getResult() == EResult.OK) token = tok.getToken();
            } catch (Throwable ignored) { }
            cache.put(key, token);
            return token;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T awaitDeferred(Deferred<T> d, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!d.isCompleted()) {
            if (System.currentTimeMillis() > deadline) throw new TimeoutException("deferred timed out");
            Thread.sleep(40);
        }
        return (T) d.getCompleted();
    }

    /** Relative paths already written in full (the resume marker). */
    private static Set<String> loadDoneSet(File f) {
        Set<String> out = new HashSet<>();
        if (f == null || !f.isFile()) return out;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty()) out.add(line);
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Several workers finish files at once, so appending is synchronized and flushed at once. */
    private static synchronized void appendDone(File f, String rel) {
        try (FileWriter w = new FileWriter(f, true)) {
            w.write(rel);
            w.write('\n');
        } catch (Exception ignored) { }
    }

    private static String sanitizeRel(String name) {
        if (name == null) return null;
        String rel = name.replace('\\', '/');
        while (rel.startsWith("/")) rel = rel.substring(1);
        if (rel.isEmpty() || rel.equals("..") || rel.startsWith("../") || rel.contains("/../")) return null;
        return rel;
    }

    private static String lower(String s) { return s == null ? "" : s.trim().toLowerCase(java.util.Locale.ROOT); }

    /** Exception class + message + first useful cause/frame — getMessage() alone is often null. */
    private static String describe(Throwable t) {
        if (t == null) return "null";
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        if (t.getMessage() != null) sb.append(": ").append(t.getMessage());
        Throwable c = t.getCause();
        if (c != null && c != t) {
            sb.append("  <- ").append(c.getClass().getSimpleName());
            if (c.getMessage() != null) sb.append(": ").append(c.getMessage());
        }
        StackTraceElement[] st = t.getStackTrace();
        if (st != null && st.length > 0) sb.append("  @ ").append(st[0]);
        return sb.toString();
    }
}
