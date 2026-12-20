package com.pridroid;

import android.content.Context;
import android.util.AtomicFile;
import android.util.Log;

import com.pridroid.game.GameInstance;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.handlers.steamapps.License;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSProductInfo;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest;
import in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.LicenseListCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.AccountInfoCallback;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.types.AsyncJobMultiple;
import in.dragonbra.javasteam.types.KeyValue;

/**
 * The Steam session around one game launch: Steam playtime and the achievements/stats sync. Which
 * launches get one is decided by GameLauncher.launchWithSteam, from "Count playtime on Steam" (Online
 * & achievements) and the launch window (fragments/SteamPlaytimeLaunch): only a launch "with Steam"
 * brings a sign-in here, the remembered one or the one just made in that window. Modelled on
 * ValDroid's SteamTicketLogin (playtime part).
 *
 * <ul>
 *   <li><b>Steam instance</b> (it has lib64/libsteam_api.so): before the game starts, sign in and
 *       sync the instance's achievements and stats (SteamStatsSync), so the game starts from the
 *       account's values. The session is then marked as playing Prison Architect
 *       (ClientGamesPlayed) and kept until the game ends. When it ends: sync again (the unlocks
 *       reach Steam soon), clear "playing", log off.</li>
 *   <li><b>GOG instance</b>: the same session, playtime only, when the account owns app 233450
 *       (SteamOwnedDlc's cached licence check; read here when no sign-in has read it yet).</li>
 *   <li><b>Playtime off</b>, Steam instance: no session while the game runs; when it ends, one
 *       quiet sync with the remembered sign-in ({@link #syncAfterGame}).</li>
 * </ul>
 *
 * <p>The launch never waits long: {@link #begin} waits at most {@link #PRE_SYNC_WAIT_MS} for the
 * sign-in and the pre-launch sync, then the game starts anyway. A sync that has already started
 * storing is let finish (bounded by {@link #COMMIT_WAIT_MS}) so the file the game reads is never
 * rewritten under it; a sync that has not, stops without changing anything. Failures are logged and
 * the game goes on.
 *
 * <p>The session runs in this app's process; if the game takes the process down on exit, Steam just
 * sees the connection close, and the phone's unlocks go out at the next launch or "Sync now".
 * Never logged: the token, the SteamID, the persona name.
 */
public final class SteamGameSession implements Runnable {
    private static final String TAG = "PriDroid/SteamPlay";
    private static final int APP_ID = SteamDownloadSpike.APP_ID;
    /** Apart from the downloader's 149 and the cloud's 151. */
    private static final int LOGIN_ID_GAME = 153, LOGIN_ID_SYNC = 155;
    /** How long a launch waits for the sign-in and the pre-launch sync. */
    private static final long PRE_SYNC_WAIT_MS = 8_000L;
    /** How much longer it waits when that sync is already storing to Steam. */
    private static final long COMMIT_WAIT_MS = 20_000L;
    /** A cap, in case the game's end is never reported. */
    private static final long PLAY_MAX_MS = 24L * 60 * 60 * 1000;
    private static final int MAX_RECONNECTS = 5;

    /** Result of a "Sync now". */
    public interface SyncListener {
        /** {@code sent} = new achievements stored, or -1 on failure with {@code error} set. */
        void onSyncDone(int sent, String error);
    }

    private enum Mode { GAME, SYNC_ONLY }

    // ---- process-wide state -----------------------------------------------------------------

    private static volatile String runningInstance;   // the instance whose game runs now, or null
    private static volatile boolean syncNowRunning;

    /** Whether a game launched from this process is running (its stats file is the stand-in's then). */
    public static boolean isGameRunning() { return runningInstance != null; }

    public static boolean isSyncNowRunning() { return syncNowRunning; }

    // ---- launch hooks ---------------------------------------------------------------------

    /**
     * Called on the launch thread right before the game starts. {@code login} = a launch "with
     * Steam" (playtime on): starts the session in the background and waits (bounded) for the
     * pre-launch sync. Null = no Steam session this launch. Never throws. Returns the session to
     * hand to {@link #gameEnded}, or null.
     */
    public static SteamGameSession begin(Context context, GameInstance gi, SteamLogin login) {
        runningInstance = gi.getName();
        try {
            if (context == null || login == null) return null;
            Context app = context.getApplicationContext();
            boolean steamBuild = gi.getSteamStubPath() != null;
            Boolean owned = steamBuild ? Boolean.TRUE : SteamOwnedDlc.gameOwned(app);
            if (owned != null && !owned) {
                Log.i(TAG, "GOG instance; the Steam account does not own Prison Architect: no playtime");
                return null;
            }
            SteamGameSession s = new SteamGameSession(app, login, Mode.GAME,
                    steamBuild ? SteamStatsSync.statsFile(gi) : null, true, owned == null, null);
            new Thread(s, "pd-steam-play").start();
            s.awaitPreLaunch();
            return s;
        } catch (Throwable t) {
            Log.w(TAG, "Steam session not started: " + t.getClass().getSimpleName());
            return null;
        }
    }

    /** Called on the launch thread when the game has ended (also with null). Never throws. */
    public static void gameEnded(SteamGameSession s) {
        runningInstance = null;
        if (s == null) return;
        s.gameOver.countDown();
    }

    /**
     * Playtime off: after the game, one quiet sync of a Steam instance's file with the remembered
     * sign-in, so the unlocks still reach Steam. Nothing without a remembered sign-in (they wait in
     * the file for the next sync). Call after {@link #gameEnded}. Never throws.
     */
    public static void syncAfterGame(Context context, GameInstance gi) {
        try {
            if (context == null || gi.getSteamStubPath() == null) return;
            if (SteamLogin.saved(context.getApplicationContext()) == null) {
                Log.i(TAG, "no remembered Steam sign-in: the achievements wait for the next sync");
                return;
            }
            if (syncNow(context, gi, null)) Log.i(TAG, "playtime off: syncing the achievements after the game");
        } catch (Throwable t) {
            Log.w(TAG, "after-game sync not started: " + t.getClass().getSimpleName());
        }
    }

    /**
     * "Sync now" on Online & achievements: sign in with the saved session, sync {@code gi}'s file,
     * log off ({@code listener} may be null). False when it cannot start (no saved session, a game running, a sync already running).
     */
    public static boolean syncNow(Context context, GameInstance gi, SyncListener listener) {
        Context app = context.getApplicationContext();
        if (isGameRunning() || syncNowRunning) return false;
        SteamLogin login = SteamLogin.saved(app);
        if (login == null || gi.getSteamStubPath() == null) return false;
        syncNowRunning = true;
        SteamGameSession s = new SteamGameSession(app, login, Mode.SYNC_ONLY,
                SteamStatsSync.statsFile(gi), false, false, listener);
        new Thread(() -> {
            try { s.run(); } finally { syncNowRunning = false; s.finishSyncNow(); }
        }, "pd-steam-sync").start();
        return true;
    }

    // ---- the session ------------------------------------------------------------------------

    private final Context app;
    private final SteamLogin login;
    private final Mode mode;
    private final File statsFile;          // null: no achievements sync (GOG)
    private final boolean playtime;
    private final boolean checkOwnership;  // GOG and ownership not known yet
    private final SyncListener syncListener;

    private SteamClient client;
    private CallbackManager manager;
    private SteamUser steamUser;
    private volatile boolean running;
    private volatile boolean jobStarted;
    private volatile boolean jobDone;
    private volatile boolean loggedOn;
    private volatile boolean playingWanted;
    private volatile List<License> licenses;
    private volatile String persona;
    private int reconnects;
    private int syncSent = -1;
    private String syncError;

    private final CountDownLatch preLaunch = new CountDownLatch(1);
    private final CountDownLatch gameOver = new CountDownLatch(1);
    private final CountDownLatch licenseList = new CountDownLatch(1);
    private final CountDownLatch accountInfo = new CountDownLatch(1);
    /** The pre-launch gate: closed once the launch goes ahead; a sync may commit only while open. */
    private final Object gate = new Object();
    private boolean gateClosed, committing;

    private SteamGameSession(Context app, SteamLogin login, Mode mode, File statsFile, boolean playtime,
                             boolean checkOwnership, SyncListener syncListener) {
        this.app = app;
        this.login = login;
        this.mode = mode;
        this.statsFile = statsFile;
        this.playtime = playtime;
        this.checkOwnership = checkOwnership;
        this.syncListener = syncListener;
    }

    /** Launch thread: wait for the pre-launch part, then close the gate (and let a commit finish). */
    private void awaitPreLaunch() {
        try {
            boolean done = preLaunch.await(PRE_SYNC_WAIT_MS, TimeUnit.MILLISECONDS);
            synchronized (gate) {
                gateClosed = true;
                long until = System.currentTimeMillis() + COMMIT_WAIT_MS;
                while (committing) {
                    long left = until - System.currentTimeMillis();
                    if (left <= 0) { Log.w(TAG, "pre-launch sync still storing; the game starts anyway"); break; }
                    gate.wait(left);
                }
            }
            if (!done) Log.i(TAG, "Steam not ready within " + (PRE_SYNC_WAIT_MS / 1000) + " s; the game starts, the session goes on in the background");
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** SteamStatsSync's mayCommit before launch: only while the launch still waits. */
    private boolean openCommit() {
        synchronized (gate) {
            if (gateClosed) return false;
            committing = true;
            return true;
        }
    }

    private void endCommit() {
        synchronized (gate) {
            committing = false;
            gate.notifyAll();
        }
    }

    @Override
    public void run() {
        try {
            client = new SteamClient();
            if (statsFile != null) SteamStatsSync.prepare(client);
            manager = new CallbackManager(client);
            steamUser = client.getHandler(SteamUser.class);
            manager.subscribe(ConnectedCallback.class, cb -> onConnected());
            manager.subscribe(DisconnectedCallback.class, this::onDisconnected);
            manager.subscribe(LoggedOnCallback.class, this::onLoggedOn);
            manager.subscribe(AccountInfoCallback.class, cb -> {
                persona = cb.getPersonaName();
                accountInfo.countDown();
            });
            manager.subscribe(LicenseListCallback.class, cb -> {
                if (cb.getResult() == EResult.OK) licenses = cb.getLicenseList();
                licenseList.countDown();
            });
            running = true;
            client.connect();
            while (running) manager.runWaitCallbacks(1000L);
        } catch (Throwable t) {
            Log.w(TAG, "Steam session crashed: " + t.getClass().getSimpleName());
        } finally {
            preLaunch.countDown();
            // Never leave an orphaned SteamClient (its ktor thread dies uncaught on a network change).
            try { if (client != null) client.disconnect(); } catch (Throwable ignored) {}
            Log.i(TAG, "Steam session closed");
        }
    }

    private void onConnected() {
        if (!login.isCurrent()) { stop("the saved Steam sign-in changed"); return; }
        try {
            steamUser.logOn(login.logOnDetails(client, null, mode == Mode.GAME ? LOGIN_ID_GAME : LOGIN_ID_SYNC));
        } catch (Throwable t) {
            stop("sign-in failed: " + SteamLogin.authError(t));
        }
    }

    private void onDisconnected(DisconnectedCallback cb) {
        loggedOn = false;
        if (cb.isUserInitiated() || jobDone || !running || ++reconnects > MAX_RECONNECTS) {
            if (!jobDone && !cb.isUserInitiated()) Log.i(TAG, "connection lost");
            running = false;
            return;
        }
        // A dropped connection mid-game: back with the same saved session; onLoggedOn marks
        // "playing" again.
        Log.i(TAG, "connection lost, reconnecting (" + reconnects + "/" + MAX_RECONNECTS + ")");
        try { Thread.sleep(3000L * reconnects); } catch (InterruptedException ignored) {}
        if (!running) return;
        client.connect();
    }

    private void onLoggedOn(LoggedOnCallback cb) {
        if (cb.getResult() != EResult.OK) {
            stop("sign-in refused: " + login.logonRejected(cb.getResult()));
            return;
        }
        loggedOn = true;
        synchronized (this) {
            if (jobStarted) {
                // A reconnect: the new session has to be marked as playing again.
                if (playingWanted) new Thread(() -> SteamStatsSync.setPlaying(client, true), "pd-steam-replay").start();
                return;
            }
            jobStarted = true;
        }
        new Thread(this::job, "pd-steam-play-job").start();
    }

    private void stop(String why) {
        Log.w(TAG, why);
        if (mode == Mode.SYNC_ONLY && syncError == null) syncError = why;
        jobDone = true;
        running = false;
    }

    private void job() {
        boolean playing = false;
        try {
            rememberAccount();
            if (mode == Mode.SYNC_ONLY) {
                syncOnce(null, false);
                return;
            }
            if (checkOwnership && !checkOwnership()) {
                preLaunch.countDown();
                return;
            }
            if (statsFile != null) syncOnce(this::openCommit, playtime);
            preLaunch.countDown();
            if (playtime) {
                playingWanted = true;
                SteamStatsSync.setPlaying(client, true);
                playing = true;
                Log.i(TAG, "Steam playtime: playing Prison Architect");
            }
            long start = System.currentTimeMillis();
            // Wait for the game to end; the connection may drop and come back meanwhile.
            while (running && !gameOver.await(5, TimeUnit.SECONDS)) {
                if (System.currentTimeMillis() - start > PLAY_MAX_MS) break;
            }
            if (playing) Log.i(TAG, "Steam playtime: game ended after "
                    + ((System.currentTimeMillis() - start) / 60000) + " min" + (running ? "" : " (connection lost)"));
            if (statsFile != null && running && loggedOn) syncOnce(null, playing);
        } catch (Throwable t) {
            Log.w(TAG, "Steam session job failed: " + t.getClass().getSimpleName());
        } finally {
            preLaunch.countDown();
            playingWanted = false;
            jobDone = true;
            try {
                if (playing && loggedOn) SteamStatsSync.setPlaying(client, false);
                if (loggedOn) steamUser.logOff();
            } catch (Throwable ignored) {}
            running = false;
        }
    }

    /** One SteamStatsSync; failures are logged (and kept for "Sync now"), never thrown. */
    private void syncOnce(java.util.function.BooleanSupplier mayCommit, boolean leavePlaying) {
        try {
            syncSent = SteamStatsSync.sync(client, statsFile, leavePlaying, mayCommit);
            syncError = null;
        } catch (Throwable t) {
            syncSent = -1;
            Throwable c = t.getCause() != null && t instanceof java.util.concurrent.ExecutionException ? t.getCause() : t;
            syncError = c instanceof java.io.IOException && c.getMessage() != null
                    ? c.getMessage() : c.getClass().getSimpleName();
            Log.w(TAG, "achievements sync: " + syncError);
        } finally {
            if (mayCommit != null) endCommit();
        }
    }

    private void finishSyncNow() {
        if (syncListener == null) return;
        if (syncSent < 0 && syncError == null) syncError = "connection lost";
        syncListener.onSyncDone(syncSent, syncSent < 0 ? syncError : null);
    }

    /** GOG instance, ownership never read: the licences, then app 233450 in one of their packages. */
    private boolean checkOwnership() throws Exception {
        if (!licenseList.await(20, TimeUnit.SECONDS) || licenses == null) {
            Log.i(TAG, "no licence list from Steam: no playtime this launch");
            return false;
        }
        List<PICSRequest> pkgs = new ArrayList<>();
        for (License l : licenses) pkgs.add(new PICSRequest(l.getPackageID(), l.getAccessToken()));
        AsyncJobMultiple.ResultSet<PICSProductInfoCallback> rs = client.getHandler(SteamApps.class)
                .picsGetProductInfo(new ArrayList<>(), pkgs).toFuture().get(60, TimeUnit.SECONDS);
        Set<Integer> apps = new HashSet<>();
        for (PICSProductInfoCallback cb : rs.getResults())
            for (PICSProductInfo pkg : cb.getPackages().values())
                for (KeyValue a : pkg.getKeyValues().get("appids").getChildren()) apps.add(a.asInteger(0));
        if (apps.isEmpty()) {
            Log.i(TAG, "Steam listed no licences: no playtime this launch");
            return false;
        }
        SteamOwnedDlc.save(app, apps);   // also keeps the DLC list fresh
        boolean owned = apps.contains(APP_ID);
        Log.i(TAG, "licences read: Prison Architect " + (owned ? "owned" : "not owned"));
        return owned;
    }

    // ---- SteamID and persona for the stand-in (PRIDROID_STEAM_ID / PRIDROID_STEAM_PERSONA) ----

    private static final String ACCOUNT_FILE = "steam-account-info-v1";

    /** Keeps the signed-in account's SteamID64 and persona name for the next launches. */
    private void rememberAccount() {
        try {
            accountInfo.await(2, TimeUnit.SECONDS);   // the name comes in its own message right after the logon
            long id = client.getSteamID() != null ? client.getSteamID().convertToUInt64() : 0L;
            if (id == 0L) return;
            JSONObject o = new JSONObject().put("account", login.accountName())
                    .put("steam_id", Long.toUnsignedString(id));
            if (persona != null && !persona.isEmpty()) o.put("persona", persona);
            AtomicFile f = new AtomicFile(new File(app.getNoBackupFilesDir(), ACCOUNT_FILE));
            FileOutputStream out = f.startWrite();
            try {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
                f.finishWrite(out);
            } catch (Exception e) {
                f.failWrite(out);
                throw e;
            }
        } catch (Throwable t) {
            Log.w(TAG, "account info not kept: " + t.getClass().getSimpleName());
        }
    }

    /** The remembered account's info, or null when unknown or it belongs to another account. */
    private static JSONObject accountInfo(Context context) {
        if (context == null) return null;
        SteamSessionStore.Session s = SteamSessionStore.current(context);
        if (s == null) return null;
        try {
            byte[] b = new AtomicFile(new File(context.getNoBackupFilesDir(), ACCOUNT_FILE)).readFully();
            JSONObject o = new JSONObject(new String(b, StandardCharsets.UTF_8));
            return s.account.equals(o.optString("account")) ? o : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The SteamID64 (decimal) of the remembered account, or null when not known yet. */
    public static String steamId(Context context) {
        JSONObject o = accountInfo(context);
        String id = o == null ? "" : o.optString("steam_id");
        return id.isEmpty() ? null : id;
    }

    /** The persona name of the remembered account, or null when not known yet. */
    public static String persona(Context context) {
        JSONObject o = accountInfo(context);
        String p = o == null ? "" : o.optString("persona");
        return p.isEmpty() ? null : p;
    }
}
