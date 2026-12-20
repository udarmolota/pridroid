package com.pridroid.fragments;

import android.content.Context;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import com.pridroid.R;
import com.pridroid.SteamLogin;

/** The Steam account picker of the Steam screen (ported from ValDroid, where the download and Steam
 *  Cloud screens share it): username + password + "Remember", or the remembered account, whose name
 *  opens OK / Forget. */
final class SteamLoginPanel {
    private final Context context;
    private final View credentials, saved;
    private final TextView account;   // the account name, a button: OK / Forget
    private final EditText user, password;
    private final CheckBox remember;
    private SteamLogin displayed;
    /** Told after Forget, so the screen can update what it shows around the panel. */
    private Runnable onForgotten;

    SteamLoginPanel(View root) {
        context = root.getContext();
        credentials = root.findViewById(R.id.steam_credentials);
        saved = root.findViewById(R.id.steam_saved_session);
        account = root.findViewById(R.id.steam_saved_account);
        user = root.findViewById(R.id.steam_user);
        password = root.findViewById(R.id.steam_password);
        remember = root.findViewById(R.id.steam_remember);
        account.setOnClickListener(v -> showAccount());
        refresh();
    }

    void setOnForgotten(Runnable r) { onForgotten = r; }

    void refresh() {
        SteamLogin next = SteamLogin.saved(context);
        if (displayed != null || next != null) {
            user.setText("");
            password.setText("");
            remember.setChecked(false);
        }
        displayed = next;
        credentials.setVisibility(next == null ? View.VISIBLE : View.GONE);
        saved.setVisibility(next == null ? View.GONE : View.VISIBLE);
        account.setText(next == null ? "" : next.accountName());
    }

    /** The remembered account: what is kept, and Forget (off the screen, so not one tap away). */
    private void showAccount() {
        if (displayed == null) return;
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle(displayed.accountName())
                .setMessage(context.getString(R.string.steam_session_account_info, displayed.accountName()))
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(R.string.steam_session_forget, (d, w) -> {
                    if (!SteamLogin.forget(context))
                        Toast.makeText(context, R.string.steam_session_forget_failed, Toast.LENGTH_LONG).show();
                    refresh();
                    if (onForgotten != null) onForgotten.run();
                })
                .show();
    }

    void setEnabled(boolean enabled) {
        user.setEnabled(enabled);
        password.setEnabled(enabled);
        remember.setEnabled(enabled);
        account.setEnabled(enabled);
    }

    SteamLogin takeLogin() {
        if (displayed != null) {
            if (displayed.isCurrent()) return displayed;
            refresh();
            Toast.makeText(context, R.string.steam_session_sign_in_again, Toast.LENGTH_LONG).show();
            return null;
        }
        if (SteamLogin.saved(context) != null) {
            // The other screen just remembered an account. Show it before using it for a transfer.
            refresh();
            return null;
        }
        String name = user.getText().toString().trim();
        String pass = password.getText().toString();
        if (name.isEmpty() || pass.isEmpty()) {
            Toast.makeText(context, R.string.cloud_saves_need_login, Toast.LENGTH_SHORT).show();
            return null;
        }
        password.setText("");
        return SteamLogin.credentials(context, name, pass, remember.isChecked());
    }
}
