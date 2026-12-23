package com.musenative.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;
import java.util.Calendar;
import java.util.Random;
import java.util.TimeZone;

/** The whole screen: a live scene that follows the real weather and daylight, with Muse in it.
 *  Touching anywhere starts or ends a call. The volume bar is only there while Muse is talking. */
final class FaceView extends View {
    static final int IDLE = 0, CONNECTING = 1, LIVE = 2, OFF = 3;
    static final int NIGHT = 0, SUN = 1, CLOUDY = 2, RAIN = 3, SNOW = 4;
    interface Listener { void onCircleTap(); void onVolume(int pct); }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path path = new Path();
    private final Random rnd = new Random(7);
    private int state = IDLE, volume = 50, scene = CLOUDY, forced = -1;
    private boolean precipAtNight, snowAtNight, talking;
    private String text = "", sub = "", place = "";
    private TimeZone tz = TimeZone.getDefault();
    private Listener listener;
    private boolean dragVol;
    private long lastTap, volShownUntil;
    private final long t0 = System.currentTimeMillis();
    private final Landmarks landmarks = new Landmarks(p);
    private final float[] dogX = { -1, -1 }; private final int[] dogDir = { 1, -1 }; private final boolean[] dogRun = new boolean[2];
    private int facing;       // -1 walking left, 1 walking right, 0 facing us
    private final float[] px = new float[90], py = new float[90], ps = new float[90];
    private Shader bg; private int bgScene = -1, bgW, bgH;
    private float act;      // 0 = resting in the scene, 1 = standing up, attentive (in a call)

    FaceView(Context c) {
        super(c); setBackgroundColor(0xFF0B0B0D);
        for (int i = 0; i < px.length; i++) { px[i] = rnd.nextFloat(); py[i] = rnd.nextFloat(); ps[i] = 0.5f + rnd.nextFloat(); }
    }
    void setListener(Listener l) { listener = l; }
    void setState(int s, String t) { if (s != state || !t.equals(text)) { state = s; text = t; invalidate(); } }
    void setSub(String s) { sub = s; }
    void setVolume(int pct) { if (!dragVol) volume = pct; }
    void setTalking(boolean on) { talking = on; if (on) volShownUntil = System.currentTimeMillis() + 2500; }
    void showVolume(long ms) { volShownUntil = Math.max(volShownUntil, System.currentTimeMillis() + ms); invalidate(); }
    private boolean blank;
    /** Room is dark: draw nothing but black (the backlight is turned down by the activity). */
    void setBlank(boolean b) { if (b != blank) { blank = b; invalidate(); } }
    int state() { return state; }
    void setAvatars(android.graphics.Bitmap a, android.graphics.Bitmap b) { }
    /** Real conditions: WMO weather code, daylight flag, place name and its time zone. */
    void setWeather(int wmo, boolean isDay, String placeName, TimeZone zone) {
        boolean rain = (wmo >= 51 && wmo <= 67) || (wmo >= 80 && wmo <= 82) || wmo >= 95;
        boolean snow = (wmo >= 71 && wmo <= 77) || wmo == 85 || wmo == 86;
        precipAtNight = rain || snow; snowAtNight = snow;
        scene = !isDay ? NIGHT : snow ? SNOW : rain ? RAIN : wmo <= 1 ? SUN : CLOUDY;
        wDay = isDay; wRain = rain; wSnow = snow; wClear = wmo <= 1;
        if (placeName != null) place = placeName;
        if (zone != null) tz = zone;
    }
    private int nowCode = -1; private float nowTemp = Float.NaN; private float[] fHi, fLo; private int[] fCodes;
    void setForecast(int code, float temp, float[] hi, float[] lo, int[] codes) { nowCode = code; nowTemp = temp; fHi = hi; fLo = lo; fCodes = codes; }
    private static String label(int wmo) {
        if (wmo == 0) return "Clear"; if (wmo <= 2) return "Partly cloudy"; if (wmo == 3) return "Cloudy"; if (wmo <= 48) return "Fog";
        if (wmo <= 57) return "Drizzle"; if (wmo <= 67) return "Rain"; if (wmo <= 77) return "Snow"; if (wmo <= 82) return "Showers"; if (wmo <= 86) return "Snow showers"; return "Storm";
    }
    /** A small weather glyph: sun, cloud, rain or snow. */
    private void glyph(Canvas c, int wmo, float x, float y, float s) {
        boolean snow = (wmo >= 71 && wmo <= 77) || wmo == 85 || wmo == 86, rain = !snow && wmo >= 51, sun = wmo <= 2;
        if (sun) { p.setColor(0xFFFFD84A); c.drawCircle(x + (wmo == 0 ? 0 : s * 0.25f), y - (wmo == 0 ? 0 : s * 0.2f), s * 0.42f, p); }
        if (wmo != 0) { p.setColor(0xFFE8EEF4); c.drawCircle(x - s * 0.3f, y + s * 0.1f, s * 0.3f, p); c.drawCircle(x + s * 0.05f, y - s * 0.08f, s * 0.38f, p); c.drawCircle(x + s * 0.4f, y + s * 0.12f, s * 0.28f, p); r.set(x - s * 0.32f, y + s * 0.1f, x + s * 0.42f, y + s * 0.4f); c.drawRoundRect(r, s * 0.15f, s * 0.15f, p); }
        if (rain) { p.setColor(0xFF8EC5FF); p.setStrokeWidth(s * 0.09f); for (int i = -1; i <= 1; i++) c.drawLine(x + i * s * 0.28f, y + s * 0.55f, x + i * s * 0.28f - s * 0.08f, y + s * 0.85f, p); }
        if (snow) { p.setColor(0xFFFFFFFF); for (int i = -1; i <= 1; i++) c.drawCircle(x + i * s * 0.28f, y + s * 0.7f, s * 0.08f, p); }
    }
    /** Time, date, current weather with high and low, and the next days. It keeps travelling round the screen. */
    private void infoCard(Canvas c, double t, float w, float h, int ink) {
        float k0 = 1.7f, cw = dp(196), ch = fHi != null ? dp(150) : dp(78), m = dp(8);
        float x0 = w * 0.04f + (0.5f + 0.5f * (float) Math.sin(t / 29.0)) * (w * 0.92f - cw * k0);
        float y0 = h * 0.04f + (0.5f + 0.5f * (float) Math.sin(t / 19.0 + 1.3)) * Math.max(0, h * 0.94f - ch * k0);
        c.save(); c.translate(x0, y0); c.scale(k0, k0);
        float x = 0, y = 0;
        infoInk = ink;
        infoBody(c, x, y);
        c.restore();
    }
    private int infoInk = 0xFFFFFFFF;
    private int ink(int a) { return (infoInk & 0x00FFFFFF) | ((((infoInk >>> 24) * a) / 255) << 24); }
    private void infoBody(Canvas c, float x, float y) {
        Calendar k = Calendar.getInstance(tz);
        int hh = k.get(Calendar.HOUR); if (hh == 0) hh = 12; int mi = k.get(Calendar.MINUTE);
        String[] dn = { "Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat" }, mn = { "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec" };
        p.setTextAlign(Paint.Align.LEFT); p.setColor(ink(255)); p.setFakeBoldText(true); p.setTextSize(dp(38));
        String tm = hh + ":" + (mi < 10 ? "0" : "") + mi; c.drawText(tm, x + dp(14), y + dp(42), p);
        float tw = p.measureText(tm); p.setTextSize(dp(13)); p.setFakeBoldText(false); p.setColor(ink(205));
        c.drawText(k.get(Calendar.AM_PM) == Calendar.AM ? "AM" : "PM", x + dp(18) + tw, y + dp(42), p);
        p.setTextSize(dp(14)); p.setColor(ink(230));
        c.drawText(dn[k.get(Calendar.DAY_OF_WEEK) - 1] + ", " + mn[k.get(Calendar.MONTH)] + " " + k.get(Calendar.DAY_OF_MONTH) + (place.length() > 0 ? "  \u00B7  " + place : ""), x + dp(15), y + dp(64), p);
        if (fHi == null || fHi.length == 0) return;
        glyph(c, nowCode, x + dp(28), y + dp(88), dp(20));
        p.setColor(ink(255)); p.setFakeBoldText(true); p.setTextSize(dp(18)); c.drawText(Math.round(nowTemp) + "\u00B0", x + dp(50), y + dp(96), p); p.setFakeBoldText(false);
        float tx = x + dp(50) + p.measureText(Math.round(nowTemp) + "\u00B0") + dp(8);
        p.setTextSize(dp(12)); p.setColor(ink(230)); c.drawText(label(nowCode), tx, y + dp(88), p);
        c.drawText("H " + Math.round(fHi[0]) + "\u00B0  L " + Math.round(fLo[0]) + "\u00B0", tx, y + dp(103), p);
        int days = Math.min(3, fHi.length - 1); float col = (dp(196) - dp(20)) / 3f;
        for (int i = 1; i <= days; i++) {
            float cx = x + dp(10) + col * (i - 1);
            p.setColor(ink(205)); p.setTextSize(dp(11)); p.setTextAlign(Paint.Align.LEFT);
            c.drawText(dn[(k.get(Calendar.DAY_OF_WEEK) - 1 + i) % 7], cx + dp(4), y + dp(126), p);
            glyph(c, fCodes[i], cx + dp(40), y + dp(120), dp(12));
            p.setColor(ink(255)); c.drawText(Math.round(fHi[i]) + "\u00B0/" + Math.round(fLo[i]) + "\u00B0", cx + dp(4), y + dp(142), p);
        }
    }
    // ---- Festivals: United States and Nepal -------------------------------------------------
    static final int F_NONE = 0, F_CHRISTMAS = 1, F_NEWYEAR = 2, F_VALENTINE = 3, F_STPATRICK = 4, F_HOLI = 5, F_EASTER = 6, F_NEPALI_NEW_YEAR = 7,
        F_JULY4 = 8, F_TEEJ = 9, F_DASHAIN = 10, F_HALLOWEEN = 11, F_TIHAR = 12, F_THANKSGIVING = 13, F_MAGHE = 14, F_BUDDHA = 15;
    static final String[] F_NAMES = { "auto", "christmas", "newyear", "valentine", "stpatrick", "holi", "easter", "nepalinewyear", "july4", "teej", "dashain", "halloween", "tihar", "thanksgiving", "maghe", "buddha" };
    private int festForced = -1;
    void forceFestival(String name) { festForced = -1; for (int i = 1; i < F_NAMES.length; i++) if (F_NAMES[i].equals(name)) festForced = i; }
    /** Lunar festivals move every year: { year, month, firstDay, lastDay, festival }. Add a row per year. */
    private static final int[][] MOVING = {
        { 2027, 1, 14, 15, F_MAGHE }, { 2027, 3, 21, 22, F_HOLI }, { 2027, 4, 13, 15, F_NEPALI_NEW_YEAR }, { 2027, 5, 20, 20, F_BUDDHA }, { 2027, 9, 2, 4, F_TEEJ },
        { 2027, 10, 7, 12, F_DASHAIN }, { 2027, 10, 28, 31, F_TIHAR },
    };
    int festival() {
        if (festForced >= 0) return festForced;
        Calendar k = Calendar.getInstance(tz);
        int y = k.get(Calendar.YEAR), m = k.get(Calendar.MONTH) + 1, d = k.get(Calendar.DAY_OF_MONTH);
        for (int[] r0 : MOVING) if (r0[0] == y && r0[1] == m && d >= r0[2] && d <= r0[3]) return r0[4];
        if (m == 12 && d <= 26) return F_CHRISTMAS;
        if ((m == 12 && d >= 27) || (m == 1 && d <= 2)) return F_NEWYEAR;
        if (m == 2 && d >= 12 && d <= 14) return F_VALENTINE;
        if (m == 3 && d >= 16 && d <= 17) return F_STPATRICK;
        if (m == 7 && d >= 2 && d <= 4) return F_JULY4;
        if (m == 10 && d >= 24) return F_HALLOWEEN;
        if (m == 11) { Calendar f = Calendar.getInstance(tz); f.set(y, Calendar.NOVEMBER, 1); int thu = 1 + ((Calendar.THURSDAY - f.get(Calendar.DAY_OF_WEEK) + 7) % 7) + 21; if (d >= thu - 3 && d <= thu) return F_THANKSGIVING; }
        int a = y % 19, b = y / 100, cc = y % 100, e = (19 * a + b - b / 4 - (b - (b + 8) / 25 + 1) / 3 + 15) % 30, l = (32 + 2 * (b % 4) + 2 * (cc / 4) - e - cc % 4) % 7, mm = (a + 11 * e + 22 * l) / 451;
        int em = (e + l - 7 * mm + 114) / 31, ed = (e + l - 7 * mm + 114) % 31 + 1;                     // Easter Sunday
        Calendar ea = Calendar.getInstance(tz); ea.set(y, em - 1, ed); long diff = (k.getTimeInMillis() - ea.getTimeInMillis()) / 86400000L;
        if (m >= 3 && m <= 4 && diff >= -2 && diff <= 0) return F_EASTER;
        return F_NONE;
    }
    private void tri(Canvas c, float x1, float y1, float x2, float y2, float x3, float y3) { path.reset(); path.moveTo(x1, y1); path.lineTo(x2, y2); path.lineTo(x3, y3); path.close(); c.drawPath(path, p); }
    private void star(Canvas c, float x, float y, float rr) { path.reset(); for (int i = 0; i < 10; i++) { double a = -Math.PI / 2 + i * Math.PI / 5; float q = i % 2 == 0 ? rr : rr * 0.45f; float X = x + (float) Math.cos(a) * q, Y = y + (float) Math.sin(a) * q; if (i == 0) path.moveTo(X, Y); else path.lineTo(X, Y); } path.close(); c.drawPath(path, p); }
    private void heart(Canvas c, float x, float y, float s) { c.drawCircle(x - s * 0.25f, y - s * 0.15f, s * 0.3f, p); c.drawCircle(x + s * 0.25f, y - s * 0.15f, s * 0.3f, p); tri(c, x - s * 0.53f, y - s * 0.02f, x + s * 0.53f, y - s * 0.02f, x, y + s * 0.6f); }
    private static final int[] HOLI = { 0xFFFF4F9A, 0xFFFFC233, 0xFF39C5FF, 0xFF7BE04A, 0xFFB56BFF, 0xFFFF7A2F };

    /** What a character wears on its head (and face) for the festival. top = top of the head, hw = half body width. */
    private void festHat(Canvas c, int f, float x, float top, float hw, float faceY, double t) {
        float u = hw * 0.5f;
        switch (f) {
            case F_CHRISTMAS: {
                float sw = (float) Math.sin(t * 2.2) * u * 0.15f;
                p.setColor(0xFFD32F2F); tri(c, x - u * 1.1f, top + u * 0.35f, x + u * 1.1f, top + u * 0.35f, x + u * 0.9f + sw, top - u * 1.5f);
                p.setColor(0xFFFFFFFF); r.set(x - u * 1.25f, top + u * 0.15f, x + u * 1.25f, top + u * 0.55f); c.drawRoundRect(r, u * 0.2f, u * 0.2f, p); c.drawCircle(x + u * 0.9f + sw, top - u * 1.5f, u * 0.28f, p);
                break; }
            case F_NEWYEAR: {
                p.setColor(0xFF7B4DFF); tri(c, x - u * 0.7f, top + u * 0.3f, x + u * 0.7f, top + u * 0.3f, x, top - u * 1.7f);
                p.setColor(0xFFFFD54A); for (int i = 0; i < 3; i++) c.drawCircle(x + (i - 1) * u * 0.3f, top - u * 0.2f - i * u * 0.35f + (i == 1 ? u * 0.1f : 0), u * 0.09f, p); star(c, x, top - u * 1.75f, u * 0.3f);
                break; }
            case F_VALENTINE: { p.setColor(0xFFFF4F7B); heart(c, x - u * 0.6f, top + u * 0.05f, u * 0.6f); heart(c, x + u * 0.6f, top + u * 0.05f, u * 0.6f); break; }
            case F_STPATRICK: {
                p.setColor(0xFF1F9D4B); r.set(x - u * 0.7f, top - u * 1.2f, x + u * 0.7f, top + u * 0.25f); c.drawRect(r, p); r.set(x - u * 1.2f, top + u * 0.1f, x + u * 1.2f, top + u * 0.35f); c.drawRoundRect(r, u * 0.1f, u * 0.1f, p);
                p.setColor(0xFF15161A); r.set(x - u * 0.7f, top - u * 0.2f, x + u * 0.7f, top + u * 0.1f); c.drawRect(r, p); p.setColor(0xFFFFD54A); r.set(x - u * 0.18f, top - u * 0.22f, x + u * 0.18f, top + u * 0.12f); c.drawRect(r, p);
                break; }
            case F_HOLI: { for (int i = 0; i < 6; i++) { p.setColor(HOLI[i]); p.setAlpha(170); c.drawCircle(x + (float) Math.cos(i * 1.9) * hw * 0.55f, faceY + (float) Math.sin(i * 2.7) * hw * 0.5f, hw * (0.13f + 0.04f * (i % 3)), p); } p.setAlpha(255); break; }
            case F_EASTER: {
                float wig = (float) Math.sin(t * 3) * 4f;
                for (int sgn = -1; sgn <= 1; sgn += 2) { c.save(); c.rotate(sgn * (12 + wig), x + sgn * u * 0.5f, top + u * 0.2f); p.setColor(0xFFF1E6D3); r.set(x + sgn * u * 0.5f - u * 0.28f, top - u * 1.9f, x + sgn * u * 0.5f + u * 0.28f, top + u * 0.3f); c.drawOval(r, p); p.setColor(0xFFF7B6C2); r.set(x + sgn * u * 0.5f - u * 0.13f, top - u * 1.6f, x + sgn * u * 0.5f + u * 0.13f, top); c.drawOval(r, p); c.restore(); }
                break; }
            case F_JULY4: {
                p.setColor(0xFFFFFFFF); r.set(x - u * 0.7f, top - u * 1.4f, x + u * 0.7f, top + u * 0.25f); c.drawRect(r, p);
                p.setColor(0xFFD32F2F); for (int i = 0; i < 3; i++) { r.set(x - u * 0.7f + i * u * 0.56f, top - u * 1.4f, x - u * 0.42f + i * u * 0.56f, top - u * 0.2f); c.drawRect(r, p); }
                p.setColor(0xFF1E4FBF); r.set(x - u * 0.7f, top - u * 0.25f, x + u * 0.7f, top + u * 0.2f); c.drawRect(r, p); r.set(x - u * 1.2f, top + u * 0.1f, x + u * 1.2f, top + u * 0.35f); c.drawRoundRect(r, u * 0.1f, u * 0.1f, p);
                p.setColor(0xFFFFFFFF); star(c, x, top - u * 0.02f, u * 0.2f);
                break; }
            case F_HALLOWEEN: {
                p.setColor(0xFF1B1B22); tri(c, x - u * 0.8f, top + u * 0.25f, x + u * 0.8f, top + u * 0.25f, x + u * 0.25f, top - u * 1.9f); r.set(x - u * 1.5f, top + u * 0.1f, x + u * 1.5f, top + u * 0.42f); c.drawOval(r, p);
                p.setColor(0xFFFF8A1F); r.set(x - u * 0.72f, top - u * 0.1f, x + u * 0.72f, top + u * 0.15f); c.drawRect(r, p);
                break; }
            case F_THANKSGIVING: {
                p.setColor(0xFF2A2320); r.set(x - u * 0.65f, top - u * 1.2f, x + u * 0.65f, top + u * 0.25f); c.drawRect(r, p); r.set(x - u * 1.25f, top + u * 0.1f, x + u * 1.25f, top + u * 0.36f); c.drawRoundRect(r, u * 0.1f, u * 0.1f, p);
                p.setColor(0xFFFFD54A); r.set(x - u * 0.2f, top - u * 0.25f, x + u * 0.2f, top + u * 0.12f); c.drawRect(r, p);
                break; }
            case F_DASHAIN: case F_TIHAR: case F_NEPALI_NEW_YEAR: case F_MAGHE: case F_TEEJ: {
                if (f != F_TEEJ) {                                                     // Dhaka topi
                    path.reset(); path.moveTo(x - u * 0.95f, top + u * 0.3f); path.lineTo(x + u * 0.95f, top + u * 0.3f); path.lineTo(x + u * 0.8f, top - u * 0.75f); path.lineTo(x - u * 0.55f, top - u * 0.5f); path.close();
                    p.setColor(0xFFC2452D); c.drawPath(path, p);
                    for (int i = 0; i < 5; i++) { p.setColor(i % 2 == 0 ? 0xFFFFD54A : 0xFF1F3A5F); float dx = x - u * 0.6f + i * u * 0.32f, dy = top - u * 0.12f; path.reset(); path.moveTo(dx, dy - u * 0.16f); path.lineTo(dx + u * 0.12f, dy); path.lineTo(dx, dy + u * 0.16f); path.lineTo(dx - u * 0.12f, dy); path.close(); c.drawPath(path, p); }
                } else { p.setColor(0xFFD81B3A); r.set(x - hw * 0.95f, top - u * 0.15f, x + hw * 0.95f, top + u * 1.1f); c.drawArc(r, 180, 180, true, p); p.setColor(0xFFFFD54A); r.set(x - hw * 0.95f, top + u * 0.4f, x + hw * 0.95f, top + u * 0.52f); c.drawRect(r, p); }   // red veil with a gold border
                if (f == F_DASHAIN || f == F_TIHAR || f == F_TEEJ) { p.setColor(0xFFD81B3A); c.drawCircle(x, faceY - hw * 0.3f, u * 0.16f, p); }                      // tika
                if (f == F_TIHAR || f == F_DASHAIN) { for (int i = 0; i < 9; i++) { p.setColor(i % 2 == 0 ? 0xFFFF8A1F : 0xFFFFC233); double a = Math.PI * (0.12 + 0.76 * i / 8.0); c.drawCircle(x - (float) Math.cos(a) * hw * 0.8f, faceY + hw * 0.75f + (float) Math.sin(a) * hw * 0.45f, u * 0.14f, p); } }   // marigold garland
                break; }
        }
    }
    /** A small friend: a round character in its own colour, dressed for the festival. */
    private void buddy(Canvas c, float x, float y, float s, double t, int col, int f) {
        float bw = s * 0.44f, bh = s * 0.48f, cy = y - bh;
        p.setColor(0x33000000); r.set(x - bw * 0.8f, y - s * 0.03f, x + bw * 0.8f, y + s * 0.05f); c.drawOval(r, p);
        p.setColor(col); r.set(x - bw, cy - bh, x + bw, cy + bh); c.drawOval(r, p);
        float fy = cy - bh * 0.25f;
        p.setColor(0xFF15161A); boolean blink = ((t + s) % 3.7) > 3.55;
        if (blink) { p.setStrokeWidth(s * 0.02f); c.drawLine(x - bw * 0.45f, fy, x - bw * 0.25f, fy, p); c.drawLine(x + bw * 0.25f, fy, x + bw * 0.45f, fy, p); }
        else { c.drawCircle(x - bw * 0.35f, fy, s * 0.035f, p); c.drawCircle(x + bw * 0.35f, fy, s * 0.035f, p); }
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(s * 0.018f); r.set(x - s * 0.06f, fy + s * 0.02f, x + s * 0.06f, fy + s * 0.12f); c.drawArc(r, 20, 140, false, p); p.setStyle(Paint.Style.FILL);
        p.setColor(0x55F29A9A); c.drawCircle(x - bw * 0.6f, fy + s * 0.07f, s * 0.04f, p); c.drawCircle(x + bw * 0.6f, fy + s * 0.07f, s * 0.04f, p);
        festHat(c, f, x, cy - bh * 0.93f, bw, fy, t + s);
        p.setColor(0xFF8A5A3A); r.set(x - bw * 0.62f, y - s * 0.035f, x - bw * 0.12f, y + s * 0.03f); c.drawOval(r, p); r.set(x + bw * 0.12f, y - s * 0.035f, x + bw * 0.62f, y + s * 0.03f); c.drawOval(r, p);
        float wv = (float) Math.sin(t * 5 + s) * 25; p.setColor(col);
        for (int sg = -1; sg <= 1; sg += 2) { c.save(); c.rotate(sg * (25 + wv * sg), x + sg * bw * 0.92f, cy + s * 0.05f); r.set(x + sg * bw * 0.92f - s * 0.05f, cy + s * 0.03f, x + sg * bw * 0.92f + s * 0.05f, cy + s * 0.2f); c.drawRoundRect(r, s * 0.05f, s * 0.05f, p); c.restore(); }
    }
    private void snowman(Canvas c, float x, float y, float s, double t) {
        p.setColor(0xFFFFFFFF); c.drawCircle(x, y - s * 0.28f, s * 0.28f, p); c.drawCircle(x, y - s * 0.68f, s * 0.2f, p);
        p.setColor(0xFF15161A); c.drawCircle(x - s * 0.07f, y - s * 0.72f, s * 0.025f, p); c.drawCircle(x + s * 0.07f, y - s * 0.72f, s * 0.025f, p); for (int i = 0; i < 3; i++) c.drawCircle(x, y - s * (0.4f - 0.11f * i), s * 0.025f, p);
        p.setColor(0xFFFF8A1F); tri(c, x, y - s * 0.69f, x, y - s * 0.63f, x + s * 0.16f, y - s * 0.65f);
        p.setColor(0xFF2E9D57); r.set(x - s * 0.2f, y - s * 0.54f, x + s * 0.2f, y - s * 0.46f); c.drawRoundRect(r, s * 0.03f, s * 0.03f, p);
        p.setColor(0xFF6B4A2E); p.setStrokeWidth(s * 0.03f); float wv = (float) Math.sin(t * 4) * s * 0.08f; c.drawLine(x + s * 0.24f, y - s * 0.36f, x + s * 0.48f, y - s * 0.56f + wv, p); c.drawLine(x - s * 0.24f, y - s * 0.36f, x - s * 0.46f, y - s * 0.46f, p);
    }
    private void firework(Canvas c, float x, float y, float rad, double ph, int col) {
        float k = (float) (ph % 1.0); p.setColor(col); p.setAlpha((int) (255 * (1 - k))); p.setStrokeWidth(3); p.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < 14; i++) { double a = i * Math.PI / 7; c.drawLine(x + (float) Math.cos(a) * rad * k * 0.55f, y + (float) Math.sin(a) * rad * k * 0.55f + rad * k * k * 0.2f, x + (float) Math.cos(a) * rad * k, y + (float) Math.sin(a) * rad * k + rad * k * k * 0.2f, p); }
        p.setAlpha(255);
    }
    /** Decorations behind the characters: on the wall indoors, in the sky and on the ground outdoors. */
    private void festBack(Canvas c, double t, float w, float h, float ground) {
        int f = festival(); if (f == F_NONE) return;
        if (f == F_CHRISTMAS || f == F_TIHAR || f == F_NEWYEAR || f == F_DASHAIN) {                    // a string of lights that twinkle and chase
            int[] cols = f == F_TIHAR ? new int[] { 0xFFFFB02E, 0xFFFFD54A, 0xFFFF7A2F } : new int[] { 0xFFFF4F4F, 0xFF4FD36A, 0xFFFFD54A, 0xFF4FA8FF };
            p.setColor(0xFF2B2B2B); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2); path.reset(); path.moveTo(-w * 0.05f, h * 0.02f);
            for (int i = 0; i < 4; i++) path.quadTo(w * (0.0875f + 0.275f * i), h * 0.14f, w * (0.225f + 0.275f * i), h * 0.02f); c.drawPath(path, p); p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 28; i++) { float u = (i + 0.5f) / 28f * 4f, seg = u - (int) u, bx = -w * 0.05f + w * 0.275f * u, by = h * 0.02f + h * 0.24f * seg * (1 - seg);
                boolean on = ((int) (t * 2.2) + i) % 3 != 0; p.setColor(cols[i % cols.length]); p.setAlpha(on ? 255 : 90); c.drawCircle(bx, by + 5, on ? 6.5f : 5f, p); } p.setAlpha(255);
        }
        if (f == F_CHRISTMAS) {                                                                        // tree with ornaments, a star, and presents
            float tx = w * 0.90f + festTreeDx, ty = ground + h * 0.03f, th = h * 0.56f;
            p.setColor(0xFF5B3D28); c.drawRect(tx - th * 0.05f, ty - th * 0.14f, tx + th * 0.05f, ty, p);
            for (int k = 0; k < 4; k++) { p.setColor(k % 2 == 0 ? 0xFF1F7A45 : 0xFF248C4F); float yy = ty - th * (0.12f + 0.2f * k), hwid = th * (0.36f - 0.07f * k); tri(c, tx - hwid, yy, tx + hwid, yy, tx, yy - th * 0.34f); }
            int[] oc = { 0xFFFF4F4F, 0xFFFFD54A, 0xFF4FA8FF, 0xFFFFFFFF, 0xFFFF8AD1 };
            for (int i = 0; i < 12; i++) { float fr = (i + 0.5f) / 12f, yy = ty - th * (0.16f + 0.68f * fr), half = th * 0.3f * (1 - fr) + 4; p.setColor(oc[i % 5]); p.setAlpha(150 + (int) (105 * Math.abs(Math.sin(t * 2 + i * 1.7)))); c.drawCircle(tx + (float) Math.sin(i * 2.4) * half, yy, th * 0.022f, p); } p.setAlpha(255);
            p.setColor(0xFFFFD54A); c.save(); c.rotate((float) Math.sin(t * 1.5) * 10, tx, ty - th * 0.99f); star(c, tx, ty - th * 0.99f, th * 0.07f); c.restore();
            int[] gc = { 0xFFD32F2F, 0xFF2E7DD1, 0xFF8E44AD };
            for (int i = 0; i < 3; i++) { float gx = tx - th * 0.36f + i * th * 0.2f, gs = th * (0.11f + 0.02f * (i % 2)); p.setColor(gc[i]); c.drawRect(gx - gs / 2, ty - gs + h * 0.03f, gx + gs / 2, ty + h * 0.03f, p); p.setColor(0xFFFFD54A); c.drawRect(gx - gs * 0.07f, ty - gs + h * 0.03f, gx + gs * 0.07f, ty + h * 0.03f, p); }
        }
        if (f == F_NEWYEAR || f == F_JULY4 || f == F_TIHAR) { int[] fc = f == F_JULY4 ? new int[] { 0xFFFF5252, 0xFFFFFFFF, 0xFF5B8CFF } : new int[] { 0xFFFFD54A, 0xFFFF6FB5, 0xFF6FE0FF };
            for (int i = 0; i < 3; i++) firework(c, w * (0.2f + 0.3f * i), h * (0.16f + 0.08f * (i % 2)), h * 0.2f, t * 0.45 + i * 0.37, fc[i]); }
        if (f == F_NEWYEAR) { for (int i = 0; i < 40; i++) { p.setColor(HOLI[i % 6]); float yy = ((py[i] + (float) (t * 0.08 * ps[i])) % 1f) * ground, xx = px[i] * w + (float) Math.sin(t * 2 + i) * 6; c.save(); c.rotate((float) (t * 90 * ps[i]) % 360, xx, yy); c.drawRect(xx - 4, yy - 2, xx + 4, yy + 2, p); c.restore(); } }
        if (f == F_VALENTINE) { for (int i = 0; i < 12; i++) { p.setColor(i % 2 == 0 ? 0xFFFF4F7B : 0xFFFF9DB6); float k = (py[i] + (float) (t * 0.05 * ps[i])) % 1f; p.setAlpha((int) (230 * (1 - k))); heart(c, px[i] * w + (float) Math.sin(t + i) * 10, ground * (1 - k), h * 0.05f * ps[i]); } p.setAlpha(255); }
        if (f == F_HOLI) { for (int i = 0; i < 14; i++) { float k = (float) ((t * 0.18 * ps[i] + py[i]) % 1.0); p.setColor(HOLI[i % 6]); p.setAlpha((int) (150 * (1 - k))); c.drawCircle(px[i] * w, ground * (0.25f + 0.6f * py[(i + 7) % 90]), h * (0.03f + 0.16f * k), p); } p.setAlpha(255); }
        if (f == F_STPATRICK || f == F_THANKSGIVING || f == F_EASTER) { for (int i = 0; i < 16; i++) { float yy = ((py[i] + (float) (t * 0.04 * ps[i])) % 1f) * ground, xx = px[i] * w + (float) Math.sin(t * 0.9 + i) * 14;
            if (f == F_STPATRICK) { p.setColor(0xFF2FB45C); for (int q = 0; q < 3; q++) c.drawCircle(xx + (float) Math.cos(q * 2.09 + t) * 6, yy + (float) Math.sin(q * 2.09 + t) * 6, 6, p); }
            else if (f == F_THANKSGIVING) { p.setColor(i % 3 == 0 ? 0xFFD9772B : i % 3 == 1 ? 0xFFB8431F : 0xFFE0A526); c.save(); c.rotate((float) (t * 40 * ps[i]) % 360, xx, yy); r.set(xx - 9, yy - 5, xx + 9, yy + 5); c.drawOval(r, p); c.restore(); }
            else { p.setColor(HOLI[i % 6]); r.set(px[i] * w - 9, ground + h * 0.05f + py[i] * h * 0.08f - 12, px[i] * w + 9, ground + h * 0.05f + py[i] * h * 0.08f + 12); c.drawOval(r, p); } } }
        if (f == F_HALLOWEEN) {
            for (int i = 0; i < 4; i++) { float bx = ((px[i] + (float) (t * 0.03 * ps[i])) % 1.2f - 0.1f) * w, by = h * (0.12f + 0.1f * i) + (float) Math.sin(t * 2 + i) * 10, fl = (float) Math.abs(Math.sin(t * 8 + i)) * 10; p.setColor(0xFF1B1B22); tri(c, bx, by, bx - 22, by - 6 - fl, bx - 10, by + 6); tri(c, bx, by, bx + 22, by - 6 - fl, bx + 10, by + 6); c.drawCircle(bx, by, 6, p); }
            for (int i = 0; i < 3; i++) { float jx = w * (0.08f + 0.4f * i + (i == 1 ? 0.3f : 0)), jy = ground + h * 0.06f, js = h * 0.07f; p.setColor(0xFFFF8A1F); r.set(jx - js * 1.2f, jy - js * 1.7f, jx + js * 1.2f, jy); c.drawOval(r, p); p.setColor(0xFF2E7D32); c.drawRect(jx - 3, jy - js * 1.95f, jx + 3, jy - js * 1.65f, p);
                p.setColor(0xFFFFE08A); p.setAlpha(170 + (int) (85 * Math.sin(t * 6 + i))); tri(c, jx - js * 0.6f, jy - js * 0.95f, jx - js * 0.2f, jy - js * 0.95f, jx - js * 0.4f, jy - js * 1.3f); tri(c, jx + js * 0.6f, jy - js * 0.95f, jx + js * 0.2f, jy - js * 0.95f, jx + js * 0.4f, jy - js * 1.3f); r.set(jx - js * 0.6f, jy - js * 0.7f, jx + js * 0.6f, jy - js * 0.3f); c.drawArc(r, 0, 180, true, p); p.setAlpha(255); }
        }
        if (f == F_DASHAIN || f == F_MAGHE) { for (int i = 0; i < 3; i++) { float kx = w * (0.2f + 0.3f * i) + (float) Math.sin(t * 0.6 + i * 2) * w * 0.06f, ky = h * (0.14f + 0.07f * i) + (float) Math.sin(t * 0.9 + i) * h * 0.04f, ks = h * 0.06f; p.setColor(HOLI[(i * 2) % 6]);
            path.reset(); path.moveTo(kx, ky - ks); path.lineTo(kx + ks * 0.75f, ky); path.lineTo(kx, ky + ks); path.lineTo(kx - ks * 0.75f, ky); path.close(); c.drawPath(path, p);
            p.setColor(0xAAFFFFFF); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1.5f); path.reset(); path.moveTo(kx, ky + ks); path.quadTo(kx - w * 0.05f, ky + h * 0.3f, kx + w * 0.04f, ground); c.drawPath(path, p); p.setStyle(Paint.Style.FILL); } }
        if (f == F_TIHAR) { for (int i = 0; i < 9; i++) { float dx = w * (0.06f + 0.11f * i), dy = ground + h * 0.02f, fl = 0.8f + 0.2f * (float) Math.sin(t * 9 + i * 1.3); p.setColor(0xFFB5651D); r.set(dx - 12, dy - 6, dx + 12, dy + 8); c.drawArc(r, 0, 180, true, p);
            p.setShader(new RadialGradient(dx, dy - 10, 26 * fl, new int[] { 0xAAFFC14A, 0 }, null, Shader.TileMode.CLAMP)); c.drawCircle(dx, dy - 10, 26 * fl, p); p.setShader(null); p.setColor(0xFFFFE28A); r.set(dx - 4, dy - 8 - 12 * fl, dx + 4, dy); c.drawOval(r, p); } }
        if (f == F_NEPALI_NEW_YEAR || f == F_JULY4 || f == F_TEEJ) { int[] fc = f == F_JULY4 ? new int[] { 0xFFD32F2F, 0xFFFFFFFF, 0xFF1E4FBF } : f == F_TEEJ ? new int[] { 0xFFD81B3A, 0xFFFFD54A, 0xFF2E9D57 } : new int[] { 0xFF2E7DD1, 0xFFFFFFFF, 0xFFD32F2F, 0xFF2E9D57, 0xFFFFD54A };
            for (int i = 0; i < 20; i++) { float bx = w * (i + 0.5f) / 20f, seg = (i % 5 + 0.5f) / 5f, by = h * 0.02f + h * 0.14f * seg * (1 - seg) * 2, sw = (float) Math.sin(t * 3 + i) * 3; p.setColor(fc[i % fc.length]); tri(c, bx - 14, by, bx + 14, by, bx + sw, by + 30); } }
    }
    private float fx1 = 150, fx2 = 700;
    /** Friends who join in. They hop about on either side. */
    private void festFriends(Canvas c, double t, float w, float h, float ground) {
        int f = festival(); if (f == F_NONE) return;
        float y = ground + h * 0.08f, s = h * 0.22f;
        float h1 = (float) Math.abs(Math.sin(t * 3.1)) * h * 0.04f, h2 = (float) Math.abs(Math.sin(t * 2.6 + 1)) * h * 0.05f;
        float sxm = mxW - camX; fx1 += (sxm - w * 0.30f - fx1) * 0.03f; fx2 += (sxm + w * 0.27f - fx2) * 0.02f;
        float x1 = fx1 + (float) Math.sin(t * 0.4) * w * 0.03f, x2 = fx2 + (float) Math.sin(t * 0.33 + 2) * w * 0.03f;
        int c1 = f == F_HALLOWEEN ? 0xFFF4F4FA : 0xFFF6C9A8, c2 = f == F_HOLI ? 0xFFBDE3FF : 0xFFCFE8C9;
        if (f == F_CHRISTMAS) snowman(c, x1, y, s * 1.25f, t); else buddy(c, x1, y - h1, s, t, c1, f);
        c.save(); c.rotate((float) Math.sin(t * 5.2) * 7, x2, y); buddy(c, x2, y - h2, s * 0.9f, t, c2, f); c.restore();
        if (f == F_HOLI) for (int i = 0; i < 3; i++) { float k = (float) ((t * 0.9 + i * 0.33) % 1.0); p.setColor(HOLI[(int) (t * 0.9 + i) % 6]); p.setAlpha((int) (220 * (1 - k))); c.drawCircle(x1 + (x2 - x1) * k, y - s * 0.6f - (float) Math.sin(k * Math.PI) * h * 0.2f, h * 0.02f, p); p.setAlpha(255); }   // throwing colour
    }
    // ---- The world: park | street | living room | kitchen | bedroom. Muse wanders through all of it. ----
    static final int A_STROLL = 0, A_BENCH = 1, A_STREET = 2, A_READ = 3, A_DANCE = 4, A_COOK = 5, A_SLEEP = 6, A_SHELF = 7, A_SWING = 8, A_FISH = 9;
    private boolean worldInit; private long tourAt; private String tourName = "";
    /** Show every landmark once, over 30 seconds. */
    void tour(boolean on) { tourAt = on ? System.currentTimeMillis() : 0; }
    private float mxW = -1, camX, tgt, festTreeDx; private int actv, goAct = -1; private long actUntil, lastFrame; private boolean arrived;
    private boolean wDay = true, wRain, wSnow, wClear;
    /** Send Muse somewhere now: park, bench, street, read, dance, cook, sleep, shelf. */
    void go(String where) { String[] n = { "park", "bench", "street", "read", "dance", "cook", "sleep", "shelf", "swing", "fish" }; for (int i = 0; i < n.length; i++) if (n[i].equals(where)) goAct = i; }
    private void startAct(int a, float w) {
        actv = a; arrived = false;
        tgt = a == A_SWING ? -0.5f * w : a == A_FISH ? -1.36f * w : a == A_STROLL ? w * (-1.85f + 3.7f * rnd.nextFloat()) : a == A_BENCH ? 0.70f * w : a == A_STREET ? 1.30f * w : a == A_READ ? 2.5f * w : a == A_DANCE ? 2.28f * w : a == A_COOK ? 3.40f * w : a == A_SLEEP ? 4.42f * w : 4.20f * w;
    }
    private void pickAct(float w, boolean day, boolean rain, boolean snow) {
        int hr = Calendar.getInstance(tz).get(Calendar.HOUR_OF_DAY); boolean late = hr >= 23 || hr < 6; int a;
        if (late && rnd.nextFloat() < 0.7f) a = A_SLEEP;
        else if (rnd.nextFloat() < (!day ? 0.25f : (rain || snow) ? 0.35f : 0.55f)) a = new int[] { A_STROLL, A_STROLL, A_BENCH, A_STREET, A_SWING, A_FISH }[rnd.nextInt(6)];
        else a = new int[] { A_READ, A_DANCE, A_COOK, A_SHELF }[rnd.nextInt(4)];
        if (a == actv && a != A_STROLL) a = a == A_READ ? A_COOK : A_READ;
        startAct(a, w);
    }
    private void window(Canvas c, float wx, float wy, float ww, float wh, double t, boolean day, boolean rain, boolean snow) {
        p.setColor(!day ? 0xFF0E1630 : rain ? 0xFF7B8794 : snow ? 0xFFD5E2EC : 0xFF8CCBFA); c.drawRect(wx, wy, wx + ww, wy + wh, p);
        c.save(); c.clipRect(wx, wy, wx + ww, wy + wh);
        if (rain || snow) fall(c, t, snow, wx, wy, wx + ww, wy + wh, 26);
        else if (!day) { p.setColor(0xFFF4EFC9); c.drawCircle(wx + ww * 0.72f, wy + wh * 0.28f, wh * 0.1f, p); for (int i = 0; i < 12; i++) { p.setColor(0xFFFFFFFF); p.setAlpha(120 + (int) (120 * Math.abs(Math.sin(t * ps[i] + i)))); c.drawCircle(wx + px[i] * ww, wy + py[i] * wh, 1.6f, p); } p.setAlpha(255); }
        else cloud(c, wx + ((float) (t * 6) % (ww * 1.6f)) - ww * 0.4f, wy + wh * 0.35f, wh / 190f, 0xFFFFFFFF);
        c.restore();
        p.setColor(0xFF5A3A2A); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(wh * 0.045f); c.drawRect(wx, wy, wx + ww, wy + wh, p); c.drawLine(wx + ww / 2, wy, wx + ww / 2, wy + wh, p); c.drawLine(wx, wy + wh / 2, wx + ww, wy + wh / 2, p); p.setStyle(Paint.Style.FILL);
    }
    private void glow(Canvas c, float x, float y, float rad, int col) { p.setShader(new RadialGradient(x, y, rad, new int[] { col, 0 }, null, Shader.TileMode.CLAMP)); c.drawCircle(x, y, rad, p); p.setShader(null); }
    private void tree(Canvas c, float tx, float ty, float th, double t, boolean snow, int i) {
        p.setColor(0xFF5B3D28); c.drawRect(tx - 5, ty - th * 0.3f, tx + 5, ty, p); float sway = (float) Math.sin(t * 0.9 + i) * 3f;
        for (int k = 0; k < 3; k++) { float yy = ty - th * (0.25f + 0.28f * k); p.setColor(snow ? 0xFF2F6B4A : 0xFF2E8B4E); tri(c, tx - th * (0.34f - 0.07f * k), yy, tx + th * (0.34f - 0.07f * k), yy, tx + sway, yy - th * 0.42f); if (snow) { p.setColor(0xFFFFFFFF); c.drawCircle(tx + sway * 0.6f, yy - th * 0.36f, th * 0.05f, p); } }
    }
    private void car(Canvas c, float x, float y, float s, int col, double t, boolean lights) {
        p.setColor(col); r.set(x - s * 1.3f, y - s * 0.85f, x + s * 1.3f, y - s * 0.25f); c.drawRoundRect(r, s * 0.2f, s * 0.2f, p); r.set(x - s * 0.75f, y - s * 1.35f, x + s * 0.65f, y - s * 0.7f); c.drawRoundRect(r, s * 0.25f, s * 0.25f, p);
        p.setColor(0xFFCFE8FF); r.set(x - s * 0.6f, y - s * 1.22f, x - s * 0.08f, y - s * 0.85f); c.drawRect(r, p); r.set(x + s * 0.04f, y - s * 1.22f, x + s * 0.52f, y - s * 0.85f); c.drawRect(r, p);
        p.setColor(0xFF1B1B22); c.drawCircle(x - s * 0.75f, y - s * 0.25f, s * 0.27f, p); c.drawCircle(x + s * 0.75f, y - s * 0.25f, s * 0.27f, p); p.setColor(0xFF9AA0A6); c.drawCircle(x - s * 0.75f, y - s * 0.25f, s * 0.11f, p); c.drawCircle(x + s * 0.75f, y - s * 0.25f, s * 0.11f, p);
        if (lights) { glow(c, x + s * 1.3f, y - s * 0.55f, s * 1.1f, 0x99FFF0A8); glow(c, x - s * 1.3f, y - s * 0.55f, s * 0.6f, 0x88FF5A4A); }
    }
    private void parkBack(Canvas c, float x0, float w, float h, float ground, double t, boolean day, boolean rain, boolean snow, boolean clear) {
        path.reset(); path.moveTo(x0, ground); path.quadTo(x0 + w * 0.25f, ground - h * 0.16f, x0 + w * 0.5f, ground - h * 0.04f); path.quadTo(x0 + w * 0.78f, ground - h * 0.2f, x0 + w, ground - h * 0.03f); path.lineTo(x0 + w, h * 1.1f); path.lineTo(x0, h * 1.1f); path.close();
        p.setColor(snow ? 0xFFDDE7EF : rain ? 0xFF4F6B55 : 0xFF6FB26A); c.drawPath(path, p);
        p.setColor(snow ? 0xFFF6FAFD : rain ? 0xFF3E5A46 : 0xFF58A257); c.drawRect(x0, ground, x0 + w, h * 1.1f, p);
        p.setColor(snow ? 0xFFBFD9EC : 0xFF5DA9D6); r.set(x0 + w * 0.10f, ground + h * 0.02f, x0 + w * 0.42f, ground + h * 0.10f); c.drawOval(r, p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2); p.setColor(0x88FFFFFF); for (int i = 0; i < 2; i++) { float k = (float) ((t * 0.3 + i * 0.5) % 1.0); p.setAlpha((int) (140 * (1 - k))); r.set(x0 + w * 0.26f - w * 0.07f * k, ground + h * 0.06f - h * 0.012f * k, x0 + w * 0.26f + w * 0.07f * k, ground + h * 0.06f + h * 0.02f * k); c.drawOval(r, p); } p.setAlpha(255); p.setStyle(Paint.Style.FILL);
    }
    private void parkFront(Canvas c, float x0, float w, float h, float ground, double t, boolean day, boolean snow, boolean clear) {
        tree(c, x0 + w * 0.08f, ground + h * 0.01f, h * 0.30f, t, snow, 0); tree(c, x0 + w * 0.42f, ground + h * 0.01f, h * 0.24f, t, snow, 1); tree(c, x0 + w * 0.93f, ground + h * 0.01f, h * 0.27f, t, snow, 2);
        float bx = x0 + w * 0.70f; p.setColor(0xFF8A5A3A); r.set(bx - h * 0.2f, ground - h * 0.03f, bx + h * 0.2f, ground + h * 0.0f); c.drawRect(r, p); r.set(bx - h * 0.2f, ground - h * 0.13f, bx + h * 0.2f, ground - h * 0.08f); c.drawRect(r, p);
        p.setColor(0xFF4A3526); c.drawRect(bx - h * 0.17f, ground - h * 0.13f, bx - h * 0.15f, ground + h * 0.06f, p); c.drawRect(bx + h * 0.15f, ground - h * 0.13f, bx + h * 0.17f, ground + h * 0.06f, p);
        if (!snow) for (int i = 0; i < 9; i++) { float fx = x0 + w * (0.05f + 0.105f * i), fy = ground + h * (0.04f + 0.05f * py[i]), sw = (float) Math.sin(t * 1.6 + i) * 4f; p.setColor(0xFF2E7D32); p.setStrokeWidth(3); c.drawLine(fx, fy, fx + sw, fy - h * 0.045f, p); p.setColor(i % 3 == 0 ? 0xFFFF7BA5 : i % 3 == 1 ? 0xFFFFE066 : 0xFFFFFFFF); c.drawCircle(fx + sw, fy - h * 0.05f, h * 0.014f, p); }
        if (clear && day) for (int i = 0; i < 2; i++) { float bx2 = x0 + w * (0.25f + 0.5f * i) + (float) Math.sin(t * 0.7 + i * 2) * w * 0.12f, byy = h * 0.45f + (float) Math.sin(t * 1.3 + i) * h * 0.08f, fl = (float) Math.abs(Math.sin(t * 9)); p.setColor(i == 0 ? 0xFFFF9F43 : 0xFFB57BFF); r.set(bx2 - 9 * fl - 2, byy - 7, bx2, byy + 7); c.drawOval(r, p); r.set(bx2, byy - 7, bx2 + 9 * fl + 2, byy + 7); c.drawOval(r, p); }
    }
    private void streetBack(Canvas c, float x0, float w, float h, float ground, double t, boolean day, boolean rain, boolean snow) {
        p.setColor(snow ? 0xFFE6EDF2 : 0xFFA9AEB4); c.drawRect(x0, ground, x0 + w, ground + h * 0.115f, p);
        float fx = x0 + w * 0.55f; p.setColor(day ? 0xFFB5654A : 0xFF6A3C34); c.drawRect(fx, -h * 0.1f, x0 + w, ground, p);
        p.setColor(0x22000000); for (int row = 0; row < 14; row++) c.drawRect(fx, row * h * 0.06f, x0 + w, row * h * 0.06f + 2, p);
        for (int i = 0; i < 4; i++) { float wx = fx + w * (0.05f + 0.19f * (i % 2)), wy = h * (0.08f + 0.26f * (i / 2)); p.setColor(!day ? (i % 3 == 0 ? 0xFF2A3350 : 0xFFFFD98A) : 0xFF9CCDF2); c.drawRect(wx, wy, wx + w * 0.11f, wy + h * 0.17f, p); p.setColor(0xFFF2E6D8); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4); c.drawRect(wx, wy, wx + w * 0.11f, wy + h * 0.17f, p); p.setStyle(Paint.Style.FILL); }
        p.setColor(0xFF3A2620); r.set(x0 + w * 0.88f, ground - h * 0.50f, x0 + w * 0.985f, ground); c.drawRoundRect(r, 8, 8, p); p.setColor(0xFFFFD98A); p.setAlpha(day ? 60 : 200); r.set(x0 + w * 0.895f, ground - h * 0.48f, x0 + w * 0.98f, ground); c.drawRect(r, p); p.setAlpha(255);
    }
    private void streetFront(Canvas c, float x0, float w, float h, float ground, double t, boolean day) {
        float lx = x0 + w * 0.22f; p.setColor(0xFF2B2F36); c.drawRect(lx - 4, ground - h * 0.55f, lx + 4, ground + h * 0.02f, p); r.set(lx - 4, ground - h * 0.57f, lx + h * 0.1f, ground - h * 0.54f); c.drawRect(r, p);
        p.setColor(day ? 0xFFE9E3C8 : 0xFFFFE9A6); c.drawCircle(lx + h * 0.09f, ground - h * 0.53f, h * 0.025f, p); if (!day) glow(c, lx + h * 0.09f, ground - h * 0.45f, h * 0.45f, 0x66FFE39A);
        float sx = x0 + w * 0.45f; p.setColor(0xFF6B7078); c.drawRect(sx - 3, ground - h * 0.36f, sx + 3, ground + h * 0.02f, p); p.setColor(0xFF2E7DD1); r.set(sx - h * 0.06f, ground - h * 0.46f, sx + h * 0.06f, ground - h * 0.34f); c.drawRoundRect(r, 6, 6, p);
        p.setColor(0xFFFFFFFF); p.setTextAlign(Paint.Align.CENTER); p.setTextSize(h * 0.05f); p.setFakeBoldText(true); c.drawText("BUS", sx, ground - h * 0.38f, p); p.setFakeBoldText(false);
        p.setColor(0xFF2E5FA8); r.set(x0 + w * 0.60f, ground - h * 0.13f, x0 + w * 0.66f, ground + h * 0.02f); c.drawRoundRect(r, 8, 8, p);
    }
    private void roomBack(Canvas c, int z, float x0, float w, float h, float ground, double t, boolean day, boolean rain, boolean snow) {
        int wall = z == 0 ? (day ? 0xFFE8D9C5 : 0xFF2E2028) : z == 1 ? (day ? 0xFFD6E6E2 : 0xFF222C33) : (day ? 0xFFDAD4EC : 0xFF241F36);
        p.setColor(wall); c.drawRect(x0, -h * 0.1f, x0 + w + 1, ground, p);
        p.setColor(day ? 0xFF8A5F43 : 0xFF2A1A16); c.drawRect(x0, ground, x0 + w + 1, h * 1.1f, p); p.setColor(day ? 0xFF6E4A33 : 0xFF4A2C22); c.drawRect(x0, ground, x0 + w + 1, ground + h * 0.012f, p);
        if (z == 0) window(c, x0 + w * 0.12f, h * 0.30f, w * 0.17f, h * 0.27f, t, day, rain, snow);
        if (z == 1) window(c, x0 + w * 0.30f, h * 0.28f, w * 0.20f, h * 0.20f, t, day, rain, snow);
        if (z == 2) window(c, x0 + w * 0.70f, h * 0.30f, w * 0.17f, h * 0.24f, t, day, rain, snow);
    }
    private void roomFront(Canvas c, int z, float x0, float w, float h, float ground, double t, boolean day) {
        if (z == 0) {
            float lx = x0 + w * 0.72f, ly = h * 0.42f, fl = 0.94f + 0.06f * (float) Math.sin(t * 2.3) * (float) Math.sin(t * 5.1);
            if (!day) glow(c, lx, ly, h * 0.75f * fl, 0x77FFC875);
            p.setColor(0xFF1E1412); p.setStrokeWidth(h * 0.012f); c.drawLine(lx, ly, lx, ground, p); r.set(lx - h * 0.06f, ground - h * 0.012f, lx + h * 0.06f, ground + h * 0.01f); c.drawOval(r, p);
            path.reset(); path.moveTo(lx - h * 0.05f, ly - h * 0.1f); path.lineTo(lx + h * 0.05f, ly - h * 0.1f); path.lineTo(lx + h * 0.085f, ly + h * 0.02f); path.lineTo(lx - h * 0.085f, ly + h * 0.02f); path.close(); p.setColor(day ? 0xFFF2E3C4 : 0xFFFFD79A); c.drawPath(path, p);
            float ax = x0 + w * 0.5f, aw = h * 0.34f;
            p.setColor(0xFF5B2F3A); r.set(ax - h * 0.42f, ground - h * 0.015f, ax + h * 0.42f, ground + h * 0.07f); c.drawOval(r, p);
            p.setColor(0xFF7A3E45); r.set(ax - aw, ground - h * 0.50f, ax + aw, ground - h * 0.02f); c.drawRoundRect(r, h * 0.09f, h * 0.09f, p); p.setColor(0xFF8C4A52); r.set(ax - aw * 0.82f, ground - h * 0.22f, ax + aw * 0.82f, ground - h * 0.03f); c.drawRoundRect(r, h * 0.05f, h * 0.05f, p);
            if (!(arrived && actv == A_READ && act < 0.5f)) { p.setColor(0xFF7A3E45); r.set(ax - aw * 1.12f, ground - h * 0.30f, ax - aw * 0.76f, ground); c.drawRoundRect(r, h * 0.05f, h * 0.05f, p); r.set(ax + aw * 0.76f, ground - h * 0.30f, ax + aw * 1.12f, ground); c.drawRoundRect(r, h * 0.05f, h * 0.05f, p); }
            p.setColor(0xFFB5654A); c.drawRect(x0 - 2, -h * 0.1f, x0 + w * 0.012f, ground - h * 0.50f, p);
        } else if (z == 1) {
            if (!day) glow(c, x0 + w * 0.45f, h * 0.22f, h * 0.7f, 0x66FFF1C4);
            p.setColor(0xFF2B2F36); c.drawRect(x0 + w * 0.45f - 2, -h * 0.1f, x0 + w * 0.45f + 2, h * 0.16f, p); p.setColor(0xFFFFE9A6); tri(c, x0 + w * 0.45f - h * 0.06f, h * 0.22f, x0 + w * 0.45f + h * 0.06f, h * 0.22f, x0 + w * 0.45f, h * 0.14f);
            p.setColor(day ? 0xFFF4F1EA : 0xFF8F8A86); r.set(x0 + w * 0.82f, ground - h * 0.60f, x0 + w * 0.95f, ground); c.drawRoundRect(r, 10, 10, p); p.setColor(0x33000000); c.drawRect(x0 + w * 0.82f, ground - h * 0.36f, x0 + w * 0.95f, ground - h * 0.355f, p); c.drawRect(x0 + w * 0.835f, ground - h * 0.52f, x0 + w * 0.84f, ground - h * 0.40f, p);
            p.setColor(0xFF5E7C8A); c.drawRect(x0 + w * 0.18f, ground - h * 0.24f, x0 + w * 0.78f, ground, p); p.setColor(0xFFE9E2D2); c.drawRect(x0 + w * 0.17f, ground - h * 0.27f, x0 + w * 0.79f, ground - h * 0.24f, p);
            p.setColor(0x33000000); for (int i = 1; i < 4; i++) c.drawRect(x0 + w * (0.18f + 0.15f * i), ground - h * 0.22f, x0 + w * (0.18f + 0.15f * i) + 2, ground - h * 0.02f, p);
            float px0 = x0 + w * 0.56f, py0 = ground - h * 0.27f; p.setColor(0xFF2B2F36); c.drawRect(px0 - h * 0.09f, py0 - h * 0.012f, px0 + h * 0.09f, py0, p);
            p.setColor(0xFFD9483B); r.set(px0 - h * 0.07f, py0 - h * 0.09f, px0 + h * 0.07f, py0 - h * 0.012f); c.drawRoundRect(r, 8, 8, p); p.setColor(0xFF2B2F36); c.drawRect(px0 - h * 0.085f, py0 - h * 0.075f, px0 + h * 0.085f, py0 - h * 0.065f, p);
            for (int i = 0; i < 3; i++) { float k = (float) ((t * 0.4 + i / 3.0) % 1.0); p.setColor(0xFFFFFFFF); p.setAlpha((int) (90 * (1 - k))); c.drawCircle(px0 + (float) Math.sin(t * 2 + i * 2) * h * 0.02f, py0 - h * 0.10f - k * h * 0.16f, h * (0.012f + 0.02f * k), p); } p.setAlpha(255);
        } else {
            float bx = x0 + w * 0.60f; if (!day) glow(c, x0 + w * 0.36f, ground - h * 0.30f, h * 0.5f, 0x66FFC875);
            p.setColor(0xFF6B4A35); r.set(bx - h * 0.50f, ground - h * 0.34f, bx - h * 0.44f, ground + h * 0.02f); c.drawRect(r, p); r.set(bx - h * 0.50f, ground - h * 0.10f, bx + h * 0.46f, ground + h * 0.02f); c.drawRect(r, p);
            p.setColor(0xFFF4F1EA); r.set(bx - h * 0.44f, ground - h * 0.18f, bx + h * 0.44f, ground - h * 0.08f); c.drawRoundRect(r, h * 0.03f, h * 0.03f, p); p.setColor(0xFFFFFFFF); r.set(bx - h * 0.42f, ground - h * 0.25f, bx - h * 0.2f, ground - h * 0.16f); c.drawRoundRect(r, h * 0.04f, h * 0.04f, p);
            if (!(arrived && actv == A_SLEEP && act < 0.5f)) { p.setColor(0xFF6C7BD9); r.set(bx - h * 0.16f, ground - h * 0.21f, bx + h * 0.44f, ground - h * 0.07f); c.drawRoundRect(r, h * 0.04f, h * 0.04f, p); }
            float nx = x0 + w * 0.36f; p.setColor(0xFF5B3D28); c.drawRect(nx - h * 0.06f, ground - h * 0.16f, nx + h * 0.06f, ground, p); p.setColor(0xFF2B2F36); c.drawRect(nx - 2, ground - h * 0.26f, nx + 2, ground - h * 0.16f, p); p.setColor(day ? 0xFFF2E3C4 : 0xFFFFD79A); tri(c, nx - h * 0.05f, ground - h * 0.24f, nx + h * 0.05f, ground - h * 0.24f, nx, ground - h * 0.34f);
            float sx = x0 + w * 0.10f; p.setColor(0xFF5B3D28); c.drawRect(sx - h * 0.13f, ground - h * 0.56f, sx + h * 0.13f, ground, p);
            for (int row = 0; row < 3; row++) { p.setColor(0xFF3A2620); c.drawRect(sx - h * 0.115f, ground - h * (0.53f - 0.18f * row), sx + h * 0.115f, ground - h * (0.39f - 0.18f * row), p); for (int i = 0; i < 6; i++) { p.setColor(HOLI[(i + row * 2) % 6]); c.drawRect(sx - h * 0.105f + i * h * 0.035f, ground - h * (0.51f - 0.18f * row) + (i % 2) * 4, sx - h * 0.08f + i * h * 0.035f, ground - h * (0.39f - 0.18f * row), p); } }
        }
        if (z > 0) { p.setColor(0xFF3A2A26); c.drawRect(x0 - w * 0.012f, -h * 0.1f, x0 + w * 0.012f, ground - h * 0.52f, p); }
    }
    private void lakeBack(Canvas c, float x0, float w, float h, float ground, double t, boolean snow, boolean rain) {
        p.setColor(snow ? 0xFFF6FAFD : rain ? 0xFF3E5A46 : 0xFF58A257); c.drawRect(x0 - w, ground, x0 + w, h * 1.1f, p);
        path.reset(); path.moveTo(x0 - w, ground); path.quadTo(x0 + w * 0.3f, ground - h * 0.22f, x0 + w * 0.7f, ground - h * 0.05f); path.quadTo(x0 + w * 0.9f, ground - h * 0.12f, x0 + w, ground); path.close(); p.setColor(snow ? 0xFFDDE7EF : rain ? 0xFF4F6B55 : 0xFF6FB26A); c.drawPath(path, p);
        p.setColor(snow ? 0xFFBFD9EC : rain ? 0xFF4F7F9E : 0xFF4FA3D8); r.set(x0 + w * 0.02f, ground - h * 0.01f, x0 + w * 0.62f, ground + h * 0.11f); c.drawOval(r, p);
        p.setColor(0x55FFFFFF); for (int i = 0; i < 5; i++) { float sx = x0 + w * (0.08f + 0.1f * i) + (float) Math.sin(t * 0.5 + i) * w * 0.02f, sy = ground + h * (0.02f + 0.015f * (i % 3)); c.drawRect(sx, sy, sx + w * 0.05f, sy + 2, p); }
    }
    private void lakeFront(Canvas c, float x0, float w, float h, float ground, double t, boolean snow) {
        float bx = x0 + w * (0.22f + 0.10f * (float) Math.sin(t * 0.12)), by = ground + h * 0.045f + (float) Math.sin(t * 1.4) * h * 0.006f;                 // sailing boat
        c.save(); c.rotate((float) Math.sin(t * 1.4) * 3, bx, by); p.setColor(0xFF8A5A3A); path.reset(); path.moveTo(bx - h * 0.11f, by - h * 0.03f); path.lineTo(bx + h * 0.11f, by - h * 0.03f); path.lineTo(bx + h * 0.07f, by + h * 0.02f); path.lineTo(bx - h * 0.07f, by + h * 0.02f); path.close(); c.drawPath(path, p);
        p.setColor(0xFF5B3D28); c.drawRect(bx - 2, by - h * 0.24f, bx + 2, by - h * 0.03f, p); p.setColor(0xFFFFFFFF); tri(c, bx + 4, by - h * 0.23f, bx + 4, by - h * 0.05f, bx + h * 0.10f, by - h * 0.05f); p.setColor(0xFFE2574C); tri(c, bx - 4, by - h * 0.20f, bx - 4, by - h * 0.05f, bx - h * 0.07f, by - h * 0.05f); c.restore();
        for (int i = 0; i < 3; i++) { float dx = x0 + w * (0.06f + ((float) (t * 0.02 * (1 + 0.3 * i)) + 0.3f * i) % 0.5f), dy = ground + h * (0.075f + 0.012f * i) + (float) Math.sin(t * 3 + i) * 2; p.setColor(i == 0 ? 0xFFFFFFFF : 0xFFFFE08A); r.set(dx - h * 0.028f, dy - h * 0.016f, dx + h * 0.028f, dy + h * 0.014f); c.drawOval(r, p); c.drawCircle(dx + h * 0.026f, dy - h * 0.026f, h * 0.014f, p); p.setColor(0xFFFF8A1F); tri(c, dx + h * 0.038f, dy - h * 0.03f, dx + h * 0.038f, dy - h * 0.02f, dx + h * 0.056f, dy - h * 0.024f); }   // ducks
        float dkx = x0 + w * 0.56f; p.setColor(0xFF8A5A3A); c.drawRect(dkx, ground + h * 0.015f, x0 + w * 0.80f, ground + h * 0.04f, p); p.setColor(0xFF5B3D28); for (int i = 0; i < 4; i++) c.drawRect(dkx + w * 0.06f * i, ground + h * 0.04f, dkx + w * 0.06f * i + 6, ground + h * 0.10f, p);      // dock
        for (int i = 0; i < 6; i++) { float rx = x0 + w * (0.03f + 0.012f * i) + (i > 2 ? w * 0.56f : 0), sw = (float) Math.sin(t * 1.2 + i) * 4; p.setColor(0xFF3F7A3A); p.setStrokeWidth(3); c.drawLine(rx, ground + h * 0.03f, rx + sw, ground - h * (0.10f + 0.02f * (i % 3)), p); p.setColor(0xFF6B4A2E); r.set(rx + sw - 3, ground - h * (0.13f + 0.02f * (i % 3)), rx + sw + 3, ground - h * (0.08f + 0.02f * (i % 3))); c.drawRoundRect(r, 3, 3, p); }   // reeds
        tree(c, x0 + w * 0.90f, ground + h * 0.01f, h * 0.28f, t, snow, 5);
    }
    private void playFront(Canvas c, float x0, float w, float h, float ground, double t, boolean snow) {
        float sx = x0 + w * 0.5f, top = ground - h * 0.52f; p.setColor(0xFFD9483B); p.setStrokeWidth(h * 0.02f); p.setStrokeCap(Paint.Cap.ROUND);                              // swing set
        c.drawLine(sx - w * 0.14f, ground + h * 0.03f, sx - w * 0.10f, top, p); c.drawLine(sx + w * 0.14f, ground + h * 0.03f, sx + w * 0.10f, top, p); c.drawLine(sx - w * 0.11f, top, sx + w * 0.11f, top, p);
        boolean on = arrived && actv == A_SWING && act < 0.5f; float ang = (float) Math.sin(t * 2.2) * (on ? 26f : 6f);
        c.save(); c.rotate(ang, sx, top); p.setColor(0xFF8D949C); p.setStrokeWidth(2.5f); c.drawLine(sx - h * 0.09f, top, sx - h * 0.09f, top + h * 0.40f, p); c.drawLine(sx + h * 0.09f, top, sx + h * 0.09f, top + h * 0.40f, p); p.setColor(0xFF2E5FA8); r.set(sx - h * 0.12f, top + h * 0.39f, sx + h * 0.12f, top + h * 0.42f); c.drawRoundRect(r, 4, 4, p); c.restore();
        float lx = x0 + w * 0.16f; p.setColor(0xFFFFC233); path.reset(); path.moveTo(lx, ground - h * 0.34f); path.lineTo(lx + w * 0.16f, ground + h * 0.03f); path.lineTo(lx + w * 0.13f, ground + h * 0.03f); path.lineTo(lx, ground - h * 0.28f); path.close(); c.drawPath(path, p);       // slide
        p.setColor(0xFF2E9D57); p.setStrokeWidth(h * 0.014f); c.drawLine(lx - w * 0.03f, ground + h * 0.03f, lx - w * 0.03f, ground - h * 0.36f, p); c.drawLine(lx, ground + h * 0.03f, lx, ground - h * 0.36f, p); for (int i = 0; i < 5; i++) c.drawLine(lx - w * 0.03f, ground - h * 0.06f * i, lx, ground - h * 0.06f * i, p);
        float bx = x0 + w * 0.82f; p.setColor(0xFFE8D39A); r.set(bx - h * 0.2f, ground + h * 0.0f, bx + h * 0.2f, ground + h * 0.07f); c.drawOval(r, p); p.setColor(0xFFE2574C); r.set(bx - h * 0.03f, ground - h * 0.03f, bx + h * 0.03f, ground + h * 0.03f); c.drawRect(r, p);          // sandbox and bucket
        float kx = x0 + w * 0.70f + (float) Math.sin(t * 0.6) * w * 0.05f, ky = h * 0.22f + (float) Math.sin(t * 0.9) * h * 0.04f, ks = h * 0.06f; p.setColor(0xFFFF4F9A); path.reset(); path.moveTo(kx, ky - ks); path.lineTo(kx + ks * 0.75f, ky); path.lineTo(kx, ky + ks); path.lineTo(kx - ks * 0.75f, ky); path.close(); c.drawPath(path, p);
        p.setColor(0xAAFFFFFF); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1.5f); path.reset(); path.moveTo(kx, ky + ks); path.quadTo(kx + w * 0.04f, ky + h * 0.3f, bx, ground); c.drawPath(path, p); p.setStyle(Paint.Style.FILL);
        float ballx = x0 + w * 0.35f + (float) Math.sin(t * 0.8) * w * 0.05f, bally = ground + h * 0.05f - (float) Math.abs(Math.sin(t * 3.4)) * h * 0.12f; p.setColor(0xFFFF8A1F); c.drawCircle(ballx, bally, h * 0.025f, p);   // bouncing ball
        tree(c, x0 + w * 0.97f, ground + h * 0.01f, h * 0.26f, t, snow, 7);
    }
    private void tower(Canvas c, float x, float base, float tw, float th, int col, boolean day, int seed) {
        p.setColor(col); c.drawRect(x - tw / 2, base - th, x + tw / 2, base, p);
        int cols = Math.max(2, (int) (tw / 9)), rows = (int) (th / 13);
        for (int i = 0; i < cols; i++) for (int j = 0; j < rows; j++) { boolean lit = ((i * 7 + j * 13 + seed) % 5) < (day ? 0 : 3); p.setColor(lit ? 0xFFFFD98A : (day ? 0x22FFFFFF : 0x22000000)); float wx = x - tw / 2 + (i + 0.3f) * tw / cols, wy = base - th + 6 + j * 13; c.drawRect(wx, wy, wx + tw / cols * 0.45f, wy + 6, p); }
    }
    /** Downtown Columbus, Ohio: LeVeque Tower, Rhodes Tower, Huntington Center, the Statehouse, a Scioto bridge. */
    private void columbus(Canvas c, float ox, float w, float h, float ground, double t, boolean day) {
        float base = ground - h * 0.02f; int a = day ? 0xFF8496AD : 0xFF1C2540, b = day ? 0xFF6F8299 : 0xFF161E36;
        tower(c, ox + w * 0.06f, base, w * 0.05f, h * 0.22f, b, day, 1); tower(c, ox + w * 0.36f, base, w * 0.06f, h * 0.30f, b, day, 2); tower(c, ox + w * 0.52f, base, w * 0.055f, h * 0.34f, a, day, 3);
        p.setColor(b); tri(c, ox + w * 0.4925f, base - h * 0.34f, ox + w * 0.5475f, base - h * 0.34f, ox + w * 0.5475f, base - h * 0.39f);                                            // Huntington Center's slanted crown
        tower(c, ox + w * 0.44f, base, w * 0.05f, h * 0.44f, a, day, 4); p.setColor(a); c.drawRect(ox + w * 0.425f, base - h * 0.46f, ox + w * 0.455f, base - h * 0.44f, p);          // Rhodes Tower
        float lx = ox + w * 0.24f; int lv = day ? 0xFFCFC3A8 : 0xFF2A2F47;                                                                                                              // LeVeque Tower: stepped, with a spire
        tower(c, lx, base, w * 0.075f, h * 0.20f, lv, day, 5); tower(c, lx, base - h * 0.20f, w * 0.05f, h * 0.16f, lv, day, 6); tower(c, lx, base - h * 0.36f, w * 0.03f, h * 0.08f, lv, day, 7);
        p.setColor(lv); tri(c, lx - w * 0.015f, base - h * 0.44f, lx + w * 0.015f, base - h * 0.44f, lx, base - h * 0.52f); if (!day) glow(c, lx, base - h * 0.44f, h * 0.10f, 0x88FFD98A);
        float sx = ox + w * 0.74f; int st = day ? 0xFFE3DCC8 : 0xFF3A3F55;                                                                                                              // the Statehouse: columns and a flat-topped drum
        p.setColor(st); c.drawRect(sx - w * 0.10f, base - h * 0.11f, sx + w * 0.10f, base, p); c.drawRect(sx - w * 0.035f, base - h * 0.19f, sx + w * 0.035f, base - h * 0.11f, p); c.drawRect(sx - w * 0.04f, base - h * 0.20f, sx + w * 0.04f, base - h * 0.19f, p);
        tri(c, sx - w * 0.06f, base - h * 0.11f, sx + w * 0.06f, base - h * 0.11f, sx, base - h * 0.145f);
        p.setColor(day ? 0xFFB9B29E : 0xFF23283C); for (int i = 0; i < 8; i++) c.drawRect(sx - w * 0.055f + i * w * 0.0155f, base - h * 0.10f, sx - w * 0.055f + i * w * 0.0155f + 3, base, p);
        p.setColor(0xFFD32F2F); c.drawRect(sx - 1, base - h * 0.27f, sx + 1, base - h * 0.20f, p); float fw2 = (float) Math.sin(t * 3) * 2; path.reset(); path.moveTo(sx + 1, base - h * 0.27f); path.lineTo(sx + w * 0.022f, base - h * 0.262f + fw2); path.lineTo(sx + 1, base - h * 0.245f); path.close(); c.drawPath(path, p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4); p.setColor(day ? 0xFFF2F2F2 : 0xFF4A5372); r.set(ox + w * 0.86f, base - h * 0.10f, ox + w * 1.0f, base + h * 0.10f); c.drawArc(r, 180, 180, false, p); p.setStrokeWidth(1.5f); for (int i = 1; i < 7; i++) { float bx = ox + w * (0.86f + 0.02f * i); c.drawLine(bx, base, bx, base - (float) Math.sqrt(Math.max(0, 1 - Math.pow((i - 3.5) / 3.5, 2))) * h * 0.10f, p); } p.setStyle(Paint.Style.FILL);   // Scioto bridge arch
    }
    /** Kathmandu: the Himalaya, a great stupa with its eyes and prayer flags, Dharahara tower, a tiered pagoda temple. */
    private void kathmandu(Canvas c, float ox, float w, float h, float ground, double t, boolean day) {
        float base = ground - h * 0.02f;
        for (int i = 0; i < 5; i++) { float mx2 = ox + w * (0.1f + 0.2f * i), mh = h * (0.30f + 0.10f * ((i * 3) % 4) / 3f), mw = w * 0.17f; p.setColor(day ? 0xFF8FA3C2 : 0xFF232C4A); tri(c, mx2 - mw, base, mx2 + mw, base, mx2, base - mh); p.setColor(day ? 0xFFFFFFFF : 0xFFAAB6D6); tri(c, mx2 - mw * 0.28f, base - mh * 0.72f, mx2 + mw * 0.28f, base - mh * 0.72f, mx2, base - mh); }
        float sx = ox + w * 0.30f, sr = h * 0.15f;                                                                                                            // stupa
        p.setColor(day ? 0xFFE9E4D8 : 0xFF6E7186); c.drawRect(sx - sr * 1.5f, base - h * 0.03f, sx + sr * 1.5f, base, p); p.setColor(day ? 0xFFFFFFFF : 0xFF9A9DB5); r.set(sx - sr, base - h * 0.03f - sr, sx + sr, base - h * 0.03f + sr); c.drawArc(r, 180, 180, true, p);
        float cy2 = base - h * 0.03f - sr; p.setColor(0xFFE0A526); c.drawRect(sx - sr * 0.3f, cy2 - sr * 0.42f, sx + sr * 0.3f, cy2 + sr * 0.02f, p);
        p.setColor(0xFFFFFFFF); r.set(sx - sr * 0.24f, cy2 - sr * 0.3f, sx - sr * 0.04f, cy2 - sr * 0.14f); c.drawOval(r, p); r.set(sx + sr * 0.04f, cy2 - sr * 0.3f, sx + sr * 0.24f, cy2 - sr * 0.14f); c.drawOval(r, p); p.setColor(0xFF1E3A8A); c.drawCircle(sx - sr * 0.14f, cy2 - sr * 0.21f, sr * 0.05f, p); c.drawCircle(sx + sr * 0.14f, cy2 - sr * 0.21f, sr * 0.05f, p);
        p.setColor(0xFFE0A526); for (int i = 0; i < 6; i++) c.drawRect(sx - sr * (0.26f - 0.035f * i), cy2 - sr * (0.5f + 0.1f * i), sx + sr * (0.26f - 0.035f * i), cy2 - sr * (0.42f + 0.1f * i), p); tri(c, sx - sr * 0.07f, cy2 - sr * 1.02f, sx + sr * 0.07f, cy2 - sr * 1.02f, sx, cy2 - sr * 1.3f);
        for (int sg = -1; sg <= 1; sg += 2) { p.setColor(0x99FFFFFF); p.setStrokeWidth(1.5f); c.drawLine(sx, cy2 - sr * 1.1f, sx + sg * sr * 1.9f, base - h * 0.03f, p); for (int i = 1; i < 9; i++) { float k = i / 9f, fx3 = sx + sg * sr * 1.9f * k, fy3 = cy2 - sr * 1.1f + (base - h * 0.03f - cy2 + sr * 1.1f) * k; p.setColor(new int[] { 0xFF2E7DD1, 0xFFFFFFFF, 0xFFD32F2F, 0xFF2E9D57, 0xFFFFD54A }[i % 5]); float fl2 = (float) Math.sin(t * 4 + i) * 2; tri(c, fx3 - 5, fy3, fx3 + 5, fy3, fx3 + fl2, fy3 + 10); } }
        float dx2 = ox + w * 0.56f; p.setColor(day ? 0xFFF4F1EA : 0xFF8588A0); c.drawRect(dx2 - w * 0.012f, base - h * 0.34f, dx2 + w * 0.012f, base, p); c.drawRect(dx2 - w * 0.02f, base - h * 0.27f, dx2 + w * 0.02f, base - h * 0.255f, p); c.drawRect(dx2 - w * 0.022f, base - h * 0.04f, dx2 + w * 0.022f, base, p);     // Dharahara
        p.setColor(0xFFB87333); tri(c, dx2 - w * 0.014f, base - h * 0.34f, dx2 + w * 0.014f, base - h * 0.34f, dx2, base - h * 0.42f);
        float px2 = ox + w * 0.80f;                                                                                                                            // pagoda temple on its stepped plinth
        for (int i = 0; i < 3; i++) { p.setColor(day ? 0xFFB5654A : 0xFF4A2C28); c.drawRect(px2 - w * (0.10f - 0.02f * i), base - h * 0.025f * (i + 1), px2 + w * (0.10f - 0.02f * i), base - h * 0.025f * i, p); }
        for (int i = 0; i < 3; i++) { float ry = base - h * (0.075f + 0.085f * i), rw = w * (0.085f - 0.022f * i); p.setColor(day ? 0xFF9C4A32 : 0xFF3E2522); c.drawRect(px2 - rw * 0.5f, ry - h * 0.05f, px2 + rw * 0.5f, ry, p); p.setColor(day ? 0xFF5A3324 : 0xFF241615); path.reset(); path.moveTo(px2 - rw * 1.15f, ry - h * 0.045f); path.lineTo(px2 + rw * 1.15f, ry - h * 0.045f); path.lineTo(px2 + rw * 0.5f, ry - h * 0.085f); path.lineTo(px2 - rw * 0.5f, ry - h * 0.085f); path.close(); c.drawPath(path, p); }
        p.setColor(0xFFE0A526); tri(c, px2 - 4, base - h * 0.33f, px2 + 4, base - h * 0.33f, px2, base - h * 0.38f);
    }
    /** A dog seen from the side: it trots with all four legs, wags its tail, and sits panting when it stops. */
    private void dog(Canvas c, float x, float y, float s, double t, int coat, int patch, int dir, boolean run) {
        c.save(); c.scale(dir, 1, x, y);
        float bob = run ? (float) Math.abs(Math.sin(t * 11)) * s * 0.05f : 0, sit = run ? 0 : s * 0.10f;
        p.setColor(0x33000000); r.set(x - s * 0.55f, y - s * 0.03f, x + s * 0.6f, y + s * 0.05f); c.drawOval(r, p);
        p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeWidth(s * 0.11f); p.setColor(coat);
        for (int i = 0; i < 4; i++) { float lx = x + (i < 2 ? -s * 0.36f : s * 0.30f) + (i % 2) * s * 0.10f, sw = run ? (float) Math.sin(t * 11 + (i % 2) * Math.PI + (i < 2 ? 0 : 1.2)) * s * 0.20f : (i < 2 ? s * 0.10f : 0); c.drawLine(lx, y - s * 0.34f - bob + (i < 2 ? sit : 0), lx + sw, y - s * 0.02f, p); }
        c.save(); c.rotate(-(run ? 0 : 14), x, y - s * 0.3f);
        r.set(x - s * 0.5f, y - s * 0.66f - bob, x + s * 0.44f, y - s * 0.28f - bob); c.drawRoundRect(r, s * 0.18f, s * 0.18f, p);
        p.setColor(patch); r.set(x + s * 0.18f, y - s * 0.56f - bob, x + s * 0.46f, y - s * 0.24f - bob); c.drawOval(r, p); r.set(x - s * 0.42f, y - s * 0.40f - bob, x + s * 0.30f, y - s * 0.24f - bob); c.drawOval(r, p);
        c.save(); c.rotate((float) Math.sin(t * (run ? 9 : 14)) * 28 - 30, x - s * 0.46f, y - s * 0.58f - bob); p.setColor(patch); p.setStrokeWidth(s * 0.17f); c.drawLine(x - s * 0.52f, y - s * 0.57f - bob, x - s * 0.78f, y - s * 0.66f - bob, p); p.setColor(coat); p.setStrokeWidth(s * 0.10f); c.drawLine(x - s * 0.46f, y - s * 0.58f - bob, x - s * 0.80f, y - s * 0.74f - bob, p); c.restore();      // tail
        c.restore();
        float hx = x + s * 0.50f, hy = y - s * 0.74f - bob - sit * 0.6f;
        p.setColor(coat); c.drawCircle(hx, hy, s * 0.22f, p); r.set(hx + s * 0.04f, hy - s * 0.04f, hx + s * 0.36f, hy + s * 0.14f); c.drawRoundRect(r, s * 0.08f, s * 0.08f, p);
        p.setColor(coat == 0xFFB8742E ? 0xFF94581F : 0xFFE2C48E); c.save(); c.rotate(run ? (float) Math.sin(t * 11) * 12 + 18 : 8, hx - s * 0.08f, hy - s * 0.14f); r.set(hx - s * 0.19f, hy - s * 0.16f, hx - s * 0.01f, hy + s * 0.26f); c.drawOval(r, p); c.restore();                             // ear
        p.setColor(0xFF15161A); c.drawCircle(hx + s * 0.34f, hy - s * 0.01f, s * 0.045f, p); c.drawCircle(hx + s * 0.09f, hy - s * 0.06f, s * 0.032f, p);
        if (!run) { p.setColor(0xFFFF7A8A); r.set(hx + s * 0.20f, hy + s * 0.12f, hx + s * 0.29f, hy + s * (0.22f + 0.03f * (float) Math.sin(t * 9))); c.drawRoundRect(r, s * 0.04f, s * 0.04f, p); }                                                                       // panting
        p.setColor(0xFFD32F2F); r.set(hx - s * 0.16f, hy + s * 0.14f, hx + s * 0.06f, hy + s * 0.2f); c.drawRoundRect(r, s * 0.03f, s * 0.03f, p);                                                                                                                         // collar
        if (festival() == F_CHRISTMAS) { p.setColor(0xFFD32F2F); tri(c, hx - s * 0.2f, hy - s * 0.16f, hx + s * 0.16f, hy - s * 0.18f, hx - s * 0.16f, hy - s * 0.5f); p.setColor(0xFFFFFFFF); c.drawCircle(hx - s * 0.16f, hy - s * 0.5f, s * 0.06f, p); r.set(hx - s * 0.24f, hy - s * 0.22f, hx + s * 0.2f, hy - s * 0.13f); c.drawRoundRect(r, s * 0.04f, s * 0.04f, p); }
        c.restore();
    }
    /** Text with a dark outline, readable on any background. */
    private void txt(Canvas c, String s0, float x, float y, int col) {
        p.setStyle(Paint.Style.STROKE); p.setStrokeJoin(Paint.Join.ROUND); p.setStrokeWidth(Math.max(3f, p.getTextSize() * 0.13f)); p.setColor(0xE6101216); c.drawText(s0, x, y, p);
        p.setStyle(Paint.Style.FILL); p.setColor(col); c.drawText(s0, x, y, p);
    }
    private int infoSlot = 2; private long infoSlotAt;
    /** Time, date, weather with high and low, and the next days. Every so often it jumps to another spot, away from Muse. */
    private void infoStrip(Canvas c, double t, float w, float h, float museX) {
        Calendar k = Calendar.getInstance(tz);
        int hh = k.get(Calendar.HOUR); if (hh == 0) hh = 12; int mi = k.get(Calendar.MINUTE);
        String[] dn = { "Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat" }, mn = { "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec" };
        String tm = hh + ":" + (mi < 10 ? "0" : "") + mi;
        p.setTextAlign(Paint.Align.LEFT); p.setFakeBoldText(true); p.setTextSize(h * 0.21f); float tw = p.measureText(tm);
        float total = tw + h * 0.10f + h * 0.66f;
        long now = System.currentTimeMillis(); int museSlot = museX < w * 0.36f ? 0 : museX > w * 0.64f ? 2 : 1;
        if (now - infoSlotAt > 45000 || (infoSlot == museSlot && now - infoSlotAt > 4000)) { int n = infoSlot; for (int i = 0; i < 6 && (n == infoSlot || n == museSlot); i++) n = rnd.nextInt(3); infoSlot = n; infoSlotAt = now; infoRow = rnd.nextInt(3); }
        float x = infoSlot == 0 ? w * 0.03f : infoSlot == 2 ? w * 0.97f - total : (w - total) / 2, y = h * (0.21f + 0.03f * infoRow);
        txt(c, tm, x, y, 0xFFFFFFFF);
        p.setTextSize(h * 0.05f); txt(c, k.get(Calendar.AM_PM) == Calendar.AM ? "AM" : "PM", x + tw + h * 0.012f, y - h * 0.105f, 0xFFFFFFFF);
        float cx = x + tw + h * 0.10f; p.setTextSize(h * 0.055f);
        txt(c, dn[k.get(Calendar.DAY_OF_WEEK) - 1] + ", " + mn[k.get(Calendar.MONTH)] + " " + k.get(Calendar.DAY_OF_MONTH) + (place.length() > 0 ? "  \u00B7  " + place : ""), cx, y - h * 0.11f, 0xFFFFFFFF);
        p.setFakeBoldText(false);
        if (fHi == null || fHi.length == 0) return;
        glyph(c, nowCode, cx + h * 0.03f, y - h * 0.068f, h * 0.05f); p.setFakeBoldText(true);
        txt(c, Math.round(nowTemp) + "\u00B0 " + label(nowCode) + "   H " + Math.round(fHi[0]) + "\u00B0  L " + Math.round(fLo[0]) + "\u00B0", cx + h * 0.075f, y - h * 0.046f, 0xFFFFFFFF);
        p.setTextSize(h * 0.045f); float dx = cx;
        for (int i = 1; i <= Math.min(3, fHi.length - 1); i++) { String d0 = dn[(k.get(Calendar.DAY_OF_WEEK) - 1 + i) % 7]; txt(c, d0, dx, y + h * 0.014f, 0xFFE3ECF5); float a0 = p.measureText(d0) + h * 0.035f; glyph(c, fCodes[i], dx + a0, y - h * 0.006f, h * 0.03f); String v = Math.round(fHi[i]) + "\u00B0/" + Math.round(fLo[i]) + "\u00B0"; p.setFakeBoldText(true); txt(c, v, dx + a0 + h * 0.03f, y + h * 0.014f, 0xFFFFFFFF); dx += a0 + h * 0.03f + p.measureText(v) + h * 0.035f; }
        p.setFakeBoldText(false);
    }
    private int infoRow;
    /** Preview a scene regardless of the weather (-1 = follow the weather). */
    void force(int s) { forced = s; }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }
    private float barL() { return getWidth() - dp(60); }
    private float barT() { return getHeight() * 0.16f; }
    private float barB() { return getHeight() * 0.84f; }
    private boolean volVisible() { return dragVol || System.currentTimeMillis() < volShownUntil; }

    private void sky(Canvas c, int sc, int top, int bottom) {
        int w = getWidth(), h = getHeight();
        if (bg == null || bgScene != sc || bgW != w || bgH != h) { bg = new LinearGradient(0, 0, 0, h, top, bottom, Shader.TileMode.CLAMP); bgScene = sc; bgW = w; bgH = h; }
        p.setShader(bg); c.drawRect(0, 0, w, h, p); p.setShader(null);
    }
    private void cloud(Canvas c, float x, float y, float s, int col) {
        p.setColor(col);
        c.drawCircle(x, y, 26 * s, p); c.drawCircle(x + 30 * s, y - 12 * s, 32 * s, p); c.drawCircle(x + 64 * s, y, 26 * s, p);
        r.set(x - 4 * s, y, x + 68 * s, y + 24 * s); c.drawRoundRect(r, 12 * s, 12 * s, p);
    }

    /** Muse: a fluffy cream character. (x, y) is where it stands; s is its height in pixels. */
    private void muse(Canvas c, float x, float y, float s, double t, int look) { muse(c, x, y, s, t, look, 0f, 0f); }
    private void muse(Canvas c, float x, float y, float s, double t, int look, float tilt, float squash) {
        float bw0 = s * 0.46f, g = (float) Math.sin(t * 7) * Math.min(1f, Math.abs(tilt) / 5f), lift = s * 0.11f;
        c.save(); c.rotate(tilt * 0.5f, x, y);
        for (int sg = -1; sg <= 1; sg += 2) {                                  // legs and feet, stepping
            float lx = facing != 0 ? x + sg * g * s * 0.13f : x + sg * bw0 * 0.42f, up = Math.max(0, sg * g) * s * 0.05f;
            p.setColor(0xFFE2D3BC); r.set(lx - s * 0.055f, y - lift - s * 0.05f, lx + s * 0.055f, y - up - s * 0.01f); c.drawRoundRect(r, s * 0.05f, s * 0.05f, p);
            p.setColor(0xFF8A5A3A); float toe = facing != 0 ? facing * s * 0.045f : sg * s * 0.01f; r.set(lx - s * 0.09f + toe, y - up - s * 0.045f, lx + s * 0.09f + toe, y - up + s * 0.012f); c.drawOval(r, p);
        }
        c.restore();
        c.save(); c.rotate(tilt, x, y); c.scale(1f + squash, 1f - squash, x, y); c.translate(0, -lift);
        float cy0 = y - s * 0.5f;
        for (int sg = -1; sg <= 1; sg += 2) { if (facing != 0 && sg == facing) continue; p.setColor(0xFFE9DCC7); c.drawCircle(x + sg * bw0 * 0.62f, cy0 - s * 0.46f, s * 0.09f, p); p.setColor(0xFFF7B6C2); c.drawCircle(x + sg * bw0 * 0.62f, cy0 - s * 0.46f, s * 0.045f, p); }      // ears
        museBody(c, x, y, s, t, look);
        for (int sg = -1; sg <= 1; sg += 2) {                                  // arms, swinging with the walk; the right one waves while Muse listens
            if (facing != 0 && sg == -1) continue;
            float sh = facing != 0 ? x + facing * bw0 * 0.12f : x + sg * bw0 * 0.93f, shy = cy0 + s * 0.10f, ang = facing != 0 ? -g * 42 : sg * (18 + g * sg * 28);
            if (sg == 1 && state == LIVE) ang = -120 + (float) Math.sin(t * 6) * 22;
            c.save(); c.rotate(ang, sh, shy); p.setColor(0xFFE9DCC7); r.set(sh - s * 0.05f, shy - s * 0.02f, sh + s * 0.05f, shy + s * 0.2f); c.drawRoundRect(r, s * 0.05f, s * 0.05f, p); p.setColor(0xFFF8E0CB); c.drawCircle(sh, shy + s * 0.2f, s * 0.055f, p); c.restore();
        }
        c.restore();
    }
    private void museBody(Canvas c, float x, float y, float s, double t, int look) {
        float bw = s * 0.46f, bh = s * 0.5f, cy = y - bh;
        p.setColor(0x33000000); r.set(x - bw * 0.9f, y - s * 0.04f, x + bw * 0.9f, y + s * 0.05f); c.drawOval(r, p);
        if (state == LIVE || state == CONNECTING) {            // call halo: blue while connecting, red when live
            float k = 0.5f + 0.5f * (float) Math.sin(t * (state == LIVE ? 7 : 5));
            p.setShader(new RadialGradient(x, cy, s * (0.78f + 0.08f * k), new int[] { state == LIVE ? 0xAAE0245E : 0xAA1877F2, 0 }, null, Shader.TileMode.CLAMP));
            c.drawCircle(x, cy, s * 0.9f, p); p.setShader(null);
        }
        p.setColor(0xFFE9DCC7);                               // fluff: a ring of soft bumps, then the body
        for (int i = 0; i < 26; i++) { double a = i * Math.PI * 2 / 26; c.drawCircle(x + (float) Math.cos(a) * bw * 0.97f, cy + (float) Math.sin(a) * bh * 0.97f, s * 0.05f, p); }
        p.setColor(0xFFF1E6D3); r.set(x - bw, cy - bh, x + bw, cy + bh); c.drawOval(r, p);
        float fx = x + facing * bw * 0.40f, fy = cy - bh * 0.3f, fw = bw * 0.68f * (facing != 0 ? 0.66f : 1f), fh = bh * 0.36f;
        if (facing != 0) { p.setColor(0xFFE9DCC7); c.drawCircle(fx - facing * bw * 0.98f, cy + bh * 0.5f, s * 0.085f, p); }      // tail
        p.setColor(0xFFF8E0CB); r.set(fx - fw, fy - fh, fx + fw, fy + fh); c.drawOval(r, p);
        boolean blink = act < 0.5f && (t % 4.2) > 4.05;
        float ex = fw * 0.5f, er = s * 0.03f * (1f + 0.4f * act);
        if (look == 1) {                                      // sunglasses
            p.setColor(0xFF15161A); r.set(fx - ex - er * 2.2f, fy - er * 1.6f, fx - ex + er * 2.2f, fy + er * 1.6f); c.drawRoundRect(r, er, er, p);
            r.set(fx + ex - er * 2.2f, fy - er * 1.6f, fx + ex + er * 2.2f, fy + er * 1.6f); c.drawRoundRect(r, er, er, p);
            p.setStrokeWidth(er * 0.6f); c.drawLine(fx - ex, fy - er, fx + ex, fy - er, p);
        } else {
            p.setColor(0xFF15161A);
            if (blink) { p.setStrokeWidth(er * 0.6f); c.drawLine(fx - ex - er, fy, fx - ex + er, fy, p); c.drawLine(fx + ex - er, fy, fx + ex + er, fy, p); }
            else { c.drawCircle(fx - ex, fy, er, p); c.drawCircle(fx + ex, fy, er, p); p.setColor(0xFFFFFFFF); c.drawCircle(fx - ex + er * 0.3f, fy - er * 0.35f, er * 0.3f, p); c.drawCircle(fx + ex + er * 0.3f, fy - er * 0.35f, er * 0.3f, p); }
        }
        p.setColor(0x66F29A9A); c.drawCircle(fx - fw * 0.72f, fy + fh * 0.45f, s * 0.035f, p); c.drawCircle(fx + fw * 0.72f, fy + fh * 0.45f, s * 0.035f, p);
        p.setColor(0xFF15161A); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(s * 0.012f); p.setStrokeCap(Paint.Cap.ROUND);
        float mo = talking ? s * 0.02f * (0.5f + 0.5f * (float) Math.sin(t * 18)) : 0;      // mouth moves while Muse talks
        r.set(fx - s * 0.04f, fy + fh * 0.2f - mo, fx + s * 0.04f, fy + fh * 0.62f + mo); c.drawArc(r, 20, 140, false, p);
        p.setStyle(Paint.Style.FILL);
        if (act > 0.6f && state == LIVE && !talking) {          // listening: sound waves on both sides
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(s * 0.018f); p.setStrokeCap(Paint.Cap.ROUND);
            for (int i = 0; i < 3; i++) {
                float k = (float) ((t * 1.2 + i / 3.0) % 1.0), rr = bw * (1.15f + 0.5f * k);
                p.setColor(0xFFFFFFFF); p.setAlpha((int) (200 * (1 - k)));
                r.set(x - rr, cy - rr, x + rr, cy + rr); c.drawArc(r, -28, 56, false, p); c.drawArc(r, 152, 56, false, p);
            }
            p.setAlpha(255); p.setStyle(Paint.Style.FILL);
        }
        if (look != 2) festHat(c, festival(), x, cy - bh * 0.93f, bw, fy, t);
        if (look == 2) {                                      // snow: beanie and scarf
            p.setColor(0xFFC73B3B); r.set(x - bw * 0.72f, cy - bh * 1.02f, x + bw * 0.72f, cy - bh * 0.5f); c.drawArc(r, 180, 180, true, p);
            p.setColor(0xFFFFFFFF); c.drawCircle(x, cy - bh * 1.04f, s * 0.045f, p);
            r.set(x - bw * 0.74f, cy - bh * 0.8f, x + bw * 0.74f, cy - bh * 0.68f); c.drawRoundRect(r, s * 0.03f, s * 0.03f, p);
            p.setColor(0xFF2F7DD1); r.set(x - bw * 0.86f, cy + bh * 0.08f, x + bw * 0.86f, cy + bh * 0.26f); c.drawRoundRect(r, s * 0.05f, s * 0.05f, p);
            float sw = (float) Math.sin(t * 3) * s * 0.02f;
            r.set(x + bw * 0.3f + sw, cy + bh * 0.2f, x + bw * 0.5f + sw, cy + bh * 0.62f); c.drawRoundRect(r, s * 0.03f, s * 0.03f, p);
        }
        if (look == 3) {                                      // rain: umbrella
            float ux = x + bw * 0.55f, top = cy - bh * 1.75f;
            p.setColor(0xFF6B4A2E); p.setStrokeWidth(s * 0.02f); c.drawLine(ux, cy + bh * 0.2f, ux, top + s * 0.2f, p);
            p.setColor(0xFFF2B632); r.set(ux - s * 0.62f, top, ux + s * 0.62f, top + s * 0.62f); c.drawArc(r, 180, 180, true, p);
            p.setColor(0xFFD9981C); r.set(ux - s * 0.21f, top, ux + s * 0.21f, top + s * 0.62f); c.drawArc(r, 180, 180, true, p);
        }
    }

    private void clockDigital(Canvas c, float x, float y, float size, int col, Paint.Align al) {
        Calendar k = Calendar.getInstance(tz);
        int hh = k.get(Calendar.HOUR); if (hh == 0) hh = 12;
        String s = hh + ":" + (k.get(Calendar.MINUTE) < 10 ? "0" : "") + k.get(Calendar.MINUTE);
        p.setTextAlign(al); p.setColor(col); p.setTextSize(size); p.setFakeBoldText(true); c.drawText(s, x, y, p); p.setFakeBoldText(false);
    }
    private void wallClock(Canvas c, float x, float y, float rad) {
        Calendar k = Calendar.getInstance(tz);
        p.setColor(0xFF3A2A22); c.drawCircle(x, y, rad * 1.1f, p); p.setColor(0xFFF3E9D6); c.drawCircle(x, y, rad, p);
        p.setColor(0xFF3A2A22);
        for (int i = 0; i < 12; i++) { double a = i * Math.PI / 6; c.drawCircle(x + (float) Math.sin(a) * rad * 0.84f, y - (float) Math.cos(a) * rad * 0.84f, rad * (i % 3 == 0 ? 0.05f : 0.025f), p); }
        double m = k.get(Calendar.MINUTE) + k.get(Calendar.SECOND) / 60.0, h = (k.get(Calendar.HOUR) + m / 60.0);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(rad * 0.09f); c.drawLine(x, y, x + (float) Math.sin(h * Math.PI / 6) * rad * 0.5f, y - (float) Math.cos(h * Math.PI / 6) * rad * 0.5f, p);
        p.setStrokeWidth(rad * 0.06f); c.drawLine(x, y, x + (float) Math.sin(m * Math.PI / 30) * rad * 0.74f, y - (float) Math.cos(m * Math.PI / 30) * rad * 0.74f, p);
        p.setColor(0xFFC73B3B); p.setStrokeWidth(rad * 0.025f); double sec = k.get(Calendar.SECOND);
        c.drawLine(x, y, x + (float) Math.sin(sec * Math.PI / 30) * rad * 0.8f, y - (float) Math.cos(sec * Math.PI / 30) * rad * 0.8f, p);
        clockDigital(c, x, y + rad * 1.75f, rad * 0.5f, 0xCCF3E9D6, Paint.Align.CENTER);
    }
    private void fall(Canvas c, double t, boolean snow, float x0, float y0, float x1, float y1, int n) {
        for (int i = 0; i < n; i++) {
            float sp = snow ? 0.07f * ps[i] : 0.9f * ps[i];
            float fy = (py[i] + (float) (t * sp)) % 1f, fx = px[i] + (snow ? 0.02f * (float) Math.sin(t * ps[i] + i) : -0.06f * fy);
            fx = ((fx % 1f) + 1f) % 1f;
            float X = x0 + fx * (x1 - x0), Y = y0 + fy * (y1 - y0);
            if (snow) { p.setColor(0xEEFFFFFF); c.drawCircle(X, Y, (1.5f + 2.2f * ps[i]) * (y1 - y0) / 480f, p); }
            else { p.setColor(0x99CFE3F5); p.setStrokeWidth(2f); c.drawLine(X, Y, X - 6, Y + 18 * (y1 - y0) / 480f, p); }
        }
    }

    /** 3D mode: this view only draws the status line and the volume bar over the 3D world. */
    private boolean hud3d;
    void setHud(boolean on) { hud3d = on; setBackgroundColor(0); invalidate(); }
    boolean envDay() { return forced < 0 ? wDay : forced != NIGHT; } boolean envRain() { return forced < 0 ? wRain : forced == RAIN; } boolean envSnow() { return forced < 0 ? wSnow : forced == SNOW; } boolean envClear() { return forced < 0 ? wClear : forced == SUN; }
    int envState() { return state; } boolean envTalking() { return talking; } boolean envBlank() { return blank; } int takeGo() { int g = goAct; goAct = -1; return g; }
    private volatile String hudLabel = "";
    void setHudLabel(String t) { hudLabel = t; postInvalidate(); }
    private volatile String placeLabel = "";
    /** The name of the monument the camera is looking at, shown on a road sign low on the screen (empty = none). */
    void setPlaceLabel(String t) { placeLabel = t; postInvalidate(); }
    private void hud(Canvas c, float w, float h) {
        if (hud3d && hudLabel.length() > 0) { p.setTextAlign(Paint.Align.CENTER); p.setTextSize(h * 0.075f); p.setFakeBoldText(true); txt(c, hudLabel, w / 2, h * 0.13f, 0xFFFFFFFF); p.setFakeBoldText(false); }
        if (hud3d && placeLabel.length() > 0 && hudLabel.length() == 0) {   // a green road sign on two posts
            p.setStyle(Paint.Style.FILL); p.setTextAlign(Paint.Align.CENTER); p.setTextSize(h * 0.062f); p.setFakeBoldText(true);
            float tw = p.measureText(placeLabel), bw = tw / 2 + h * 0.05f, cy = h * 0.80f, bh = h * 0.062f, rad = h * 0.018f;
            p.setColor(0xFF8E959C); c.drawRect(w / 2 - bw * 0.62f - h * 0.008f, cy, w / 2 - bw * 0.62f + h * 0.008f, h, p); c.drawRect(w / 2 + bw * 0.62f - h * 0.008f, cy, w / 2 + bw * 0.62f + h * 0.008f, h, p);
            p.setColor(0x55000000); r.set(w / 2 - bw + 3, cy - bh + 4, w / 2 + bw + 3, cy + bh + 4); c.drawRoundRect(r, rad, rad, p);
            p.setColor(0xFF0B6B43); r.set(w / 2 - bw, cy - bh, w / 2 + bw, cy + bh); c.drawRoundRect(r, rad, rad, p);
            float in = h * 0.011f; p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(h * 0.006f); p.setColor(0xFFFFFFFF); r.set(w / 2 - bw + in, cy - bh + in, w / 2 + bw - in, cy + bh - in); c.drawRoundRect(r, rad * 0.6f, rad * 0.6f, p);
            p.setStyle(Paint.Style.FILL); c.drawText(placeLabel, w / 2, cy + h * 0.022f, p); p.setFakeBoldText(false); }
        // status line: only when there is something to say
        String line = state == IDLE && (text.startsWith("Tap") || text.startsWith("Say")) ? "" : text;
        if (line.length() > 0) {
            p.setTextAlign(Paint.Align.CENTER); p.setTextSize(dp(16)); p.setFakeBoldText(true);
            float tw = p.measureText(line), ty = h - dp(16);
            p.setColor(0x99000000); r.set(w / 2 - tw / 2 - dp(14), ty - dp(20), w / 2 + tw / 2 + dp(14), ty + dp(8)); c.drawRoundRect(r, dp(14), dp(14), p);
            p.setColor(0xFFFFFFFF); c.drawText(line, w / 2, ty, p); p.setFakeBoldText(false);
            if (sub.length() > 0 && state == IDLE) { p.setTextSize(dp(11)); p.setColor(0xCCFFFFFF); c.drawText(sub, w / 2, ty - dp(26), p); }
        }
        if (state == OFF) { p.setColor(0x88000000); c.drawRect(0, 0, w, h, p); p.setColor(0xFFFFFFFF); p.setTextAlign(Paint.Align.CENTER); p.setTextSize(dp(16)); c.drawText(text, w / 2, h - dp(16), p); }
        if (volVisible()) {                                   // volume: only while Muse is talking (or being dragged)
            float l = barL(), tp = barT(), b = barB(), bw = dp(40);
            p.setColor(0x55000000); r.set(l, tp, l + bw, b); c.drawRoundRect(r, bw / 2, bw / 2, p);
            c.save(); path.reset(); path.addRoundRect(r, bw / 2, bw / 2, Path.Direction.CW); c.clipPath(path);
            p.setColor(0xCCFFFFFF); c.drawRect(l, b - (b - tp) * volume / 100f, l + bw, b, p); c.restore();
        }
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (blank) { c.drawColor(0xFF000000); postInvalidateDelayed(500); return; }
        if (hud3d) { hud(c, getWidth(), getHeight()); postInvalidateDelayed(volVisible() ? 33 : 200); return; }
        double t = (System.currentTimeMillis() - t0) / 1000.0;
        boolean day = forced < 0 ? wDay : forced != NIGHT, rain = forced < 0 ? wRain : forced == RAIN, snow = forced < 0 ? wSnow : forced == SNOW, clear = forced < 0 ? wClear : forced == SUN;
        act += ((state == LIVE || state == CONNECTING ? 1f : 0f) - act) * 0.14f;
        float ground = h * 0.80f, ms = h * 0.44f;
        long nowMs = System.currentTimeMillis(); float dt = lastFrame == 0 ? 0.03f : Math.min(0.2f, (nowMs - lastFrame) / 1000f); lastFrame = nowMs;
        if (!worldInit) { worldInit = true; dogX[0] = 2.25f * w; dogX[1] = 2.78f * w; mxW = 2.5f * w; tgt = mxW; actv = A_READ; arrived = true; actUntil = nowMs + 20000; camX = 2f * w; }
        if (goAct >= 0) { startAct(goAct, w); goAct = -1; }
        if (!arrived) {
            if (act < 0.3f) { float stepPx = w * 0.19f * dt; if (Math.abs(tgt - mxW) <= stepPx) { mxW = tgt; arrived = true; actUntil = nowMs + (actv == A_STROLL ? 2000 : actv == A_SLEEP ? 60000 : 8000 + rnd.nextInt(8000)); } else mxW += Math.signum(tgt - mxW) * stepPx; }
        } else if (nowMs > actUntil && act < 0.1f) pickAct(w, day, rain, snow);
        float camT = Math.max(-2f * w, Math.min(4f * w, mxW - w / 2));
        if (tourAt != 0) { camT = -w; day = true; rain = false; snow = false; clear = true; } camX += (camT - camX) * Math.min(1f, dt * 2.5f);
        boolean museOut = mxW < 2f * w;
        // Burn-in care: the whole scene drifts slowly, so no edge rests on the same pixels.
        c.save();
        c.translate((float) Math.sin(t / 47.0) * w * 0.02f, (float) Math.cos(t / 61.0) * h * 0.02f);
        c.scale(1.06f, 1.06f, w / 2, h / 2);
        if (!day) sky(c, 10, 0xFF0B1026, 0xFF1F2747); else if (rain) sky(c, 11, 0xFF4E5B6B, 0xFF8793A0); else if (snow) sky(c, 12, 0xFFAFC3D6, 0xFFE9F0F6); else if (clear) sky(c, 13, 0xFF3F9BEA, 0xFFBFE4FF); else sky(c, 14, 0xFF7E97AE, 0xFFC9D6E0);
        if (camX < 2f * w) {
            if (!day) { for (int i = 0; i < 40; i++) { p.setColor(0xFFFFFFFF); p.setAlpha(110 + (int) (130 * Math.abs(Math.sin(t * ps[i] + i)))); c.drawCircle(px[i] * w, py[i] * ground * 0.8f, 1.8f, p); } p.setAlpha(255); p.setColor(0xFFF4EFC9); c.drawCircle(w * 0.2f, h * 0.18f, h * 0.06f, p); }
            else if (clear) { float sx = w * 0.82f, sy = h * 0.2f; p.setShader(new RadialGradient(sx, sy, h * 0.5f, new int[] { 0x88FFF3B0, 0 }, null, Shader.TileMode.CLAMP)); c.drawCircle(sx, sy, h * 0.5f, p); p.setShader(null);
                p.setColor(0xFFFFE17A); p.setStrokeWidth(h * 0.012f); p.setStrokeCap(Paint.Cap.ROUND); for (int i = 0; i < 12; i++) { double a = i * Math.PI / 6 + t * 0.25; c.drawLine(sx + (float) Math.cos(a) * h * 0.11f, sy + (float) Math.sin(a) * h * 0.11f, sx + (float) Math.cos(a) * h * 0.15f, sy + (float) Math.sin(a) * h * 0.15f, p); } p.setColor(0xFFFFD84A); c.drawCircle(sx, sy, h * 0.085f, p); }
            int cc = !day ? 0xFF2A3350 : rain ? 0xFF6E7A88 : snow ? 0xFFF4F7FA : 0xFFFFFFFF;
            for (int i = 0; i < (clear ? 3 : 6); i++) { float cx = (((px[i] + (float) (t * 0.006 * ps[i])) % 1.3f) - 0.15f) * w; cloud(c, cx, h * (0.10f + 0.07f * i % 0.3f), 0.9f + ps[i] * 0.5f, cc); }
            int fl = festival(); int total42 = Landmarks.US + Landmarks.NEPAL; boolean tour = tourAt != 0 && nowMs - tourAt < total42 * 10000L; if (!tour) tourAt = 0;
            if (tour) {                                                                                      // one landmark at a time, 10 seconds each: the US ones, then Nepal's
                float e = (nowMs - tourAt) / 1000f; int idx = (int) (e / 10f); boolean nepal = idx >= Landmarks.US; int li = nepal ? idx - Landmarks.US : idx; float ph = e - idx * 10f;
                float slide = ph < 0.6f ? (1f - ph / 0.6f) * w : ph > 9.4f ? -((ph - 9.4f) / 0.6f) * w : 0;
                landmarks.draw(c, nepal, li, w / 2 + slide, ground - h * 0.005f, h / 100f * 1.4f, true, t);
                tourName = (idx + 1) + " / " + total42 + "   " + (nepal ? Landmarks.NEPAL_NAMES : Landmarks.US_NAMES)[li];
            } else if (fl != F_NONE) {                                           // landmarks slide past: 21 from the US or 21 from Nepal
                boolean nepal = fl == F_HOLI || fl == F_NEPALI_NEW_YEAR || fl == F_TEEJ || fl == F_DASHAIN || fl == F_TIHAR || fl == F_MAGHE;
                int n = nepal ? Landmarks.NEPAL : Landmarks.US; float u = h / 100f, gap = 58f * u, total = n * gap, off = (camX * 0.5f + (float) (t * 5.0) * u) % total; if (off < 0) off += total;
                for (int i = 0; i < n; i++) { float lx = i * gap - off; if (lx < -gap) lx += total; if (lx > w + gap) continue; landmarks.draw(c, nepal, i, lx, ground - h * 0.01f, u * 0.85f, day, t); }
            }
        }
        c.save(); c.translate(-camX, 0);
        if (camX < -w) lakeBack(c, -2f * w, w, h, ground, t, snow, rain);
        if (camX < 0 && camX > -2f * w) { p.setColor(snow ? 0xFFF6FAFD : rain ? 0xFF3E5A46 : 0xFF58A257); c.drawRect(-w, ground, 0, h * 1.1f, p); }
        if (camX < w && camX > -w) parkBack(c, 0, w, h, ground, t, day, rain, snow, clear);
        if (camX < 2f * w) { p.setColor(0xFF3B3F45); c.drawRect(-3f * w, ground + h * 0.115f, 2f * w, h * 1.1f, p); p.setColor(0xFFF2E9B8); for (int i = -24; i < 16; i++) c.drawRect(i * w * 0.13f, ground + h * 0.15f, i * w * 0.13f + w * 0.06f, ground + h * 0.158f, p); }
        if (camX < 2f * w && camX > 0) streetBack(c, w, w, h, ground, t, day, rain, snow);
        for (int z = 0; z < 3; z++) if (camX + w > (2 + z) * w && camX < (3 + z) * w) roomBack(c, z, (2 + z) * w, w, h, ground, t, day, rain, snow);
        c.restore();
        festTreeDx = 2f * w - camX; festBack(c, t, w, h, ground);
        c.save(); c.translate(-camX, 0);
        if (camX < -w) lakeFront(c, -2f * w, w, h, ground, t, snow);
        if (camX < 0 && camX > -2f * w && tourAt == 0) playFront(c, -w, w, h, ground, t, snow);
        if (camX < w && camX > -w) parkFront(c, 0, w, h, ground, t, day, snow, clear);
        if (camX < 2f * w && camX > 0) streetFront(c, w, w, h, ground, t, day);
        for (int z = 0; z < 3; z++) if (camX + w > (2 + z) * w && camX < (3 + z) * w) roomFront(c, z, (2 + z) * w, w, h, ground, t, day);
        int look = !museOut ? 0 : snow ? 2 : rain ? 3 : (clear && day) ? 1 : 0;
        float step = (float) Math.sin(t * 7);
        if (act >= 0.5f) { /* drawn below, in front of everything */ }
        else if (!arrived) { facing = tgt > mxW ? 1 : -1; muse(c, mxW, ground + h * 0.07f - Math.abs(step) * h * 0.012f, ms, t, look, step * 5f, 0f); facing = 0; }
        else switch (actv) {
            case A_READ: {
                float ax = 2.5f * w, aw = h * 0.34f, bob = (float) Math.sin(t * 1.4) * h * 0.006f;
                muse(c, ax, ground - h * 0.12f + bob, h * 0.40f, t, 0, (float) Math.sin(t * 0.8) * 2.5f, 0f);
                p.setColor(0xFF7A3E45); r.set(ax - aw * 1.12f, ground - h * 0.30f, ax - aw * 0.76f, ground); c.drawRoundRect(r, h * 0.05f, h * 0.05f, p); r.set(ax + aw * 0.76f, ground - h * 0.30f, ax + aw * 1.12f, ground); c.drawRoundRect(r, h * 0.05f, h * 0.05f, p);
                float by = ground - h * 0.20f + bob; p.setColor(0xFF2F5D8A); r.set(ax - h * 0.11f, by, ax + h * 0.11f, by + h * 0.085f); c.drawRoundRect(r, 6, 6, p);
                p.setColor(0xFFF6F0E2); r.set(ax - h * 0.098f, by + 4, ax - 2, by + h * 0.075f); c.drawRect(r, p); r.set(ax + 2, by + 4, ax + h * 0.098f, by + h * 0.075f); c.drawRect(r, p);
                if (Math.abs(Math.sin(t * 0.35)) > 0.93) { p.setColor(0xFFE2D9C4); r.set(ax - 2, by + 2, ax + h * 0.05f, by + h * 0.075f); c.drawRect(r, p); }
                break; }
            case A_DANCE: {
                float beat = (float) Math.sin(t * 5.2), x = mxW + (float) Math.sin(t * 1.3) * w * 0.05f;
                muse(c, x, ground + h * 0.07f - Math.abs(beat) * h * 0.045f, ms, t, look, beat * 9f, (1f - Math.abs(beat)) * 0.06f);
                p.setColor(0xFFFFE9B0); p.setTextAlign(Paint.Align.CENTER); p.setTextSize(h * 0.07f);
                for (int i = 0; i < 3; i++) { float k = (float) ((t * 0.35 + i / 3.0) % 1.0); p.setAlpha((int) (220 * (1 - k))); c.drawText(i % 2 == 0 ? "\u266A" : "\u266B", x + (i - 1) * h * 0.22f + (float) Math.sin(t * 2 + i) * 8, ground - h * (0.30f + 0.35f * k), p); } p.setAlpha(255);
                break; }
            case A_COOK: {
                muse(c, mxW, ground + h * 0.07f, ms, t, 0, (float) Math.sin(t * 3) * 3f, 0f);
                float px0 = 3.56f * w, py0 = ground - h * 0.30f; p.setColor(0xFFC9A26B); p.setStrokeWidth(h * 0.014f); p.setStrokeCap(Paint.Cap.ROUND);
                c.drawLine(mxW + ms * 0.3f, ground - h * 0.22f, px0 + (float) Math.cos(t * 4) * h * 0.03f, py0 + (float) Math.sin(t * 4) * h * 0.01f, p);
                for (int i = 0; i < 5; i++) { float k = (float) ((t * 0.5 + i / 5.0) % 1.0); p.setColor(0xFFFFFFFF); p.setAlpha((int) (120 * (1 - k))); c.drawCircle(px0 + (float) Math.sin(t * 2 + i * 2) * h * 0.03f, py0 - h * 0.04f - k * h * 0.22f, h * (0.015f + 0.03f * k), p); } p.setAlpha(255);
                break; }
            case A_SLEEP: {
                float bx = 4.6f * w; float br = (float) Math.sin(t * 1.1) * h * 0.006f;
                muse(c, bx - h * 0.28f, ground - h * 0.10f + br, h * 0.30f, 4.1, 0, -14f, 0f);
                p.setColor(0xFF6C7BD9); r.set(bx - h * 0.22f, ground - h * 0.26f + br, bx + h * 0.40f, ground - h * 0.06f); c.drawRoundRect(r, h * 0.05f, h * 0.05f, p);
                p.setColor(0xFFFFFFFF); p.setTextAlign(Paint.Align.CENTER);
                for (int i = 0; i < 3; i++) { float k = (float) ((t * 0.3 + i / 3.0) % 1.0); p.setAlpha((int) (230 * (1 - k))); p.setTextSize(h * (0.04f + 0.04f * k)); c.drawText("z", bx - h * 0.20f + k * h * 0.14f, ground - h * 0.42f - k * h * 0.2f, p); } p.setAlpha(255);
                break; }
            case A_SHELF: {
                muse(c, mxW, ground + h * 0.07f - (float) Math.abs(Math.sin(t * 2)) * h * 0.02f, ms, t, 0, (float) Math.sin(t * 1.5) * 4f, 0f);
                float k = (float) Math.abs(Math.sin(t * 1.2)); p.setColor(HOLI[(int) (t * 0.38) % 6]); c.save(); c.rotate((float) Math.sin(t * 2) * 20, mxW - ms * 0.5f, ground - h * 0.35f - k * h * 0.1f); r.set(mxW - ms * 0.6f, ground - h * 0.39f - k * h * 0.1f, mxW - ms * 0.4f, ground - h * 0.31f - k * h * 0.1f); c.drawRect(r, p); c.restore();
                break; }
            case A_SWING: {
                float px0 = -0.5f * w, top = ground - h * 0.52f, ang = (float) Math.sin(t * 2.2) * 26f;
                c.save(); c.rotate(ang, px0, top); muse(c, px0, top + h * 0.50f, h * 0.34f, t, look, 0f, 0f); c.restore();
                break; }
            case A_FISH: {
                muse(c, mxW, ground + h * 0.02f + (float) Math.sin(t * 1.2) * h * 0.004f, h * 0.36f, t, look, (float) Math.sin(t * 0.6) * 3f, 0f);
                float tipX = mxW - h * 0.42f, tipY = ground - h * 0.40f + (float) Math.sin(t * 1.7) * h * 0.01f, bobY = ground + h * 0.075f + (float) Math.sin(t * 3) * h * 0.008f;
                p.setColor(0xFF6B4A2E); p.setStrokeWidth(h * 0.012f); p.setStrokeCap(Paint.Cap.ROUND); c.drawLine(mxW - h * 0.12f, ground - h * 0.14f, tipX, tipY, p);
                p.setColor(0xCCFFFFFF); p.setStrokeWidth(1.5f); c.drawLine(tipX, tipY, tipX - h * 0.05f, bobY, p); p.setColor(0xFFE2574C); c.drawCircle(tipX - h * 0.05f, bobY, h * 0.012f, p);
                double jp = (t * 0.16) % 1.0; if (jp < 0.18) { float k = (float) (jp / 0.18), jx = mxW - h * (0.9f - 0.3f * k), jy = ground + h * 0.08f - (float) Math.sin(k * Math.PI) * h * 0.2f; c.save(); c.rotate(-60 + 120 * k, jx, jy); p.setColor(0xFFFF9F43); r.set(jx - h * 0.03f, jy - h * 0.014f, jx + h * 0.03f, jy + h * 0.014f); c.drawOval(r, p); tri(c, jx - h * 0.03f, jy, jx - h * 0.05f, jy - h * 0.016f, jx - h * 0.05f, jy + h * 0.016f); c.restore(); }
                break; }
            case A_BENCH: muse(c, mxW, ground - h * 0.02f + (float) Math.sin(t * 1.3) * h * 0.005f, h * 0.38f, t, look, (float) Math.sin(t * 0.7) * 3f, 0f); break;
            case A_STREET: muse(c, mxW, ground + h * 0.07f - (float) Math.abs(Math.sin(t * 2.4)) * h * 0.02f, ms, t, look, (float) Math.sin(t * 4) * 8f, 0f); break;
            default: { float hop = (float) Math.abs(Math.sin(t * 2.6)) * h * 0.035f; muse(c, mxW, ground + h * 0.07f - hop, ms, t, look, step * 4f, 0f); }
        }
        for (int i = 0; i < 2; i++) {                                                                  // two dogs who tag along, dash ahead, and sit when Muse stops
            float want = mxW + (i == 0 ? -1 : 1) * w * (0.22f + 0.10f * (float) Math.sin(t * 0.11 + i * 2)), d = want - dogX[i];
            // hysteresis: set off only when well behind, stop only when close, and never turn round while sitting
            if (!dogRun[i] && Math.abs(d) > w * 0.10f) dogRun[i] = true; else if (dogRun[i] && Math.abs(d) < w * 0.015f) dogRun[i] = false;
            boolean run = dogRun[i];
            if (run) { if (Math.abs(d) > w * 0.03f) dogDir[i] = d > 0 ? 1 : -1; dogX[i] += Math.signum(d) * Math.min(Math.abs(d), w * (Math.abs(d) > w * 0.5f ? 0.42f : 0.24f) * dt); }
            dog(c, dogX[i], ground + h * (0.085f + 0.02f * i), h * (i == 0 ? 0.19f : 0.175f), t + i * 1.7, i == 0 ? 0xFFB8742E : 0xFFF0DDB5, i == 0 ? 0xFFD39A55 : 0xFFFAF0DA, dogDir[i], run);
        }
        if (camX < 2f * w) for (int i = 0; i < 2; i++) { float span = 4.6f * w, cx = (float) (((t * (0.07 + 0.03 * i) + i * 0.5) % 1.0) * span) - 2.3f * w; if (i == 1) cx = -cx; if (cx < 2f * w - h * 0.2f) car(c, cx, h * 0.985f, h * 0.11f, i == 0 ? 0xFFE2574C : 0xFF4C8BE2, t, !day); }
        c.restore();
        if (rain || snow) { c.save(); c.clipRect(-w, -h, 2f * w - camX, 2 * h); fall(c, t, snow, 0, 0, w, h, snow ? 80 : 90); c.restore(); }
        if (!day && camX < 2f * w) { c.save(); c.clipRect(-w, -h, 2f * w - camX, 2 * h); p.setColor(0x55060A1C); c.drawRect(-w, -h, 2 * w, 2 * h, p); c.restore(); }
        festFriends(c, t, w, h, ground);
        if (tourAt != 0) { p.setTextAlign(Paint.Align.CENTER); p.setTextSize(h * 0.075f); p.setFakeBoldText(true); txt(c, tourName, w / 2, h * 0.14f, 0xFFFFFFFF); p.setFakeBoldText(false); }
        if (act > 0.02f) { p.setColor(0xFF000000); p.setAlpha((int) (105 * act)); c.drawRect(-w, -h, 2 * w, 2 * h, p); p.setAlpha(255); }
        if (act >= 0.5f) { float k = (act - 0.5f) * 2f; muse(c, mxW - camX, ground + h * (0.07f + 0.09f * k), ms * (1f + 0.3f * k), t, look == 1 ? 0 : look); }
        c.restore();
        hud(c, w, h);
        postInvalidateDelayed(state == IDLE && !volVisible() ? 50 : 33);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            if (volVisible() && x > barL() - dp(24)) dragVol = true;
            else {
                long now = System.currentTimeMillis();
                if (now - lastTap > 700) { lastTap = now; if (listener != null) listener.onCircleTap(); }   // touch anywhere wakes Muse
                return true;
            }
        }
        if (dragVol && (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE)) {
            int v = Math.max(0, Math.min(100, Math.round(100f * (barB() - y) / (barB() - barT()))));
            volShownUntil = System.currentTimeMillis() + 2500;
            if (v != volume) { volume = v; if (listener != null) listener.onVolume(v); }
        }
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) dragVol = false;
        return true;
    }
}
