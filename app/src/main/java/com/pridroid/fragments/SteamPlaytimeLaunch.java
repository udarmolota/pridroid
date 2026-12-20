package com.pridroid.fragments;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;

import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.pridroid.DownloadKeepAliveService;
import com.pridroid.LauncherPreferences;
import com.pridroid.R;
import com.pridroid.SteamDownloadState;
import com.pridroid.SteamLogin;
import com.pridroid.SteamPlaytimeSignIn;

import java.util.concurrent.CompletableFuture;

/**
 * The Steam sign-in in front of a game start, when "Count playtime on Steam" is on (ported from
 * RimDroid, which has it from Zomdroid): a remembered sign-in goes straight to the game, otherwise
 * the login form and a waiting window. Every window offers "Play without Steam", and a failed
 * sign-in does too: the game always starts if the player wants it to. "Cancel" starts nothing.
 * The game's Steam session itself is GameLauncher.launchWithSteam / SteamGameSession.
 */
final class SteamPlaytimeLaunch {

    /** Starts the game: {@code playtime} = the setting, {@code login} = with Steam, or null without. */
    interface Launch {
        void start(boolean playtime, SteamLogin login);
    }

    private final Fragment fragment;
    private final Context app;
    private final Launch launch;
    private final Handler main = new Handler(Looper.getMainLooper());
    private SteamPlaytimeSignIn signIn;
    /** An open Steam Guard prompt and its answer, dropped with the sign-in. */
    private AlertDialog guardDialog;
    private CompletableFuture<String> guardCode;
    private boolean launched;

    private SteamPlaytimeLaunch(Fragment fragment, Launch launch) {
        this.fragment = fragment;
        this.app = fragment.requireContext().getApplicationContext();
        this.launch = launch;
    }

    /**
     * Runs {@code launch} right away when playtime is off. Otherwise every start asks first: with a
     * remembered sign-in, "Play with Steam / Play without Steam / Cancel" (as in ValDroid, so a
     * session without Steam is one tap, not a trip to the settings); without one, the sign-in
     * windows (with the new sign-in, or null to play without Steam).
     */
    static void start(Fragment fragment, Launch launch) {
        Context app = fragment.requireContext().getApplicationContext();
        if (!LauncherPreferences.requireSingleton().isSteamPlaytime()) {
            launch.start(false, null);
            return;
        }
        SteamLogin saved = SteamLogin.saved(app);
        if (saved != null) {
            new MaterialAlertDialogBuilder(fragment.requireContext(), R.style.ThemeOverlay_PriDroid_Dialog_Buttons)
                    .setTitle(R.string.steam_playtime_signin_title)
                    .setMessage(R.string.steam_playtime_ask)
                    .setPositiveButton(R.string.steam_playtime_play_with, (d, w) -> {
                        if (fragment.isAdded()) launch.start(true, saved);
                    })
                    .setNeutralButton(R.string.steam_playtime_play_without, (d, w) -> {
                        if (fragment.isAdded()) launch.start(true, null);
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        new SteamPlaytimeLaunch(fragment, launch).askLogin();
    }

    private void launchOnce(SteamLogin login) {
        if (launched || !fragment.isAdded()) return;
        launched = true;
        launch.start(true, login);
    }

    private void stopSignIn() {
        keepAlive(false);
        if (signIn != null) signIn.cancel();
        signIn = null;
        if (guardDialog != null && guardDialog.isShowing()) guardDialog.dismiss();
        guardDialog = null;
        if (guardCode != null) guardCode.complete("");   // frees the sign-in thread
        guardCode = null;
    }

    private void playWithoutSteam() {
        stopSignIn();
        launchOnce(null);
    }

    /** Steam login and password, or play without signing in. */
    private void askLogin() {
        Context ctx = fragment.requireContext();
        int pad = (int) (20 * ctx.getResources().getDisplayMetrics().density);
        LinearLayout form = new LinearLayout(ctx);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(pad, pad / 2, pad, 0);
        form.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        EditText etUser = new EditText(ctx);
        etUser.setHint(R.string.download_user_hint);
        etUser.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etUser.setSaveEnabled(false);
        EditText etPass = new EditText(ctx);
        etPass.setHint(R.string.download_pass_hint);
        etPass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etPass.setSaveEnabled(false);
        CheckBox cbRemember = new CheckBox(ctx);
        cbRemember.setText(R.string.steam_session_remember);
        form.addView(etUser);
        form.addView(etPass);
        form.addView(cbRemember);
        AlertDialog dialog = new MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_PriDroid_Dialog_Buttons)
                .setTitle(R.string.steam_playtime_signin_title)
                .setView(form)
                .setPositiveButton(R.string.steam_sign_in, null)
                .setNeutralButton(R.string.steam_playtime_play_without, (d, w) -> playWithoutSteam())
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(x -> {
            String user = etUser.getText().toString().trim();
            String pass = etPass.getText().toString();
            if (user.isEmpty()) { etUser.setError(app.getString(R.string.steam_required)); return; }
            if (pass.isEmpty()) { etPass.setError(app.getString(R.string.steam_required)); return; }
            dialog.dismiss();
            signIn(SteamLogin.credentials(app, user, pass, cbRemember.isChecked()));
        }));
        dialog.show();
    }

    /** Signs in behind a waiting window, then starts the game with the sign-in. */
    private void signIn(SteamLogin login) {
        Context ctx = fragment.requireContext();
        AlertDialog waiting = new MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_PriDroid_Dialog_Buttons)
                .setTitle(R.string.steam_playtime_signin_title)
                .setMessage(R.string.steam_playtime_step_connect)
                .setCancelable(false)
                .setNeutralButton(R.string.steam_playtime_play_without, (d, w) -> playWithoutSteam())
                .setNegativeButton(android.R.string.cancel, (d, w) -> stopSignIn())
                .create();
        waiting.show();
        // The player may leave for Steam Mobile to approve: keep our process alive meanwhile.
        keepAlive(true);
        signIn = SteamPlaytimeSignIn.start(login, new SteamPlaytimeSignIn.Listener() {
            @Override
            public CompletableFuture<String> requestSteamGuardCode(boolean previousWrong, String email) {
                return askGuardCode(previousWrong, email);
            }

            @Override
            public void onProgress(boolean approve) {
                main.post(() -> {
                    if (waiting.isShowing()) waiting.setMessage(app.getString(approve
                            ? R.string.steam_playtime_step_approve : R.string.steam_playtime_step_connect));
                });
            }

            @Override
            public void onReady(SteamLogin ready) {
                main.post(() -> {
                    keepAlive(false);
                    if (!waiting.isShowing()) return;   // the player already chose in the window
                    waiting.dismiss();
                    launchOnce(ready);
                });
            }

            @Override
            public void onFailed(String message) {
                main.post(() -> {
                    keepAlive(false);
                    if (!waiting.isShowing()) return;
                    waiting.dismiss();
                    if (!fragment.isAdded()) return;
                    new MaterialAlertDialogBuilder(fragment.requireContext(), R.style.ThemeOverlay_PriDroid_Dialog_Buttons)
                            .setMessage(app.getString(R.string.steam_playtime_failed, message))
                            .setPositiveButton(R.string.steam_playtime_play_without, (d, w) -> playWithoutSteam())
                            .setNegativeButton(android.R.string.cancel, null)
                            .show();
                });
            }
        });
    }

    /** The Steam Guard code prompt, as on the Steam screen; "" when the screen is gone. */
    private CompletableFuture<String> askGuardCode(boolean previousWrong, String email) {
        CompletableFuture<String> result = new CompletableFuture<>();
        main.post(() -> {
            if (!fragment.isAdded() || signIn == null) { result.complete(""); return; }
            guardCode = result;
            EditText code = new EditText(fragment.requireContext());
            code.setHint(email != null ? fragment.getString(R.string.steam_guard_email_hint, email)
                    : fragment.getString(R.string.steam_guard_hint));
            code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            guardDialog = new MaterialAlertDialogBuilder(fragment.requireContext(), R.style.ThemeOverlay_PriDroid_Dialog_Buttons)
                    .setTitle(previousWrong ? R.string.steam_guard_wrong : R.string.steam_guard_title)
                    .setView(code)
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok,
                            (d, w) -> result.complete(code.getText().toString().trim()))
                    .show();
        });
        return result;
    }

    /** Not while a download owns the same keep-alive service. */
    private void keepAlive(boolean on) {
        if (SteamDownloadState.get().isDownloading()) return;
        try {
            if (on) DownloadKeepAliveService.start(app, app.getString(R.string.steam_playtime_keepalive));
            else DownloadKeepAliveService.stop(app);
        } catch (Throwable ignored) {}
    }
}
