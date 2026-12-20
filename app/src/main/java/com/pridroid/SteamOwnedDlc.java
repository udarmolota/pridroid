package com.pridroid;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Which Prison Architect DLC the Steam account owns, as read from its licences at the last Steam
 * sign-in (SteamDownloadSpike, both the plain sign-in and the game download). The Steam build asks
 * Steam's BIsDlcInstalled for every DLC, and our libsteam_api stand-in answers yes only for the app
 * ids in PRIDROID_STEAM_DLC (tools/steam-stub-x86_64/steam_api_stub.c); GameLauncher fills that from
 * here for Steam instances.
 *
 * <p>Kept per installation, not per instance: ownership belongs to the account, every Steam
 * instance on the phone shares it, and a ZIP-installed Steam copy gets it too. It is refreshed on
 * every sign-in and survives Forget, so the game keeps its DLC while offline. Only app ids are
 * stored (no account name, no SteamID); they are public catalogue numbers, not secrets.
 */
public final class SteamOwnedDlc {

    /** One Prison Architect DLC on Steam. Names are product names and stay untranslated. */
    public static final class Dlc {
        public final int appId;
        public final String name;
        Dlc(int appId, String name) { this.appId = appId; this.name = name; }
    }

    /** Every DLC the game asks Steam about, in release order. */
    public static final List<Dlc> ALL = Collections.unmodifiableList(java.util.Arrays.asList(
            new Dlc(1143650, "Psych Ward: Warden's Edition"),
            new Dlc(1244780, "Cleared For Transfer"),
            new Dlc(1244781, "Island Bound"),
            new Dlc(1493470, "Going Green"),
            new Dlc(1601350, "Second Chances"),
            new Dlc(1760030, "Perfect Storm"),
            new Dlc(1948120, "Gangs"),
            new Dlc(2085570, "Free For Life"),
            new Dlc(2154010, "Undead"),
            new Dlc(2184800, "Future Tech Pack"),
            new Dlc(2237250, "Jungle Pack")));

    private static final String PREFS = "steam_owned_dlc";
    private static final String KEY_IDS = "app_ids";          // comma-separated, ALL order
    private static final String KEY_CHECKED = "checked_at";   // ms since epoch; 0 = never
    /** Whether the account owns the game itself (app 233450): Steam playtime for GOG instances. */
    private static final String KEY_GAME = "game_owned";       // absent = not known yet

    private SteamOwnedDlc() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isKnown(int appId) {
        for (Dlc d : ALL) if (d.appId == appId) return true;
        return false;
    }

    /** Store the DLC among {@code ownedAppIds} (anything else the account owns is ignored). */
    public static void save(Context context, Collection<Integer> ownedAppIds) {
        StringBuilder sb = new StringBuilder();
        for (Dlc d : ALL) {
            if (!ownedAppIds.contains(d.appId)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(d.appId);
        }
        prefs(context).edit()
                .putString(KEY_IDS, sb.toString())
                .putBoolean(KEY_GAME, ownedAppIds.contains(SteamDownloadSpike.APP_ID))
                .putLong(KEY_CHECKED, System.currentTimeMillis())
                .apply();
    }

    /** The owned DLC app ids, in {@link #ALL} order; empty when none or never checked. */
    public static Set<Integer> owned(Context context) {
        Set<Integer> out = new LinkedHashSet<>();
        String raw = prefs(context).getString(KEY_IDS, "");
        for (String s : raw.split(",")) {
            try {
                int id = Integer.parseInt(s.trim());
                if (isKnown(id)) out.add(id);
            } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    /**
     * Whether the account owns Prison Architect itself, as read at the last sign-in that listed the
     * licences; null when no sign-in has read it yet (lists saved before this was kept included).
     */
    public static Boolean gameOwned(Context context) {
        SharedPreferences p = prefs(context);
        return p.contains(KEY_GAME) ? p.getBoolean(KEY_GAME, false) : null;
    }

    /** When the list was last read from Steam (ms since epoch), or 0 if no sign-in has read it yet. */
    public static long checkedAt(Context context) {
        return prefs(context).getLong(KEY_CHECKED, 0L);
    }

    /** The value for PRIDROID_STEAM_DLC: owned app ids not in {@code disabled} (the instance's
     *  switched-off DLC), comma-separated ("" when none). */
    public static String envValue(Context context, Set<Integer> disabled) {
        List<String> ids = new ArrayList<>();
        for (int id : owned(context)) if (!disabled.contains(id)) ids.add(String.valueOf(id));
        return String.join(",", ids);
    }
}
