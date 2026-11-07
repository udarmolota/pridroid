package com.pridroid.input;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Built-in pictures for the on-screen buttons, white on transparent, in assets/control_icons/.
 * They come from the Classic icon pack (original artwork, CC0 — see LICENSE.txt next to them).
 * A button names one by file name without .png; the button tints it through its paint alpha.
 *
 * Decoded once per process and shared by every button: the layout is redrawn every frame.
 */
public final class ControlIcons {
    private static final String TAG = "PriDroid/ControlIcons";
    private static final String ASSET_DIR = "control_icons";

    private static final Map<String, Bitmap> cache = new HashMap<>();

    private ControlIcons() {}

    /** The icon called {@code name}, or null if there is no such asset (the button falls back to its label). */
    public static synchronized Bitmap get(Context ctx, String name) {
        if (name == null || name.isEmpty()) return null;
        if (cache.containsKey(name)) return cache.get(name);
        Bitmap bmp = null;
        try (InputStream is = ctx.getAssets().open(ASSET_DIR + "/" + name + ".png")) {
            bmp = BitmapFactory.decodeStream(is);
        } catch (Exception e) {
            Log.w(TAG, "no icon '" + name + "': " + e.getMessage());
        }
        cache.put(name, bmp);   // a miss is remembered too, so a bad name is not retried per frame
        return bmp;
    }
}
