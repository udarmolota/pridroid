package com.pridroid.fragments;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.pridroid.LauncherPreferences;
import com.pridroid.R;
import com.pridroid.SteamAchievementList;
import com.pridroid.SteamGameSession;
import com.pridroid.SteamLogin;
import com.pridroid.SteamStatsSync;
import com.pridroid.game.GameInstance;
import com.pridroid.game.GameInstanceManager;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

/**
 * "Online & achievements" from the drawer (as ValDroid's screen of that name, without crossplay):
 * <ul>
 *   <li>"Count playtime on Steam", one launcher-wide setting (LauncherPreferences). When on, Play
 *       signs in to Steam first (SteamPlaytimeLaunch);</li>
 *   <li>the Steam achievements of a Steam instance, from the last sync (SteamAchievementList) plus
 *       the ones the game marked on the phone since, which go out at the next sync. Viewing needs no
 *       sign-in; "Sync now" runs SteamStatsSync with the remembered Steam sign-in
 *       (SteamGameSession.syncNow).</li>
 * </ul>
 */
public class OnlineFragment extends Fragment {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<String> instanceNames = new ArrayList<>();
    private String instance;
    private View llInstance;
    private Spinner spInstance;
    private TextView tvSummary, tvStatus;
    private Button btnSync;
    private LinearLayout llList;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_online, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(v, savedInstanceState);
        android.widget.Switch swPlaytime = v.findViewById(R.id.sw_steam_playtime);
        swPlaytime.setChecked(LauncherPreferences.requireSingleton().isSteamPlaytime());
        swPlaytime.setOnCheckedChangeListener((b, on) -> LauncherPreferences.requireSingleton().setSteamPlaytime(on));
        llInstance = v.findViewById(R.id.ll_ach_instance);
        spInstance = v.findViewById(R.id.sp_ach_instance);
        tvSummary = v.findViewById(R.id.tv_ach_summary);
        tvStatus = v.findViewById(R.id.tv_ach_status);
        btnSync = v.findViewById(R.id.btn_ach_sync);
        llList = v.findViewById(R.id.ll_ach_list);
        btnSync.setOnClickListener(x -> syncNow());
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshInstances();   // a game may have marked some meanwhile
    }

    @Override
    public void onDestroyView() {
        llList = null;
        super.onDestroyView();
    }

    /**
     * Steam instances (they carry libsteam_api.so). One instance: chosen. Several: a "choose" row on
     * top and nothing chosen until the player picks one (as the Steam screen's DLC and Cloud pickers).
     */
    private void refreshInstances() {
        GameInstanceManager m = GameInstanceManager.requireSingleton();
        m.reload();
        instanceNames.clear();
        for (GameInstance gi : m.getInstances()) if (gi.getSteamStubPath() != null) instanceNames.add(gi.getName());
        boolean prompt = instanceNames.size() > 1;
        if (instance != null && !instanceNames.contains(instance)) instance = null;
        if (instanceNames.size() == 1) instance = instanceNames.get(0);
        llInstance.setVisibility(instanceNames.isEmpty() ? View.GONE : View.VISIBLE);
        List<String> shown = new ArrayList<>();
        if (prompt) shown.add(getString(R.string.choose_instance_prompt));
        shown.addAll(instanceNames);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(requireContext(),
                android.R.layout.simple_spinner_item, shown);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spInstance.setOnItemSelectedListener(null);
        spInstance.setAdapter(adapter);
        if (!shown.isEmpty()) spInstance.setSelection(instance == null ? 0 : shown.indexOf(instance), false);
        spInstance.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                String picked = prompt && pos == 0 ? null : shown.get(pos);
                if (java.util.Objects.equals(picked, instance)) return;
                instance = picked;
                tvStatus.setVisibility(View.GONE);
                fill();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        fill();
    }

    @Nullable
    private GameInstance current() {
        return instance == null ? null : new GameInstance(instance);
    }

    private void fill() {
        if (llList == null) return;
        llList.removeAllViews();
        GameInstance gi = current();
        boolean signedIn = SteamLogin.saved(requireContext()) != null;
        btnSync.setEnabled(gi != null && !SteamGameSession.isSyncNowRunning());
        if (gi == null) {
            tvSummary.setText(instanceNames.isEmpty() ? R.string.steam_achievements_no_instance
                    : R.string.steam_achievements_choose);
            btnSync.setEnabled(false);
            return;
        }
        SteamAchievementList l = SteamAchievementList.load(SteamStatsSync.statsFile(gi));
        int dim = tvSummary.getCurrentTextColor() & 0xB3FFFFFF;
        SpannableStringBuilder sb = new SpannableStringBuilder();
        if (l.synced > 0) {
            String when = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(new Date(l.synced * 1000));
            sb.append("🏆  ").append(getString(R.string.steam_achievements_summary, l.unlocked, l.entries.size()));
            if (l.pending > 0) sb.append('\n').append(getString(R.string.steam_achievements_pending, l.pending));
            int start = sb.length();
            sb.append('\n').append(getString(R.string.steam_achievements_updated, when));
            sb.setSpan(new AbsoluteSizeSpan(12, true), start, sb.length(), 0);
            sb.setSpan(new ForegroundColorSpan(dim), start, sb.length(), 0);
        } else {
            sb.append(getString(R.string.steam_achievements_never));
        }
        if (!signedIn) sb.append("\n\n").append(getString(R.string.steam_achievements_need_signin));
        tvSummary.setText(sb);

        // Unlocked first (newest first), then the ones waiting to be sent, then the locked ones.
        List<SteamAchievementList.Entry> sorted = new ArrayList<>(l.entries);
        Collections.sort(sorted, (a, b) -> {
            int ra = a.unlocked ? 0 : a.pending ? 1 : 2, rb = b.unlocked ? 0 : b.pending ? 1 : 2;
            if (ra != rb) return ra - rb;
            return Long.compare(b.time, a.time);
        });
        DateFormat df = DateFormat.getDateInstance(DateFormat.MEDIUM);
        int pad = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 6, getResources().getDisplayMetrics());
        for (SteamAchievementList.Entry e : sorted) {
            String note = e.unlocked ? (e.time > 0 ? df.format(new Date(e.time * 1000)) : null)
                    : e.pending ? getString(R.string.steam_achievements_waiting) : null;
            SpannableStringBuilder row = new SpannableStringBuilder(
                    (e.unlocked ? "✅ " : e.pending ? "⏳ " : "○ ") + e.name);
            if (note != null) {
                int start = row.length();
                row.append("\n     ").append(note);
                row.setSpan(new AbsoluteSizeSpan(12, true), start, row.length(), 0);
                row.setSpan(new ForegroundColorSpan(dim), start, row.length(), 0);
            }
            TextView tv = new TextView(requireContext());
            tv.setText(row);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            tv.setPadding(0, pad, 0, pad);
            if (!e.unlocked && !e.pending) tv.setAlpha(0.7f);
            llList.addView(tv);
        }
    }

    private void syncNow() {
        GameInstance gi = current();
        if (gi == null) return;
        Context app = requireContext().getApplicationContext();
        if (SteamLogin.saved(app) == null) { status(getString(R.string.steam_achievements_need_signin)); return; }
        if (SteamGameSession.isGameRunning()) { status(getString(R.string.steam_achievements_game_running)); return; }
        boolean started = SteamGameSession.syncNow(app, gi, (sent, error) -> main.post(() -> {
            if (!isAdded() || llList == null) return;
            status(error != null ? app.getString(R.string.steam_achievements_failed, error)
                    : sent > 0 ? app.getString(R.string.steam_achievements_sent, sent)
                    : app.getString(R.string.steam_achievements_synced));
            fill();
        }));
        if (!started) return;
        btnSync.setEnabled(false);
        status(getString(R.string.steam_achievements_syncing));
    }

    private void status(String text) {
        tvStatus.setText(text);
        tvStatus.setVisibility(View.VISIBLE);
    }
}
