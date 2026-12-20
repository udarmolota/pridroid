package com.pridroid;

import android.util.Log;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;

/**
 * The Steam sign-in behind the launch window (fragments/SteamPlaytimeLaunch, ported from RimDroid)
 * when "Count playtime on Steam" is on and no sign-in is remembered. The login and password serve
 * this one sign-in (approved in Steam Mobile, a Steam Guard code as the fallback); the token then
 * stays in the returned SteamLogin, and on disk only with "Remember". It logs off right away: the
 * game's own session (SteamGameSession) signs in again with that token, so the two never overlap.
 * A connection that drops while the player approves in Steam Mobile is retried, as the downloader
 * does. Nothing is logged but the outcome: not the password, not the token, not the account.
 */
public final class SteamPlaytimeSignIn implements Runnable {
    private static final String TAG = "PriDroid/SteamPlay";
    /** Apart from the downloader's 149, the cloud's 151 and SteamGameSession's 153 / 155. */
    private static final int LOGIN_ID = 157;
    private static final int MAX_CONNECTS = 3;

    /** Called on the sign-in thread. */
    public interface Listener {
        /** Steam Guard code prompt (only when the account is not approved in Steam Mobile). */
        CompletableFuture<String> requestSteamGuardCode(boolean previousWrong, String email);
        /** approve = waiting for the player in Steam Mobile; otherwise connecting. */
        void onProgress(boolean approve);
        /** Signed in: start the game with this sign-in. */
        void onReady(SteamLogin login);
        /** Not signed in; {@code message} says why. */
        void onFailed(String message);
    }

    private final SteamLogin login;
    private final Listener listener;
    private SteamClient client;
    private CallbackManager manager;
    private SteamUser steamUser;
    private volatile boolean running, cancelled;
    private volatile boolean ready;
    private volatile String error;
    private int connects;

    private SteamPlaytimeSignIn(SteamLogin login, Listener listener) {
        this.login = login;
        this.listener = listener;
    }

    /** Starts the sign-in in the background; {@link #cancel} drops it without a callback. */
    public static SteamPlaytimeSignIn start(SteamLogin login, Listener listener) {
        SteamPlaytimeSignIn s = new SteamPlaytimeSignIn(login, listener);
        new Thread(s, "pd-steam-signin").start();
        return s;
    }

    public void cancel() {
        cancelled = true;
        running = false;
        try { if (client != null) client.disconnect(); } catch (Throwable ignored) {}
    }

    @Override
    public void run() {
        try {
            client = new SteamClient();
            manager = new CallbackManager(client);
            steamUser = client.getHandler(SteamUser.class);
            manager.subscribe(ConnectedCallback.class, cb -> onConnected());
            manager.subscribe(DisconnectedCallback.class, this::onDisconnected);
            manager.subscribe(LoggedOnCallback.class, this::onLoggedOn);
            running = !cancelled;
            if (running) {
                connects++;
                client.connect();
            }
            while (running) manager.runWaitCallbacks(1000L);
        } catch (Throwable t) {
            if (error == null) error = t.getClass().getSimpleName();
        } finally {
            try { if (client != null) client.disconnect(); } catch (Throwable ignored) {}
            if (cancelled) {
                Log.i(TAG, "Steam sign-in for playtime cancelled");
            } else if (ready) {
                Log.i(TAG, "Steam sign-in for playtime done");
                listener.onReady(login);
            } else {
                String why = error != null ? error : "connection lost";
                Log.w(TAG, "Steam sign-in for playtime failed: " + why);
                listener.onFailed(why);
            }
        }
    }

    private void onConnected() {
        if (cancelled) return;
        listener.onProgress(false);
        try {
            LogOnDetails details = login.logOnDetails(client, new SteamDownloadSpike.Listener() {
                @Override public CompletableFuture<String> requestSteamGuardCode(boolean previousWrong, String email) {
                    return listener.requestSteamGuardCode(previousWrong, email);
                }
                // Called once the credentials are accepted: now Steam Mobile has to approve.
                @Override public void onProgress(String message) { listener.onProgress(true); }
                @Override public void onDone(String message) { }
            }, LOGIN_ID);
            if (!cancelled) steamUser.logOn(details);
        } catch (Throwable t) {
            // A CancellationException = the connection dropped while the player approved in Steam
            // Mobile; onDisconnected connects again and Steam asks again.
            boolean dropped = t instanceof CancellationException || t.getCause() instanceof CancellationException;
            if (dropped && !cancelled && connects < MAX_CONNECTS) return;
            fail(SteamLogin.authError(t));
        }
    }

    private void onDisconnected(DisconnectedCallback cb) {
        if (cb.isUserInitiated() || !running || cancelled || ready || connects >= MAX_CONNECTS) {
            running = false;
            return;
        }
        try { Thread.sleep(2000L); } catch (InterruptedException ignored) {}
        if (!running) return;
        connects++;
        client.connect();
    }

    private void onLoggedOn(LoggedOnCallback cb) {
        if (cb.getResult() != EResult.OK) {
            fail(login.logonRejected(cb.getResult()));
            return;
        }
        String saved = login.logonSucceeded();   // keeps the session only with "Remember"
        if (saved != null) Log.i(TAG, saved);
        ready = true;
        try { steamUser.logOff(); } catch (Throwable ignored) {}
        running = false;
    }

    private void fail(String why) {
        if (error == null) error = why;
        running = false;
    }
}
