package com.pridroid;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.PowerManager;
import android.util.TypedValue;

import java.util.Locale;

/**
 * The in-game performance bar: one line at the top centre, a dark rounded pill, each metric's name
 * in its own colour, thin separators, and a small FPS graph at the end. Ported from Zomdroid's
 * PerfOverlayView (itself from ValDroid) 2026-11-07.
 *
 * Unlike there, this is not a View: InputControlsView paints it into its own canvas, the same way
 * it paints the plain FPS counter. A separate overlay View triggered an extra root layout pass after
 * launch and was implicated in the PA pointer Y-offset report, so nothing here may add one.
 */
public final class PerfBar {
    private static final int C_BG     = 0xD0101216;
    private static final int C_VALUE  = 0xFFEDEDED;
    private static final int C_SEP    = 0xFF5A5F66;
    private static final int C_API    = 0xFFFF4F9A;
    private static final int C_GPU    = 0xFF7CFC5A;
    private static final int C_CPU    = 0xFFFFC34A;
    private static final int C_RAM    = 0xFF58B7FF;
    private static final int C_PWR    = 0xFFC58BFF;
    private static final int C_TMP    = 0xFFFF5A7A;
    private static final int C_FPS    = 0xFFFFE14A;
    private static final int C_GRAPH  = 0xFF37D67A;
    private static final int C_WARN   = 0xFFFFA23C;
    private static final int C_HOT    = 0xFFFF3B3B;

    private static final int HISTORY = 40;   // seconds of FPS in the graph

    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint graph = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path path = new Path();
    private final float dp, padX, padY, gap, graphW, top;

    private final String api;
    private final int[] fpsHistory = new int[HISTORY];
    private int historyLen = 0;

    // Segments of the current sample: label, label colour, value, value colour.
    private String[] labels = new String[0], values = new String[0];
    private int[] labelColors = new int[0], valueColors = new int[0];

    public PerfBar(Context ctx, String apiLabel) {
        api = apiLabel;
        dp = ctx.getResources().getDisplayMetrics().density;
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11,
                ctx.getResources().getDisplayMetrics()));
        bg.setColor(C_BG);
        graph.setColor(C_GRAPH);
        graph.setStyle(Paint.Style.STROKE);
        graph.setStrokeWidth(1.5f * dp);
        graph.setStrokeJoin(Paint.Join.ROUND);
        padX = 8 * dp; padY = 4 * dp; gap = 7 * dp; graphW = 64 * dp; top = 4 * dp;
        setStats(new PerfSampler.Stats());
    }

    /** Called on the UI thread about once a second; the caller invalidates the canvas. */
    public void setStats(PerfSampler.Stats s) {
        if (s.fps >= 0) {
            if (historyLen == HISTORY) System.arraycopy(fpsHistory, 1, fpsHistory, 0, HISTORY - 1);
            else historyLen++;
            fpsHistory[historyLen - 1] = s.fps;
        }
        int tmpColor = s.thermal >= PowerManager.THERMAL_STATUS_MODERATE ? C_HOT
                     : s.thermal >= PowerManager.THERMAL_STATUS_LIGHT    ? C_WARN : C_VALUE;
        labels      = new String[]{ api,    "GPU",      "CPU",      "RAM",         "PWR",          "TMP",         "FPS" };
        labelColors = new int[]   { C_API,   C_GPU,      C_CPU,      C_RAM,         C_PWR,          C_TMP,         C_FPS };
        values      = new String[]{ "",      pct(s.gpu), pct(s.cpu), pct(s.ramPct), watts(s.watts), temp(s.tempC), s.fps >= 0 ? String.valueOf(s.fps) : "—" };
        valueColors = new int[]   { C_VALUE, C_VALUE,    C_VALUE,    C_VALUE,       C_VALUE,        tmpColor,      C_VALUE };
    }

    private static String pct(int v)     { return v >= 0 ? v + "%" : "—"; }
    private static String watts(float w) { return Float.isNaN(w) ? "—" : String.format(Locale.US, "%.1fW", w); }
    private static String temp(float t)  { return Float.isNaN(t) ? "—" : String.format(Locale.US, "%.1f°C", t); }

    private float segmentWidth(int i) {
        float w = text.measureText(labels[i]);
        if (!values[i].isEmpty()) w += text.measureText(" ") + text.measureText(values[i]);
        return w;
    }

    /** Paints the bar centred at the top of a canvas {@code canvasWidth} pixels wide. */
    public void draw(Canvas c, int canvasWidth) {
        float w = padX * 2;
        for (int i = 0; i < labels.length; i++) w += segmentWidth(i) + gap * 2 + dp;   // text + separator
        w += graphW;
        Paint.FontMetrics fm = text.getFontMetrics();
        float h = (fm.descent - fm.ascent) + padY * 2;
        float left = Math.max(0, (canvasWidth - w) / 2f);

        rect.set(left, top, left + w, top + h);
        c.drawRoundRect(rect, 7 * dp, 7 * dp, bg);

        float baseline = top + (h - (fm.descent - fm.ascent)) / 2 - fm.ascent;
        float x = left + padX;
        for (int i = 0; i < labels.length; i++) {
            text.setColor(labelColors[i]);
            c.drawText(labels[i], x, baseline, text);
            x += text.measureText(labels[i]);
            if (!values[i].isEmpty()) {
                x += text.measureText(" ");
                text.setColor(valueColors[i]);
                c.drawText(values[i], x, baseline, text);
                x += text.measureText(values[i]);
            }
            x += gap;
            text.setColor(C_SEP);
            c.drawRect(x, top + padY + 2 * dp, x + dp, top + h - padY - 2 * dp, text);   // thin separator
            x += dp + gap;
        }

        // FPS graph: the last HISTORY seconds, scaled to at least 60 so a steady 30 sits mid-height.
        if (historyLen >= 2) {
            int max = 60;
            for (int i = 0; i < historyLen; i++) max = Math.max(max, fpsHistory[i]);
            float gTop = top + padY + dp, gBottom = top + h - padY - dp, width = graphW - padX;
            path.reset();
            for (int i = 0; i < historyLen; i++) {
                float px = x + width * i / (HISTORY - 1);
                float py = gBottom - (gBottom - gTop) * fpsHistory[i] / max;
                if (i == 0) path.moveTo(px, py); else path.lineTo(px, py);
            }
            c.drawPath(path, graph);
        }
    }
}
