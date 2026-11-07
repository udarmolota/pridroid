package com.pridroid.fragments;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.pridroid.GameDataTransfer;
import com.pridroid.InstanceSettings;
import com.pridroid.R;
import com.pridroid.game.GameInstance;
import com.pridroid.game.GameInstanceManager;
import com.pridroid.input.InputControlsView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Every import and export in one screen (it used to be six drawer items, each asking for the
 * instance in a dialog): the instance at the top, then one card each for saves, game settings and
 * the on-screen controls layout, each with Import… and Export…. Laid out as ValDroid's transfer
 * screens. Saves and settings use GameDataTransfer's zip format; the controls layout is the
 * instance's controls JSON. Importing overwrites, so it is confirmed first.
 */
public class DataTransferFragment extends Fragment {

    private static final String KIND_SAVES = "saves";
    private static final String KIND_SETTINGS = "settings";
    private static final String KIND_CONTROLS = "controls";

    // The system document picker may recreate this screen: keep what the pending pick is for, so its
    // result can never land in another instance or another kind of data.
    private static final String STATE_KIND = "pridroid.transfer.kind";
    private static final String STATE_INSTANCE = "pridroid.transfer.instance";

    private static final String[] ZIP_MIME =
            { "application/zip", "application/x-zip-compressed", "application/octet-stream" };
    private static final String[] JSON_MIME =
            { "application/json", "text/plain", "application/octet-stream" };

    private Spinner spInstance;
    private final List<GameInstance> instances = new ArrayList<>();
    private String pendingKind;       // which card the pick in flight belongs to
    private String pendingInstance;   // the instance it belongs to

    private final ActivityResultLauncher<String[]> pickImport =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::confirmImport);

    private final ActivityResultLauncher<String> pickExportZip =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/zip"), this::export);

    private final ActivityResultLauncher<String> pickExportJson =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/json"), this::export);

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            pendingKind = savedInstanceState.getString(STATE_KIND);
            pendingInstance = savedInstanceState.getString(STATE_INSTANCE);
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_KIND, pendingKind);
        outState.putString(STATE_INSTANCE, pendingInstance);
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_data_transfer, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        spInstance = v.findViewById(R.id.sp_transfer_instance);
        GameInstanceManager.requireSingleton().reload();
        instances.clear();
        instances.addAll(GameInstanceManager.requireSingleton().getInstances());
        List<String> names = new ArrayList<>();
        // Position 0 is a prompt: with several instances a pre-selected one could move data in or out
        // of the wrong game without the spinner ever being touched. A single one is selected up front.
        names.add(getString(instances.isEmpty() ? R.string.no_instances : R.string.choose_instance_prompt));
        for (GameInstance gi : instances) names.add(gi.getName());
        ArrayAdapter<String> a = new ArrayAdapter<>(requireContext(), android.R.layout.simple_spinner_item, names);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spInstance.setAdapter(a);
        if (instances.size() == 1) spInstance.setSelection(1);

        wire(v, R.id.btn_saves_import, R.id.btn_saves_export, KIND_SAVES);
        wire(v, R.id.btn_settings_import, R.id.btn_settings_export, KIND_SETTINGS);
        wire(v, R.id.btn_controls_import, R.id.btn_controls_export, KIND_CONTROLS);
    }

    private void wire(View v, int importBtn, int exportBtn, String kind) {
        v.findViewById(importBtn).setOnClickListener(b -> {
            GameInstance gi = requireChosen();
            if (gi == null) return;
            pendingKind = kind;
            pendingInstance = gi.getName();
            pickImport.launch(KIND_CONTROLS.equals(kind) ? JSON_MIME : ZIP_MIME);
        });
        v.findViewById(exportBtn).setOnClickListener(b -> {
            GameInstance gi = requireChosen();
            if (gi == null) return;
            pendingKind = kind;
            pendingInstance = gi.getName();
            String base = "pridroid_" + kind + "_" + gi.getName().replaceAll("[^A-Za-z0-9._-]", "_") + "_"
                    + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(new java.util.Date());
            if (KIND_CONTROLS.equals(kind)) pickExportJson.launch(base + ".json");
            else pickExportZip.launch(base + ".zip");
        });
    }

    @Nullable
    private GameInstance current() {
        int i = spInstance.getSelectedItemPosition();
        return (i >= 1 && i <= instances.size()) ? instances.get(i - 1) : null;
    }

    /** The chosen instance; with none chosen says so, for the buttons. */
    @Nullable
    private GameInstance requireChosen() {
        GameInstance gi = current();
        if (gi == null)
            Toast.makeText(requireContext(), instances.isEmpty() ? R.string.no_instances
                    : R.string.choose_instance_needed, Toast.LENGTH_SHORT).show();
        return gi;
    }

    /** Importing overwrites data of the instance: asked first, a stray tap must not do it. */
    private void confirmImport(@Nullable Uri uri) {
        final String kind = pendingKind;
        final String instance = pendingInstance;
        if (uri == null || kind == null || instance == null || !isAdded()) return;
        String file = displayName(uri);
        if (file == null) file = uri.getLastPathSegment();
        int msg = KIND_SAVES.equals(kind) ? R.string.saves_transfer_import_confirm
                : KIND_SETTINGS.equals(kind) ? R.string.settings_transfer_import_confirm
                : R.string.controls_transfer_import_confirm;
        new MaterialAlertDialogBuilder(requireContext())
                .setMessage(getString(msg, file, instance))
                .setPositiveButton(R.string.transfer_import, (d, w) -> {
                    if (KIND_CONTROLS.equals(kind)) importLayout(uri, instance);
                    else importData(uri, new GameInstance(instance), kind);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static String[] parts(String kind) {
        return new String[]{ KIND_SETTINGS.equals(kind) ? GameDataTransfer.CONFIG : GameDataTransfer.SAVES };
    }

    private void importData(Uri uri, GameInstance gi, String kind) {
        final Context app = requireContext().getApplicationContext();
        final File userDir = gi.getUserDataDir();
        final String[] parts = parts(kind);
        new Thread(() -> {
            String msg;
            File cacheZip = new File(app.getCacheDir(), "import_data.zip");
            try (InputStream in = app.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(cacheZip)) {
                if (in == null) throw new java.io.IOException("cannot open the file");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.close();
                GameDataTransfer.Result r = GameDataTransfer.importZip(cacheZip, userDir, parts);
                msg = r.ok() ? app.getString(R.string.transfer_imported, android.text.TextUtils.join(" + ", r.items), gi.getName())
                        : app.getString(R.string.transfer_import_failed, r.error);
            } catch (Exception e) {
                msg = app.getString(R.string.transfer_import_failed, String.valueOf(e.getMessage()));
            } finally {
                //noinspection ResultOfMethodCallIgnored
                cacheZip.delete();
            }
            toastLater(msg);
        }, "data-import").start();
    }

    /** A layout is the instance's controls JSON; it must parse before it replaces the current one. */
    private void importLayout(Uri uri, String instance) {
        final Context app = requireContext().getApplicationContext();
        new Thread(() -> {
            String msg;
            try (InputStream in = app.getContentResolver().openInputStream(uri);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                if (in == null) throw new java.io.IOException("cannot open the file");
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) bos.write(b, 0, n);
                String json = bos.toString("UTF-8");
                // Rejects garbage files before they replace a working layout.
                new com.google.gson.Gson().fromJson(json, com.google.gson.JsonElement.class);
                new InstanceSettings(instance).setControlsJson(json);
                msg = app.getString(R.string.controls_imported, instance);
            } catch (Exception e) {
                msg = app.getString(R.string.controls_import_failed,
                        e.getMessage() == null ? "invalid layout file" : e.getMessage());
            }
            toastLater(msg);
        }, "controls-import").start();
    }

    private void export(@Nullable Uri uri) {
        final String kind = pendingKind;
        final String instance = pendingInstance;
        if (uri == null || kind == null || instance == null || !isAdded()) return;
        final Context app = requireContext().getApplicationContext();
        final GameInstance gi = new GameInstance(instance);
        new Thread(() -> {
            String msg;
            try (OutputStream out = app.getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new java.io.IOException("cannot open the file");
                if (KIND_CONTROLS.equals(kind)) {
                    out.write(layoutJson(app, instance).getBytes(StandardCharsets.UTF_8));
                    msg = app.getString(R.string.controls_exported);
                } else {
                    GameDataTransfer.Result r = GameDataTransfer.export(gi.getUserDataDir(), out, parts(kind));
                    msg = r.ok() ? app.getString(R.string.transfer_exported, android.text.TextUtils.join(" + ", r.items),
                            (int) (r.bytes / 1024))
                            : app.getString(R.string.transfer_export_failed,
                                    r.error != null ? r.error : app.getString(R.string.transfer_nothing_to_export));
                }
            } catch (Exception e) {
                msg = app.getString(R.string.transfer_export_failed, String.valueOf(e.getMessage()));
            }
            toastLater(msg);
        }, "data-export").start();
    }

    /** The instance's layout; InstanceSettings falls back to the global one, then the bundled default. */
    private static String layoutJson(Context app, String instance) throws java.io.IOException {
        String json = new InstanceSettings(instance).getControlsJson();
        if (json != null && !json.trim().isEmpty()) return json;
        try (InputStream in = app.getAssets().open(InputControlsView.DEFAULT_ASSET);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
            return bos.toString("UTF-8");
        }
    }

    private void toastLater(String msg) {
        android.app.Activity a = getActivity();
        if (a != null) a.runOnUiThread(() -> Toast.makeText(a, msg, Toast.LENGTH_LONG).show());
    }

    @Nullable
    private String displayName(Uri uri) {
        try (Cursor c = requireContext().getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) return c.getString(i);
            }
        } catch (Exception ignored) {}
        return null;
    }
}
