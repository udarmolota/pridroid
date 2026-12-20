package com.pridroid.fragments;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.format.DateUtils;
import android.text.method.ScrollingMovementMethod;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputLayout;
import com.pridroid.AppStorage;
import com.pridroid.InstanceSettings;
import com.pridroid.LauncherPreferences;
import com.pridroid.R;
import com.pridroid.SteamAnonModDownloader;
import com.pridroid.SteamCloudSaves;
import com.pridroid.SteamDownloadSpike;
import com.pridroid.SteamDownloadState;
import com.pridroid.SteamLogin;
import com.pridroid.SteamOwnedDlc;
import com.pridroid.StorageAccess;
import com.pridroid.game.GameInstance;
import com.pridroid.game.GameInstanceManager;

import java.io.File;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The bottom bar's Game tab: one Steam page, as in RimDroid's download screen. The shared Steam
 * account panel on top, then three tabs:
 * <ul>
 *   <li>Game: ONE "Download game" button. It signs in first when needed (Steam Mobile approval or a
 *       Steam Guard code) and goes straight on into the download of the Steam Linux build, saves it
 *       as a zip in /Download/PriDroid (All-files access, asked first) and installs a new instance
 *       from that zip; a stopped download is offered again and resumes;</li>
 *   <li>DLC: Steam DLC are unlocked, not downloaded (their content is in the game depot). Per Steam
 *       instance, a switch for every owned DLC; GameLauncher passes the owned ones that are switched
 *       on to our libsteam_api stand-in (PRIDROID_STEAM_DLC) at the next launch;</li>
 *   <li>Mods: the anonymous Workshop downloader by id (no account). The Steam Workshop screen hands
 *       its queue over through {@link #ARG_MOD_IDS};</li>
 *   <li>Cloud: Steam Cloud saves, whole-instance sync, no per-file choice ({@link SteamCloudSaves}).
 *       "List cloud files" signs in and shows every file (path, size, date), read-only. "Download all
 *       to instance" fetches every cloud file that differs into a scratch folder, then places it into
 *       the chosen instance's .Prison Architect folder, with ONE question (Replace all / Keep both /
 *       Skip them) for the names that exist there with other content. "Upload all to cloud" sends
 *       every file of the instance's saves/ and campaign/ that differs, with ONE question (Overwrite /
 *       Only new / Cancel) for the names the cloud holds with other content. Both are confirmed first;
 *       unchanged files are skipped; nothing is deleted, locally or in the cloud.</li>
 * </ul>
 * Every job runs on a worker that reports through SteamDownloadState, so it outlives this screen and
 * comes back to it with its log and progress.
 */
public class SteamFragment extends Fragment implements SteamDownloadState.View {
    /** Workshop ids to download right away, space-separated (from the Steam Workshop screen). */
    public static final String ARG_MOD_IDS = "mod_ids";

    /** Same cap as NewInstanceFragment.MAX_NAME_LEN: the X socket path must fit sun_path. */
    private static final int MAX_NAME_LEN = 40;
    /** Default name of a Steam download; "-2", "-3"... when taken. Same character set as ZIP installs. */
    private static final String STEAM_INSTANCE_NAME = "PrisonArchitect-Steam";
    /** Workshop item links: .../filedetails/?id=N (also with other query parameters before id). */
    private static final Pattern WORKSHOP_LINK_ID = Pattern.compile("[?&]id=(\\d+)");

    private final Handler mainH = new Handler(Looper.getMainLooper());

    /** The tab shown; kept in the fragment, so coming back from a sub-screen keeps it. */
    private int currentTab = R.id.btn_tab_game;
    /** The instance picked on the DLC tab (by name), kept the same way. */
    private String dlcInstance;
    /** The instance picked on the Cloud tab (by name), kept the same way. */
    private String cloudInstance;
    /** A finished cloud download is being placed (its question may be open): do not start it twice. */
    private boolean placingPull;

    private Context appCtx;
    private SteamLoginPanel steamLogin;
    private MaterialButtonToggleGroup toggle;
    private View blockAccount, sectionGame, sectionDlc, sectionMods, sectionModsExtra, sectionCloud;
    private TextView tvState, tvLog, tvDlcChecked;
    private EditText etInstance, etModsIds, etModsBrowserId;
    private TextInputLayout tilInstance;
    private Button btnSignIn, btnDownload, btnCancel, btnDlcCheck, btnModsStart, btnModsBrowser;
    private Button btnCloudDownload, btnCloudUpload;
    private Spinner spCloudInstance;
    /** Names behind spCloudInstance's entries; empty when there is no instance. */
    private final List<String> cloudInstanceNames = new ArrayList<>();
    private ProgressBar progress;
    private View llDlcNoInstance, llDlcInstance;
    private Spinner spDlcInstance;
    private LinearLayout llDlcList;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_steam, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        appCtx = requireContext().getApplicationContext();
        steamLogin = new SteamLoginPanel(v);
        steamLogin.setOnForgotten(this::refreshAccount);
        toggle = v.findViewById(R.id.toggle_steam_tab);
        blockAccount = v.findViewById(R.id.block_steam_account);
        sectionGame = v.findViewById(R.id.section_game);
        sectionDlc = v.findViewById(R.id.section_dlc);
        sectionMods = v.findViewById(R.id.section_mods);
        sectionModsExtra = v.findViewById(R.id.section_mods_extra);
        tvState = v.findViewById(R.id.tv_steam_state);
        tvLog = v.findViewById(R.id.tv_steam_log);
        tvDlcChecked = v.findViewById(R.id.tv_steam_dlc_checked);
        etInstance = v.findViewById(R.id.et_steam_instance);
        tilInstance = v.findViewById(R.id.til_steam_instance);
        etModsIds = v.findViewById(R.id.et_mods_ids);
        etModsBrowserId = v.findViewById(R.id.et_mods_browser_id);
        btnSignIn = v.findViewById(R.id.btn_steam_sign_in);
        btnDownload = v.findViewById(R.id.btn_steam_download);
        btnCancel = v.findViewById(R.id.btn_steam_cancel);
        btnDlcCheck = v.findViewById(R.id.btn_dlc_check);
        btnModsStart = v.findViewById(R.id.btn_mods_start);
        btnModsBrowser = v.findViewById(R.id.btn_mods_browser);
        progress = v.findViewById(R.id.progress_steam);
        llDlcNoInstance = v.findViewById(R.id.ll_dlc_no_instance);
        llDlcInstance = v.findViewById(R.id.ll_dlc_instance);
        spDlcInstance = v.findViewById(R.id.sp_dlc_instance);
        llDlcList = v.findViewById(R.id.ll_dlc_list);
        sectionCloud = v.findViewById(R.id.section_cloud);
        btnCloudDownload = v.findViewById(R.id.btn_cloud_download);
        btnCloudUpload = v.findViewById(R.id.btn_cloud_upload);
        spCloudInstance = v.findViewById(R.id.sp_cloud_instance);

        tvLog.setMovementMethod(new ScrollingMovementMethod());
        btnSignIn.setOnClickListener(x -> startSignIn());
        btnDlcCheck.setOnClickListener(x -> startSignIn());
        btnDownload.setOnClickListener(x -> startDownload());
        btnCancel.setOnClickListener(x -> confirmCancel());
        btnModsStart.setOnClickListener(x -> startMods());
        btnModsBrowser.setOnClickListener(x -> openModInBrowser());
        btnCloudDownload.setOnClickListener(x -> confirmCloudDownload());
        btnCloudUpload.setOnClickListener(x -> confirmCloudUpload());
        v.findViewById(R.id.btn_dlc_go_game).setOnClickListener(x -> toggle.check(R.id.btn_tab_game));
        v.findViewById(R.id.btn_install_content).setOnClickListener(x ->
                androidx.navigation.Navigation.findNavController(x).navigate(R.id.action_open_install));

        // The first free Steam instance name. A stopped download is kept by build, not by instance,
        // so whatever name is given, the next Download continues it: the helper text says so.
        if (etInstance.getText() == null || etInstance.getText().length() == 0) {
            etInstance.setText(freeSteamInstanceName());
            showResumeNote();
        }

        // Game / DLC / Mods / Cloud: swap the visible section. The account is needed for Game, DLC and
        // Cloud; Workshop mods download anonymously (as in RimDroid).
        toggle.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) return;
            currentTab = checkedId;
            showTab(checkedId);
        });

        // Ids from the Steam Workshop screen: open on Mods with them and start (the Workshop screen
        // already asked). Once only: coming back here must not start it again.
        Bundle args = getArguments();
        String queued = args == null ? null : args.getString(ARG_MOD_IDS);
        boolean startQueued = false;
        if (queued != null && !queued.trim().isEmpty()) {
            currentTab = R.id.btn_tab_mods;
            etModsIds.setText(queued.trim());
            args.remove(ARG_MOD_IDS);
            startQueued = !SteamDownloadState.get().isDownloading();
        }
        if (toggle.getCheckedButtonId() == currentTab) showTab(currentTab);
        else toggle.check(currentTab);

        // Re-attach to a sign-in or download already running (the worker outlives this screen).
        SteamDownloadState st = SteamDownloadState.get();
        st.setView(this);
        tvLog.setText(st.getLog());
        scrollLogToBottom();
        boolean busy = st.isDownloading();
        setControlsEnabled(!busy);
        btnCancel.setVisibility(busy ? View.VISIBLE : View.GONE);
        if (busy) {
            progress.setVisibility(View.VISIBLE);
            boolean ind = st.isIndeterminate() || st.getPercent() < 0;
            progress.setIndeterminate(ind);
            if (!ind) progress.setProgress(st.getPercent());
        } else {
            progress.setVisibility(View.GONE);
        }
        refreshAccount();
        refreshDlc();
        refreshCloud();
        if (startQueued) v.post(this::startMods);
        // A cloud download that finished while this screen was away: place its files now.
        if (!busy) v.post(this::placePendingPull);
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshAccount();
        refreshDlc();
        refreshCloud();
    }

    @Override
    public void onDestroyView() {
        SteamDownloadState.get().clearView(this);
        steamLogin = null;
        toggle = null;
        llDlcList = null;
        spCloudInstance = null;
        super.onDestroyView();
    }

    private void showTab(int tab) {
        boolean game = tab == R.id.btn_tab_game;
        boolean dlc = tab == R.id.btn_tab_dlc;
        boolean mods = tab == R.id.btn_tab_mods;
        boolean cloud = tab == R.id.btn_tab_cloud;
        blockAccount.setVisibility(mods ? View.GONE : View.VISIBLE);
        sectionGame.setVisibility(game ? View.VISIBLE : View.GONE);
        sectionDlc.setVisibility(dlc ? View.VISIBLE : View.GONE);
        sectionMods.setVisibility(mods ? View.VISIBLE : View.GONE);
        sectionModsExtra.setVisibility(mods ? View.VISIBLE : View.GONE);
        sectionCloud.setVisibility(cloud ? View.VISIBLE : View.GONE);
        if (dlc) refreshDlc();
        if (cloud) refreshCloud();
    }

    /** The build of a game download that stopped before it was saved as a zip, or null. */
    @Nullable
    private static String stoppedDownload() {
        if (SteamDownloadState.get().isDownloading()) return null;   // that one is running, not stopped
        return SteamDownloadSpike.stoppedDownloadBuild();
    }

    /** "Continues the stopped download" under the name field while one is waiting, else nothing. */
    private void showResumeNote() {
        if (tilInstance == null) return;
        String resume = stoppedDownload();
        tilInstance.setHelperText(resume != null ? getString(R.string.download_resume_note, resume) : null);
    }

    /** "PrisonArchitect-Steam", or "-2", "-3"...: the first name with no instance directory. */
    private static String freeSteamInstanceName() {
        AppStorage storage = AppStorage.requireSingleton();
        if (!storage.getInstanceDir(STEAM_INSTANCE_NAME).exists()) return STEAM_INSTANCE_NAME;
        for (int i = 2; i < 1000; i++) {
            String n = STEAM_INSTANCE_NAME + "-" + i;
            if (!storage.getInstanceDir(n).exists()) return n;
        }
        return STEAM_INSTANCE_NAME;
    }

    private void refreshAccount() {
        if (steamLogin == null) return;
        steamLogin.refresh();
        boolean saved = SteamLogin.saved(appCtx) != null;
        tvState.setText(saved ? R.string.steam_state_saved : R.string.steam_state_signed_out);
        // Signed in: the DLC tab's "Check DLC again" is the sign-in-only action.
        btnSignIn.setVisibility(saved ? View.GONE : View.VISIBLE);
    }

    // ---- DLC tab ----

    /** Installed instances that are Steam builds (they carry libsteam_api.so). */
    private static List<GameInstance> steamInstances() {
        GameInstanceManager m = GameInstanceManager.requireSingleton();
        m.reload();
        List<GameInstance> out = new ArrayList<>();
        for (GameInstance gi : m.getInstances()) if (gi.getSteamStubPath() != null) out.add(gi);
        return out;
    }

    private void refreshDlc() {
        if (llDlcList == null || !isAdded()) return;
        long checked = SteamOwnedDlc.checkedAt(appCtx);
        if (checked == 0L) {
            tvDlcChecked.setText(R.string.steam_dlc_never);
        } else {
            tvDlcChecked.setText(getString(R.string.steam_dlc_checked,
                    DateUtils.getRelativeTimeSpanString(checked, System.currentTimeMillis(),
                            DateUtils.MINUTE_IN_MILLIS)));
        }

        List<GameInstance> steam = steamInstances();
        boolean none = steam.isEmpty();
        llDlcNoInstance.setVisibility(none ? View.VISIBLE : View.GONE);
        llDlcInstance.setVisibility(none ? View.GONE : View.VISIBLE);
        if (none) { llDlcList.removeAllViews(); return; }

        List<String> names = new ArrayList<>();
        for (GameInstance gi : steam) names.add(gi.getName());
        // One Steam instance: it is the only choice, so it is chosen. Several: nothing is chosen until
        // the player picks one (a "choose" row on top), so no switch ever lands on the wrong install.
        boolean prompt = names.size() > 1;
        if (dlcInstance != null && !names.contains(dlcInstance)) dlcInstance = null;
        if (!prompt) dlcInstance = names.get(0);
        List<String> shown = new ArrayList<>();
        if (prompt) shown.add(getString(R.string.choose_instance_prompt));
        shown.addAll(names);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(requireContext(),
                android.R.layout.simple_spinner_item, shown);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spDlcInstance.setOnItemSelectedListener(null);
        spDlcInstance.setAdapter(adapter);
        spDlcInstance.setSelection(dlcInstance == null ? 0 : shown.indexOf(dlcInstance), false);
        spDlcInstance.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                String picked = prompt && pos == 0 ? null : shown.get(pos);
                if (java.util.Objects.equals(picked, dlcInstance)) return;
                dlcInstance = picked;
                fillDlcRows();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        fillDlcRows();
    }

    /** One row per DLC: a switch for an owned one, a greyed name for the rest. None until an
     *  instance is chosen. */
    private void fillDlcRows() {
        if (llDlcList == null) return;
        llDlcList.removeAllViews();
        if (dlcInstance == null) return;
        Set<Integer> owned = SteamOwnedDlc.owned(appCtx);
        InstanceSettings settings = new GameInstance(dlcInstance).settings();
        Set<Integer> off = settings.getDisabledDlc();
        Context ctx = requireContext();
        int pad = Math.round(4 * getResources().getDisplayMetrics().density);
        for (SteamOwnedDlc.Dlc d : SteamOwnedDlc.ALL) {
            if (owned.contains(d.appId)) {
                MaterialSwitch sw = new MaterialSwitch(ctx);
                sw.setText(d.name);
                sw.setChecked(!off.contains(d.appId));
                final int appId = d.appId;
                sw.setOnCheckedChangeListener((b, on) -> settings.setDlcEnabled(appId, on));
                llDlcList.addView(sw, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            } else {
                TextView tv = new TextView(ctx);
                tv.setText(getString(R.string.steam_dlc_not_owned, d.name));
                tv.setAlpha(0.5f);
                tv.setPadding(0, pad * 2, 0, pad * 2);
                tv.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
                llDlcList.addView(tv);
            }
        }
    }

    // ---- Cloud tab (Steam Cloud saves: whole-instance download and upload) ----

    /** The listing (if any), the instance picker and the buttons' state. */
    private void refreshCloud() {
        if (spCloudInstance == null || !isAdded()) return;
        // Every instance, Steam or GOG: the saves are the same game's either way.
        GameInstanceManager m = GameInstanceManager.requireSingleton();
        m.reload();
        cloudInstanceNames.clear();
        for (GameInstance gi : m.getInstances()) cloudInstanceNames.add(gi.getName());
        boolean none = cloudInstanceNames.isEmpty();
        // One instance: chosen. Several: a "choose" row on top and nothing chosen until the player
        // picks, so cloud files never land in an install nobody looked at.
        boolean prompt = cloudInstanceNames.size() > 1;
        if (cloudInstance != null && !cloudInstanceNames.contains(cloudInstance)) cloudInstance = null;
        if (cloudInstanceNames.size() == 1) cloudInstance = cloudInstanceNames.get(0);
        List<String> shown = new ArrayList<>();
        if (none) shown.add(getString(R.string.cloud_saves_no_instances));
        if (prompt) shown.add(getString(R.string.choose_instance_prompt));
        shown.addAll(cloudInstanceNames);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(requireContext(),
                android.R.layout.simple_spinner_item, shown);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spCloudInstance.setOnItemSelectedListener(null);
        spCloudInstance.setAdapter(adapter);
        spCloudInstance.setSelection(cloudInstance == null ? 0 : shown.indexOf(cloudInstance), false);
        spCloudInstance.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (none) return;
                cloudInstance = prompt && pos == 0 ? null : shown.get(pos);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        boolean idle = !SteamDownloadState.get().isDownloading();
        spCloudInstance.setEnabled(idle && !none);
        btnCloudDownload.setEnabled(idle && !none);
        btnCloudUpload.setEnabled(idle && !none);
    }

    /** The chosen instance, or null after telling the player to choose one. */
    @Nullable
    private String chosenCloudInstance() {
        if (cloudInstance == null || !cloudInstanceNames.contains(cloudInstance)) {
            Toast.makeText(requireContext(), R.string.choose_instance_first, Toast.LENGTH_SHORT).show();
            return null;
        }
        return cloudInstance;
    }

    /** Say what a download does, then do it. */
    private void confirmCloudDownload() {
        if (SteamDownloadState.get().isDownloading()) return;
        String instance = chosenCloudInstance();
        if (instance == null) return;
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireActivity())
                .setTitle(R.string.cloud_download_confirm_title)
                .setMessage(withInstanceAccent(R.string.cloud_download_confirm_msg, instance))
                .setPositiveButton(R.string.cloud_download_go, (d, w) -> startCloudDownload(instance))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Sign in and download every cloud file that differs from the instance's copy. */
    private void startCloudDownload(String instance) {
        if (!isAdded() || SteamDownloadState.get().isDownloading()) return;
        SteamLogin login = steamLogin.takeLogin();
        if (login == null) return;
        SteamDownloadState st = SteamDownloadState.get();
        SteamCloudSaves job = SteamCloudSaves.pull(appCtx, login, instance, st);
        st.begin(appCtx, null);
        st.setActive(job);
        beginUi();
        new Thread(job, "pd-steam-cloud-pull").start();
    }

    /** Say plainly what an upload does (every save, the PC loads them next), then do it. */
    private void confirmCloudUpload() {
        if (SteamDownloadState.get().isDownloading()) return;
        String instance = chosenCloudInstance();
        if (instance == null) return;
        if (SteamCloudSaves.localSaveFiles(new GameInstance(instance).getUserDataDir()).isEmpty()) {
            Toast.makeText(requireContext(), getString(R.string.cloud_upload_nothing, instance),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireActivity())
                .setTitle(R.string.cloud_upload_confirm_title)
                .setMessage(withInstanceAccent(R.string.cloud_upload_confirm_msg, instance))
                .setPositiveButton(R.string.cloud_upload_go, (d, w) -> startCloudUpload(instance))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** The message with the instance name in the accent colour and bold. The default instance is
     *  called "PrisonArchitect", which in plain text read like the game, not the install. */
    private CharSequence withInstanceAccent(int msgRes, String instance) {
        String text = getString(msgRes, instance);
        android.text.SpannableString s = new android.text.SpannableString(text);
        int at = text.indexOf(instance);
        if (at >= 0) {
            int accent = com.google.android.material.color.MaterialColors.getColor(
                    requireView(), androidx.appcompat.R.attr.colorPrimary);
            int end = at + instance.length();
            s.setSpan(new android.text.style.ForegroundColorSpan(accent), at, end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            s.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), at, end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return s;
    }

    /** Sign in and upload every save file of the instance that differs from its cloud copy. */
    private void startCloudUpload(String instance) {
        if (!isAdded() || SteamDownloadState.get().isDownloading()) return;
        SteamLogin login = steamLogin.takeLogin();
        if (login == null) return;
        SteamDownloadState st = SteamDownloadState.get();
        SteamCloudSaves job = SteamCloudSaves.push(login, instance, st::askCloudOverwrite, st);
        st.begin(appCtx, null);
        st.setActive(job);
        beginUi();
        new Thread(job, "pd-steam-cloud-push").start();
    }

    /** "a\nb\nc", at most 12 names, then "… and N more". */
    private String nameList(List<String> names) {
        final int max = 12;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size() && i < max; i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(names.get(i));
        }
        if (names.size() > max) sb.append('\n').append(appCtx.getString(R.string.cloud_more, names.size() - max));
        return sb.toString();
    }

    // ---- placing a finished cloud download: offline, after the Steam session is gone ----

    private static final int PLACE_REPLACE = 0, PLACE_BOTH = 1, PLACE_SKIP = 2;

    /**
     * Place what a finished cloud download left in its scratch folder, if anything. New names go in
     * at once; names that exist here with other content get ONE question for all of them. Files that
     * are already identical are left alone, so placing again after an interruption changes nothing.
     */
    private void placePendingPull() {
        if (!isAdded() || placingPull || SteamDownloadState.get().isDownloading()) return;
        SteamCloudSaves.PendingPull pull = SteamCloudSaves.peekPendingPull();
        if (pull == null) return;
        placingPull = true;
        File userData = new GameInstance(pull.instanceName).getUserDataDir();
        List<String> rels = new ArrayList<>();
        SteamCloudSaves.collectFiles(pull.scratchDir, "", rels);
        java.util.Collections.sort(rels);
        int[] tally = {0, 0};   // {copied, skipped}
        List<String> clashes = new ArrayList<>();
        for (String rel : rels) {
            File src = new File(pull.scratchDir, rel);
            File dest = new File(userData, rel);
            if (!dest.exists()) copyInto(src, dest, rel, "created", tally);
            else if (sameFile(src, dest)) android.util.Log.i(SteamCloudSaves.TAG, "PLACE skipped (same content): " + rel);
            else clashes.add(rel);
        }
        if (clashes.isEmpty()) {
            finishPlacing(pull, tally);
            return;
        }
        setControlsEnabled(false);
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireActivity())
                .setTitle(getString(R.string.cloud_pull_clash_title, clashes.size()))
                .setMessage(getString(R.string.cloud_pull_clash_msg, nameList(clashes)))
                .setCancelable(false)
                .setPositiveButton(R.string.cloud_pull_replace_all,
                        (d, w) -> placeClashes(pull, userData, clashes, PLACE_REPLACE, tally))
                .setNeutralButton(R.string.cloud_saves_clash_both,
                        (d, w) -> placeClashes(pull, userData, clashes, PLACE_BOTH, tally))
                .setNegativeButton(R.string.cloud_pull_skip_them,
                        (d, w) -> placeClashes(pull, userData, clashes, PLACE_SKIP, tally))
                .show();
    }

    /** Apply the one answer to every clashing name. Needs no view: the dialog may outlive it. */
    private void placeClashes(SteamCloudSaves.PendingPull pull, File userData, List<String> clashes,
                              int how, int[] tally) {
        for (String rel : clashes) {
            File src = new File(pull.scratchDir, rel);
            File dest = new File(userData, rel);
            if (how == PLACE_REPLACE) {
                copyInto(src, dest, rel, "replaced", tally);
            } else if (how == PLACE_BOTH) {
                File renamed = uniqueName(dest);
                String parent = rel.contains("/") ? rel.substring(0, rel.lastIndexOf('/') + 1) : "";
                copyInto(src, renamed, parent + renamed.getName(), "created (kept both)", tally);
            } else {
                SteamDownloadState.get().onProgress(appCtx.getString(R.string.cloud_saves_log_skipped, rel));
                android.util.Log.i(SteamCloudSaves.TAG, "PLACE skipped (kept the local file): " + rel
                        + "  " + src.length() + " B");
                tally[1]++;
            }
        }
        finishPlacing(pull, tally);
    }

    private void finishPlacing(SteamCloudSaves.PendingPull pull, int[] tally) {
        SteamCloudSaves.finishPendingPull(pull);
        placingPull = false;
        String msg = appCtx.getString(R.string.cloud_saves_place_done, tally[0], tally[1], pull.instanceName);
        android.util.Log.i(SteamCloudSaves.TAG, "PLACE result: " + tally[0] + " copied, " + tally[1] + " skipped");
        SteamDownloadState.get().onProgress(msg);
        setControlsEnabled(!SteamDownloadState.get().isDownloading());
        Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show();
    }

    /** Same bytes? Sizes first, then SHA-1; false whenever it cannot be told. */
    private static boolean sameFile(File a, File b) {
        if (a.length() != b.length()) return false;
        byte[] sa = sha1(a), sb = sha1(b);
        return sa != null && java.util.Arrays.equals(sa, sb);
    }

    @Nullable
    private static byte[] sha1(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            return md.digest();
        } catch (Throwable t) {
            return null;
        }
    }

    /** "Jail.prison" -> "Jail (from cloud).prison", and "… 2" etc. if that is taken too. */
    private File uniqueName(File dest) {
        String filename = dest.getName();
        int dot = filename.lastIndexOf('.');
        String base = dot > 0 ? filename.substring(0, dot) : filename;
        String ext = dot > 0 ? filename.substring(dot) : "";
        String suffix = appCtx.getString(R.string.cloud_saves_from_cloud_suffix);
        File dir = dest.getParentFile();
        File f = new File(dir, base + " " + suffix + ext);
        for (int n = 2; f.exists(); n++) f = new File(dir, base + " " + suffix + " " + n + ext);
        return f;
    }

    /** Copy one downloaded file into the instance, keeping the cloud's date. Overwrites only on Replace. */
    private void copyInto(File src, File dest, String rel, String what, int[] tally) {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory()) //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        try (java.io.FileInputStream in = new java.io.FileInputStream(src);
             java.io.FileOutputStream out = new java.io.FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        } catch (Throwable t) {
            SteamDownloadState.get().onProgress("FAILED " + rel + ": " + t);
            android.util.Log.w(SteamCloudSaves.TAG, "PLACE failed: " + rel + ": " + t);
            tally[1]++;
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        dest.setLastModified(src.lastModified());
        tally[0]++;
        SteamDownloadState.get().onProgress(appCtx.getString(R.string.cloud_saves_log_placed, rel));
        android.util.Log.i(SteamCloudSaves.TAG, "PLACE " + what + ": .Prison Architect/" + rel
                + "  " + dest.length() + " B");
    }


    // ---- actions ----

    /** Sign in only: logs on and re-reads the owned DLC (and remembers the session if ticked). */
    private void startSignIn() {
        if (SteamDownloadState.get().isDownloading()) return;
        SteamLogin login = steamLogin.takeLogin();
        if (login == null) return;
        SteamDownloadState st = SteamDownloadState.get();
        SteamDownloadSpike job = SteamDownloadSpike.signIn(appCtx, login, st);
        st.begin(appCtx, null);
        st.setActive(job);
        beginUi();
        new Thread(job, "pd-steam-signin").start();
    }

    /**
     * The one Game action. The download job signs in by itself (the remembered session, or the
     * typed account with Steam Mobile approval or a Steam Guard code) and then downloads, so no
     * separate sign-in tap is needed.
     */
    private void startDownload() {
        if (SteamDownloadState.get().isDownloading()) return;
        String name = etInstance.getText() == null ? "" : etInstance.getText().toString().trim();
        if (name.isEmpty()) { etInstance.setError(getString(R.string.error_name_required)); return; }
        if (name.contains("/") || name.equals(".") || name.equals("..")) {
            etInstance.setError(getString(R.string.steam_instance_invalid));
            return;
        }
        if (name.length() > MAX_NAME_LEN) {
            etInstance.setError(getString(R.string.error_name_too_long, MAX_NAME_LEN));
            return;
        }
        File dir = AppStorage.requireSingleton().getInstanceDir(name);
        String[] kids = dir.isDirectory() ? dir.list() : null;
        if (kids != null && kids.length > 0) {
            etInstance.setError(getString(R.string.steam_instance_exists));
            return;
        }
        // The game zip lands in the public /Download folder → needs All-files access on Android 11+.
        // Asked before the sign-in, so a long download never ends on a zip it may not write.
        if (!StorageAccess.hasAllFilesAccess()) {
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireActivity())
                    .setTitle(R.string.steam_storage_title)
                    .setMessage(R.string.steam_storage_game)
                    .setPositiveButton(R.string.steam_storage_grant,
                            (d, w) -> StorageAccess.requestAllFilesAccess(requireActivity()))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        SteamLogin login = steamLogin.takeLogin();
        if (login == null) return;
        SteamDownloadState st = SteamDownloadState.get();
        SteamDownloadSpike job = new SteamDownloadSpike(appCtx, login, name, st);
        st.begin(appCtx, name);   // adviseInstance = name → recommended GPU driver set on success
        st.setActive(job);
        beginUi();
        new Thread(job, "pd-steam-download").start();
    }

    // ---- Mods (by Workshop id) — anonymous, no login; Prison Architect items only. Items that
    //      cannot be fetched that way fall back to the browser/ggntw option below. ----
    private void startMods() {
        if (!isAdded() || SteamDownloadState.get().isDownloading()) return;
        List<Long> ids = parseWorkshopIds(text(etModsIds));
        if (ids.isEmpty()) {
            Toast.makeText(requireContext(), "Enter a Workshop ID (the number from the URL)", Toast.LENGTH_SHORT).show();
            return;
        }

        // Mods zip into the public /Download folder → needs All-files access on Android 11+.
        if (!StorageAccess.hasAllFilesAccess()) {
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireActivity())
                    .setTitle("Storage access needed")
                    .setMessage("Mods are saved as zips into the public Download folder so you can see, "
                            + "share and reuse them. Please grant \"All files access\" to PriDroid, "
                            + "then tap Download again.")
                    .setPositiveButton("Grant", (d, w) -> StorageAccess.requestAllFilesAccess(requireActivity()))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }

        SteamDownloadState st = SteamDownloadState.get();
        SteamAnonModDownloader dl = new SteamAnonModDownloader(ids, st);
        st.begin(appCtx, null);
        st.setActive(dl);
        beginUi();
        new Thread(dl, "pd-anon-mod").start();
    }

    /** Workshop ids from bare numbers and from item links (…/filedetails/?id=N), in order, once each. */
    static List<Long> parseWorkshopIds(String text) {
        List<Long> ids = new ArrayList<>();
        for (String tok : text.split("[\\s,;]+")) {
            if (tok.isEmpty()) continue;
            String digits = null;
            Matcher m = WORKSHOP_LINK_ID.matcher(tok);
            if (m.find()) digits = m.group(1);
            else if (tok.matches("\\d+")) digits = tok;
            if (digits == null) continue;
            try {
                long id = Long.parseLong(digits);
                if (id > 0 && !ids.contains(id)) ids.add(id);
            } catch (NumberFormatException ignored) { /* too long */ }
        }
        return ids;
    }

    // ---- Mods without login: ask the ggntw.com third-party service for a download link, open it in the
    //      browser (same approach as Zomdroid). The user downloads the .zip there, then Installs it. ----
    private void openModInBrowser() {
        final String id = text(etModsBrowserId);
        if (id.isEmpty()) {
            Toast.makeText(requireContext(), "Enter a Workshop ID", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(requireContext(), "Requesting download link…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String resultUrl = null, err = null;
            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                        new java.net.URL("https://api.ggntw.com/steam.request").openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Accept", "application/json, text/plain, */*");
                conn.setRequestProperty("Origin", "https://ggntw.com");
                conn.setRequestProperty("Referer", "https://ggntw.com/");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);
                conn.setDoOutput(true);
                String body = new org.json.JSONObject().put("url",
                        "https://steamcommunity.com/sharedfiles/filedetails/?id=" + id).toString();
                conn.getOutputStream().write(body.getBytes("UTF-8"));
                int code = conn.getResponseCode();
                java.io.InputStream is = code == 200 ? conn.getInputStream() : conn.getErrorStream();
                java.util.Scanner sc = new java.util.Scanner(is).useDelimiter("\\A");
                String resp = sc.hasNext() ? sc.next() : "";
                sc.close();
                conn.disconnect();
                if (resp.startsWith("http")) {
                    resultUrl = resp.trim();
                } else {
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(resp);
                        resultUrl = o.optString("url", o.optString("link", null));
                    } catch (Exception ignored) {}
                }
                if (resultUrl == null || resultUrl.isEmpty()) err = "service returned: " + resp;
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String fUrl = resultUrl, fErr = err;
            mainH.post(() -> {
                if (!isAdded()) return;
                if (fUrl != null && !fUrl.isEmpty()) {
                    try {
                        startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(fUrl)));
                    } catch (Exception e) {
                        Toast.makeText(requireContext(), "Can't open browser: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                } else {
                    Toast.makeText(requireContext(), "Download link failed — " + (fErr != null ? fErr : "no link"),
                            Toast.LENGTH_LONG).show();
                }
            });
        }, "pd-ggntw").start();
    }

    private void confirmCancel() {
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireActivity())
                .setMessage(R.string.download_cancel_confirm)
                .setPositiveButton(R.string.download_cancel, (d, w) -> SteamDownloadState.get().cancel())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void beginUi() {
        setControlsEnabled(false);
        btnCancel.setVisibility(View.VISIBLE);
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(true);   // until the first real percent arrives
        tvLog.setText("");                 // SteamDownloadState already cleared its log in begin()
    }

    /** Enable/disable the start controls (everything except Cancel and the DLC switches). */
    private void setControlsEnabled(boolean enabled) {
        if (btnSignIn != null) btnSignIn.setEnabled(enabled);
        if (btnDownload != null) btnDownload.setEnabled(enabled);
        if (btnDlcCheck != null) btnDlcCheck.setEnabled(enabled);
        if (btnModsStart != null) btnModsStart.setEnabled(enabled);
        if (btnModsBrowser != null) btnModsBrowser.setEnabled(enabled);
        if (btnCloudDownload != null) btnCloudDownload.setEnabled(enabled && !cloudInstanceNames.isEmpty());
        if (btnCloudUpload != null) btnCloudUpload.setEnabled(enabled && !cloudInstanceNames.isEmpty());
        if (spCloudInstance != null) spCloudInstance.setEnabled(enabled && !cloudInstanceNames.isEmpty());
        if (etModsIds != null) etModsIds.setEnabled(enabled);
        if (etInstance != null) etInstance.setEnabled(enabled);
        if (steamLogin != null) steamLogin.setEnabled(enabled);
    }

    // ---- SteamDownloadState.View (already on the main thread) ----

    @Override
    public void onLog(CharSequence fullLog) {
        if (tvLog == null) return;
        tvLog.setText(fullLog);
        scrollLogToBottom();
    }

    @Override
    public void onPercent(int percent, boolean indeterminate) {
        if (progress == null) return;
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(indeterminate);
        if (!indeterminate) progress.setProgress(Math.max(0, Math.min(100, percent)));
    }

    @Override
    public void onFinished(String message) {
        setControlsEnabled(true);
        if (progress != null) progress.setVisibility(View.GONE);
        if (btnCancel != null) btnCancel.setVisibility(View.GONE);
        refreshAccount();
        refreshDlc();
        refreshCloud();
        if (etInstance != null && tilInstance != null) {
            // A finished install took the name: offer the next free one. The note follows the staging
            // folder: shown while a stopped download waits, gone once it was saved as a zip.
            String name = text(etInstance);
            if (!name.isEmpty() && AppStorage.requireSingleton().getInstanceDir(name).exists())
                etInstance.setText(freeSteamInstanceName());
            showResumeNote();
        }
        if (isAdded()) Toast.makeText(appCtx, message, Toast.LENGTH_LONG).show();
        // The worker already applied the driver recommendation; only its explanation is shown here.
        com.pridroid.GpuDriverAdvisor.Result driver = SteamDownloadState.get().takeDriverResult();
        if (driver != null && driver.applied && isAdded()) {
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireActivity())
                    .setTitle(R.string.driver_auto_set_title)
                    .setMessage(getString(R.string.driver_auto_set, driver.gpuName, driver.driverLabel))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        }
        placePendingPull();
    }

    @Override
    public CompletableFuture<String> requestSteamGuardCode(boolean prevWrong, String email) {
        final CompletableFuture<String> fut = new CompletableFuture<>();
        mainH.post(() -> {
            if (!isAdded()) { fut.complete(""); return; }
            final EditText etCode = new EditText(requireActivity());
            etCode.setHint(email != null ? getString(R.string.steam_guard_email_hint, email)
                    : getString(R.string.steam_guard_hint));
            etCode.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireActivity())
                    .setTitle(prevWrong ? R.string.steam_guard_wrong : R.string.steam_guard_title)
                    .setView(etCode)
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok, (d, w) -> fut.complete(etCode.getText().toString().trim()))
                    .show();
        });
        return fut;
    }

    @Override
    public void askCloudOverwrite(List<String> names, CompletableFuture<Integer> answer) {
        if (!isAdded() || answer.isDone()) return;   // asked again when the screen is back
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(requireActivity())
                .setTitle(getString(R.string.cloud_push_clash_title, names.size()))
                .setMessage(getString(R.string.cloud_push_clash_msg, nameList(names)))
                .setCancelable(false)
                .setPositiveButton(R.string.cloud_push_overwrite,
                        (d, w) -> answer.complete(SteamCloudSaves.PUSH_OVERWRITE))
                .setNeutralButton(R.string.cloud_push_only_new,
                        (d, w) -> answer.complete(SteamCloudSaves.PUSH_ONLY_NEW))
                .setNegativeButton(android.R.string.cancel,
                        (d, w) -> answer.complete(SteamCloudSaves.PUSH_CANCEL))
                .show();
    }

    private void scrollLogToBottom() {
        if (tvLog == null) return;
        android.text.Layout layout = tvLog.getLayout();
        if (layout != null) {
            int y = layout.getLineTop(tvLog.getLineCount()) - tvLog.getHeight();
            tvLog.scrollTo(0, Math.max(0, y));
        }
    }

    private static String text(EditText e) {
        return e.getText() == null ? "" : e.getText().toString().trim();
    }
}
