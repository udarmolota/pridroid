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
import androidx.navigation.Navigation;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.pridroid.ContentInstaller;
import com.pridroid.GameDataTransfer;
import com.pridroid.InstanceSettings;
import com.pridroid.LauncherPreferences;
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
 * Every import and export in one screen (as in ValDroid, Zomdroid and RimDroid, 2026-11); in the
 * bottom bar. The instance is picked once at the top (the one played last is preselected) and each
 * card has an Import and an Export button; Import picks the file and asks once before it overwrites
 * anything. Saves and game settings are GameDataTransfer's zips of the instance's user data dir
 * (.Prison Architect); the controls layout is the instance's bare controls JSON (InstanceSettings);
 * mods are import only: a mod zip or a zipped GOG DLC installer, installed by ContentInstaller as on
 * the "Install mod / DLC" screen. The custom Vulkan driver is for the whole device and keeps its own
 * screen; the last card leads there.
 */
public class TransferFragment extends Fragment {

    private static final int NONE = 0, SAVES = 1, MODS = 2, SETTINGS = 3, CONTROLS = 4;

    // The system document picker may recreate this screen: keep what the pending pick is for and the
    // instance it belongs to, so its result can never land in another instance or kind of data.
    private static final String STATE_PENDING = "pending";
    private static final String STATE_INSTANCE = "pending_instance";

    private static final String[] ZIP_TYPES = {"application/zip", "application/x-zip-compressed", "application/octet-stream"};
    private static final String[] JSON_TYPES = {"application/json", "text/plain", "application/octet-stream"};

    private Spinner spInstance;
    private boolean hasChooseRow;   // several instances: row 0 is "choose an instance", not one
    private final List<GameInstance> instances = new ArrayList<>();
    /** What the open system picker is for; kept across a recreation of this screen. */
    private int pending = NONE;
    /** The instance the open picker belongs to; kept across a recreation of this screen. */
    @Nullable private String pendingInstance;

    private final ActivityResultLauncher<String[]> pickImport =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::confirmImport);
    private final ActivityResultLauncher<String[]> pickMod =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::importMod);
    private final ActivityResultLauncher<String> exportZip =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/zip"), this::export);
    private final ActivityResultLauncher<String> exportJson =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/json"), this::export);

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            pending = savedInstanceState.getInt(STATE_PENDING, NONE);
            pendingInstance = savedInstanceState.getString(STATE_INSTANCE);
        }
    }

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_transfer, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);

        spInstance = v.findViewById(R.id.sp_transfer_instance);
        GameInstanceManager.requireSingleton().reload();
        instances.clear();
        instances.addAll(GameInstanceManager.requireSingleton().getInstances());
        List<String> names = new ArrayList<>();
        if (instances.isEmpty()) names.add(getString(R.string.no_instances));
        // One instance: it is selected. Several: a "choose" row on top and nothing selected, so an
        // import never lands in an install the player did not pick (current() skips the row).
        hasChooseRow = instances.size() > 1;
        if (hasChooseRow) names.add(getString(R.string.choose_instance_prompt));
        for (GameInstance gi : instances) names.add(gi.getName());
        ArrayAdapter<String> a = new ArrayAdapter<>(requireContext(), android.R.layout.simple_spinner_item, names);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spInstance.setAdapter(a);

        v.findViewById(R.id.btn_transfer_saves_import).setOnClickListener(b -> startImport(SAVES));
        v.findViewById(R.id.btn_transfer_saves_export).setOnClickListener(b -> startExport(SAVES));
        v.findViewById(R.id.btn_transfer_mods_import).setOnClickListener(b -> startImport(MODS));
        v.findViewById(R.id.btn_transfer_settings_import).setOnClickListener(b -> startImport(SETTINGS));
        v.findViewById(R.id.btn_transfer_settings_export).setOnClickListener(b -> startExport(SETTINGS));
        v.findViewById(R.id.btn_transfer_controls_import).setOnClickListener(b -> startImport(CONTROLS));
        v.findViewById(R.id.btn_transfer_controls_export).setOnClickListener(b -> startExport(CONTROLS));
        v.findViewById(R.id.btn_transfer_driver).setOnClickListener(b ->
                Navigation.findNavController(v).navigate(R.id.action_open_custom_driver));
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_PENDING, pending);
        outState.putString(STATE_INSTANCE, pendingInstance);
    }

    @Nullable
    private GameInstance current() {
        int i = spInstance == null ? -1 : spInstance.getSelectedItemPosition() - (hasChooseRow ? 1 : 0);
        return (i >= 0 && i < instances.size()) ? instances.get(i) : null;
    }

    @Nullable
    private GameInstance currentOrToast() {
        GameInstance gi = current();
        if (gi == null) Toast.makeText(requireContext(),
                instances.isEmpty() ? R.string.no_instances : R.string.choose_instance_first,
                Toast.LENGTH_SHORT).show();
        return gi;
    }

    /** Takes the pending pick: what it is for and its instance (null if there is none). */
    @Nullable
    private GameInstance takePending() {
        String name = pendingInstance;
        pendingInstance = null;
        return name == null ? null : new GameInstance(name);
    }

    // ---- import ----

    private void startImport(int what) {
        GameInstance gi = currentOrToast();
        if (gi == null) return;
        pending = what;
        pendingInstance = gi.getName();
        if (what == MODS) pickMod.launch(com.pridroid.C.mime.GAME_ARCHIVE);
        else pickImport.launch(what == CONTROLS ? JSON_TYPES : ZIP_TYPES);
    }

    /** Importing overwrites what the instance has: asked once, a stray tap must not do it. */
    private void confirmImport(@Nullable Uri uri) {
        final int what = pending;
        pending = NONE;
        final GameInstance gi = takePending();
        if (uri == null || gi == null || what == NONE || !isAdded()) return;
        String file = displayName(uri);
        if (file == null) file = uri.getLastPathSegment();
        int text = what == SAVES ? R.string.saves_transfer_import_confirm
                : what == SETTINGS ? R.string.settings_transfer_import_confirm
                : R.string.controls_transfer_import_confirm;
        new MaterialAlertDialogBuilder(requireContext())
                .setMessage(getString(text, file, gi.getName()))
                .setPositiveButton(R.string.transfer_import, (d, w) -> {
                    if (what == CONTROLS) importControls(uri, gi.getName());
                    else importData(uri, gi, what == SAVES ? GameDataTransfer.SAVES : GameDataTransfer.CONFIG);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /**
     * A mod adds to the instance (a mod already there is updated, as with "Install mod / DLC"), so no
     * question first: ContentInstaller says what was installed. A zipped GOG DLC installer is detected
     * and placed by its own layout.
     */
    private void importMod(@Nullable Uri uri) {
        pending = NONE;
        GameInstance gi = takePending();
        if (uri == null || gi == null || !isAdded()) return;
        ContentInstaller.install(requireActivity(), uri, gi, false);
    }

    private void importData(Uri uri, GameInstance gi, String part) {
        final Context app = requireContext().getApplicationContext();
        final File userDir = gi.getUserDataDir();
        new Thread(() -> {
            String msg;
            File cacheZip = new File(app.getCacheDir(), "import_data.zip");
            try (InputStream in = app.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(cacheZip)) {
                if (in == null) throw new java.io.IOException("cannot open the file");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                out.close();
                GameDataTransfer.Result r = GameDataTransfer.importZip(cacheZip, userDir, new String[]{part});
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
    private void importControls(Uri uri, String instance) {
        final Context app = requireContext().getApplicationContext();
        new Thread(() -> {
            String msg;
            try (InputStream in = app.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException("cannot open the file");
                String json = new String(readAll(in), StandardCharsets.UTF_8);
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

    // ---- export ----

    private void startExport(int what) {
        GameInstance gi = currentOrToast();
        if (gi == null) return;
        pending = what;
        pendingInstance = gi.getName();
        String kind = what == SAVES ? "saves" : what == SETTINGS ? "settings" : "controls";
        String base = "pridroid_" + kind + "_" + gi.getName().replaceAll("[^A-Za-z0-9._-]", "_") + "_"
                + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(new java.util.Date());
        if (what == CONTROLS) exportJson.launch(base + ".json");
        else exportZip.launch(base + ".zip");
    }

    private void export(@Nullable Uri uri) {
        final int what = pending;
        pending = NONE;
        final GameInstance gi = takePending();
        if (uri == null || gi == null || what == NONE || !isAdded()) return;
        final Context app = requireContext().getApplicationContext();
        new Thread(() -> {
            String msg;
            try (OutputStream out = app.getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new java.io.IOException("cannot open the file");
                if (what == CONTROLS) {
                    out.write(layoutJson(app, gi.getName()).getBytes(StandardCharsets.UTF_8));
                    msg = app.getString(R.string.controls_exported);
                } else {
                    String part = what == SAVES ? GameDataTransfer.SAVES : GameDataTransfer.CONFIG;
                    GameDataTransfer.Result r = GameDataTransfer.export(gi.getUserDataDir(), out, new String[]{part});
                    msg = r.ok() ? app.getString(R.string.transfer_exported, android.text.TextUtils.join(" + ", r.items),
                            (int) (r.bytes / 1024))
                            : app.getString(R.string.transfer_export_failed,
                                    r.error != null ? r.error : app.getString(R.string.transfer_nothing_to_export));
                }
            } catch (Exception e) {
                msg = app.getString(R.string.transfer_export_failed, String.valueOf(e.getMessage()));
            }
            toastLater(msg);
        }, "transfer-export").start();
    }

    /** The instance's layout; InstanceSettings falls back to the global one, then the bundled default. */
    private static String layoutJson(Context app, String instance) throws java.io.IOException {
        String json = new InstanceSettings(instance).getControlsJson();
        if (json != null && !json.trim().isEmpty()) return json;
        try (InputStream in = app.getAssets().open(InputControlsView.DEFAULT_ASSET)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
    }

    // ---- helpers ----

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) != -1) bos.write(b, 0, n);
        return bos.toByteArray();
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
