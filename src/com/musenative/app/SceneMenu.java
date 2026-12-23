package com.musenative.app;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A small on-screen menu to change the scene by hand: weather, festival, place, slide shows. */
final class SceneMenu extends FrameLayout {
    interface Pick { void pick(int row, int index); }
    static final String[] ROWS = { "Sky", "Festival", "Go to", "Show" };
    static final String[][] ITEMS = {
        { "Auto", "Sunny", "Cloudy", "Rain", "Snow", "Night" },
        { "Auto", "Christmas", "New Year", "Valentine", "St Patrick", "Holi", "Easter", "Nepali New Year", "July 4", "Teej", "Dashain", "Halloween", "Tihar", "Thanksgiving", "Maghe", "Buddha Jayanti" },
        { "Park", "Bench", "Street", "Swing", "Pond", "Dance", "Living room", "Kitchen", "Bedroom", "Bookshelf" },
        { "Off", "Places", "Landmarks", "2D view", "3D view" },
    };
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final TextView button; private final LinearLayout panel; private final View shade;
    private final TextView[][] chips = new TextView[ROWS.length][]; private final int[] sel = { 0, 0, -1, 0 };
    private final Pick pick; private final float d; private int spot;
    private final Runnable hide = new Runnable() { public void run() { show(false); } };
    private final Runnable drift = new Runnable() { public void run() {                 // the button moves so it cannot burn into the screen
        spot = (spot + 1) % 6; LayoutParams lp = (LayoutParams) button.getLayoutParams(); lp.leftMargin = px(10 + spot * 22); lp.topMargin = px(8 + (spot % 2) * 10); button.setLayoutParams(lp); ui.postDelayed(this, 60000); } };

    SceneMenu(Context c, Pick p) {
        super(c); pick = p; d = getResources().getDisplayMetrics().density;
        shade = new View(c); shade.setBackgroundColor(0x33000000); shade.setVisibility(GONE); shade.setOnClickListener(new OnClickListener() { public void onClick(View v) { show(false); } });
        addView(shade, new LayoutParams(-1, -1));
        panel = new LinearLayout(c); panel.setOrientation(LinearLayout.VERTICAL); panel.setPadding(px(10), px(6), px(10), px(8)); panel.setBackground(round(0xD9181C26, 16)); panel.setVisibility(GONE); panel.setClickable(true);
        for (int r = 0; r < ROWS.length; r++) {
            LinearLayout line = new LinearLayout(c); line.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = new TextView(c); name.setText(ROWS[r]); name.setTextColor(0xFFB8C2D6); name.setTextSize(13); name.setTypeface(Typeface.DEFAULT_BOLD); line.addView(name, new LinearLayout.LayoutParams(px(66), -2));
            HorizontalScrollView sc = new HorizontalScrollView(c); sc.setHorizontalScrollBarEnabled(false); LinearLayout row = new LinearLayout(c); sc.addView(row);
            sc.setOnScrollChangeListener(new OnScrollChangeListener() { public void onScrollChange(View v, int a, int b, int e, int f) { keep(); } });
            chips[r] = new TextView[ITEMS[r].length];
            for (int i = 0; i < ITEMS[r].length; i++) {
                final int rr = r, ii = i; TextView t = new TextView(c); t.setText(ITEMS[r][i]); t.setTextSize(15); t.setPadding(px(14), px(8), px(14), px(8)); t.setGravity(Gravity.CENTER);
                t.setOnClickListener(new OnClickListener() { public void onClick(View v) { if (rr == 3 && ii >= 3) { } else sel[rr] = ii; if (rr == 2) sel[3] = 0; paint(); keep(); pick.pick(rr, ii); } });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2); lp.rightMargin = px(6); row.addView(t, lp); chips[r][i] = t;
            }
            LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(-1, -2); ll.topMargin = px(4); line.addView(sc, new LinearLayout.LayoutParams(0, -2, 1)); panel.addView(line, ll);
        }
        LayoutParams pl = new LayoutParams(-1, -2, Gravity.TOP); pl.setMargins(px(10), px(8), px(10), 0); addView(panel, pl);
        button = new TextView(c); button.setText("\u2630"); button.setTextSize(20); button.setTextColor(0xFFFFFFFF); button.setGravity(Gravity.CENTER); button.setBackground(round(0x66000000, 22)); button.setAlpha(0.45f);
        button.setOnClickListener(new OnClickListener() { public void onClick(View v) { show(true); } });
        LayoutParams bl = new LayoutParams(px(44), px(44), Gravity.TOP | Gravity.LEFT); bl.leftMargin = px(10); bl.topMargin = px(8); addView(button, bl);
        paint(); ui.postDelayed(drift, 60000);
    }
    boolean open() { return panel.getVisibility() == VISIBLE; }
    void setButtonVisible(boolean on) { if (!open()) button.setVisibility(on ? VISIBLE : GONE); }
    private void show(boolean on) { panel.setVisibility(on ? VISIBLE : GONE); shade.setVisibility(on ? VISIBLE : GONE); button.setVisibility(on ? GONE : VISIBLE); ui.removeCallbacks(hide); if (on) keep(); }
    private void keep() { ui.removeCallbacks(hide); ui.postDelayed(hide, 15000); }                 // closes by itself after 15 s without a touch
    private void paint() { for (int r = 0; r < chips.length; r++) for (int i = 0; i < chips[r].length; i++) { boolean on = sel[r] == i; chips[r][i].setBackground(round(on ? 0xFF4C8BE2 : 0x33FFFFFF, 18)); chips[r][i].setTextColor(on ? Color.WHITE : 0xFFE6EAF2); } }
    private GradientDrawable round(int col, float r) { GradientDrawable g = new GradientDrawable(); g.setColor(col); g.setCornerRadius(r * d); return g; }
    private int px(float v) { return Math.round(v * d); }
}
