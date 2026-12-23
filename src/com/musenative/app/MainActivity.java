package com.musenative.app;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;

public class MainActivity extends Activity implements FaceView.Listener, CallEngine.Events {
    static final String TAG = "MuseNative";
    static final boolean PRESS_TO_CONFIRM = false;   // false = the Linux SDK's confirm-in-app policy
    private final Handler ui = new Handler(Looper.getMainLooper());
    private FaceView face;
    private AudioIo audio;
    private AudioManager am;
    CallEngine engine;
    private MetaWake wake;
    private boolean resumed, micOff, wakeReady;
    private long wakeHoldUntil, callAskedAt;
    private String idleText = "Tap to talk";
    PairingFlow pairing;
    private boolean confirmNeeded;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        AudioIo.setVolumePercent(am, 100);        // full volume is the default; the on-screen bar changes it
        face = new FaceView(this);
        face.setListener(this);
        world = new World3D(this, face); face.setHud(true);                 // the 3D world underneath, the status line and volume bar on top
        android.widget.FrameLayout root = new android.widget.FrameLayout(this); root.addView(world); root.addView(face);
        menu = new SceneMenu(this, new SceneMenu.Pick() { public void pick(int row, int i) {
            awakeUntil = System.currentTimeMillis() + 40000;
            if (row == 0) face.force(i == 1 ? FaceView.SUN : i == 2 ? FaceView.CLOUDY : i == 3 ? FaceView.RAIN : i == 4 ? FaceView.SNOW : i == 5 ? FaceView.NIGHT : -1);
            else if (row == 1) face.forceFestival(FaceView.F_NAMES[i]);
            else if (row == 2) { world.tourStop(); face.go(new String[] { "park", "bench", "street", "swing", "fish", "dance", "read", "cook", "sleep", "shelf" }[i]); }
            else if (i == 0) world.tourStop(); else if (i == 1) world.tour(); else if (i == 2) world.landmarkTour(true);
            else { boolean flat2d = i == 3; face.setHud(!flat2d); world.setVisibility(flat2d ? View.GONE : View.VISIBLE); }
        } });
        root.addView(menu); setContentView(root);
        audio = new AudioIo();
        MetaWake.petDir = new java.io.File(getFilesDir(), "pets");
        MetaWake.onPet = new Runnable() { public void run() { awakeUntil = System.currentTimeMillis() + 40000; if (world != null) world.pet(2600); } };
        audio.onBarge = new Runnable() { public void run() { if (engine != null) engine.interrupt(); } };
        try {
            pairing = new PairingFlow(this, new PairingFlow.Ui() {
                public void text(final String main, final String sub) { ui.post(new Runnable() { public void run() { idleText = main; face.setSub(sub); render(); } }); }
                public void paired() { ui.post(new Runnable() { public void run() { idleText = "Tap to talk"; face.setSub(""); confirmNeeded = false; engine.warm(); render(); updateWake(); } }); }
                public void confirmNeeded(final boolean on) { ui.post(new Runnable() { public void run() { confirmNeeded = on; if (on) { idleText = "Tap the circle to confirm pairing"; render(); } } }); }
            });
        } catch (Exception e) { Log.e(TAG, "pairing store", e); }
        engine = Engines.create(this, audio);
        if (pairing != null && !pairing.isPaired()) { idleText = "Starting pairing\u2026"; pairing.start(PRESS_TO_CONFIRM); }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] { android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.ACCESS_FINE_LOCATION }, 1);
        }
        wake = new MetaWake(new WakeWord.Listener() { public void onWake() { ui.post(new Runnable() { public void run() { MainActivity.this.onWake(); } }); }
            public void onListening(final boolean on) { ui.post(new Runnable() { public void run() { wakeReady = on; render(); } }); } });
        applyPreview(getIntent());
        try {                                               // keep the Wi-Fi radio out of power save: it adds seconds of delay on this device
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            wifiLock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "muse-native");
            wifiLock.setReferenceCounted(false); wifiLock.acquire();
            android.util.Log.i("MuseNative", "wifi low-latency lock held");
        } catch (Throwable t) { android.util.Log.w("MuseNative", "wifi lock: " + t); }
        WifiHeal.start(this, new WifiHeal.Busy() { public boolean busy() { return engine != null && engine.inCall(); } });
        // Ambient light: a dim room turns the display off, a bright room turns it back on.
        android.hardware.SensorManager sm = (android.hardware.SensorManager) getSystemService(SENSOR_SERVICE);
        android.hardware.Sensor light = sm.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT);
        if (light != null) sm.registerListener(new android.hardware.SensorEventListener() {
            public void onSensorChanged(android.hardware.SensorEvent e) { lux = e.values[0]; }
            public void onAccuracyChanged(android.hardware.Sensor s2, int a) { }
        }, light, android.hardware.SensorManager.SENSOR_DELAY_NORMAL);
        else android.util.Log.w("MuseNative", "no light sensor");
        ui.post(new Runnable() { long darkSince, logAt; public void run() {
            long now = System.currentTimeMillis();
            boolean busy = engine.inCall() || now < awakeUntil;
            if (lux >= 0) {
                if (lux < DARK_LUX) { if (darkSince == 0) darkSince = now; } else if (lux >= BRIGHT_LUX) darkSince = 0;
                boolean wantOff = darkMode == 1 || (darkMode == 0 && darkSince != 0 && now - darkSince > 30000);
                if (darkMode == 2) wantOff = false;
                setDisplayOff(wantOff && (!busy || darkMode == 1));
                if (now - logAt > 60000) { logAt = now; android.util.Log.i("MuseNative", "light " + lux + " lux, display " + (displayOff ? "off" : "on")); }
            }
            ui.postDelayed(this, 500);
        } });
        ui.post(new Runnable() { public void run() {            // Muse's mouth and the volume bar follow the speaker
            face.setTalking(engine.inCall() && audio.speaking());
            face.setVolume(AudioIo.volumePercent(am));
            if (engine instanceof MuseEngine && pairing != null && pairing.isPaired() && !engine.inCall() && !micOff) {
                boolean up = ((MuseEngine) engine).linkUp();
                String want = up ? "Tap to talk" : "Reaching Muse\u2026";
                if (!want.equals(idleText) && (idleText.equals("Tap to talk") || idleText.startsWith("Reaching"))) { idleText = want; render(); }
            }
            ui.postDelayed(this, 150);
        } });
        new Thread(new Runnable() { public void run() {
            while (true) {
                Weather.refresh(new Weather.Sink() { public void weather(final int code, final boolean day, final String place, final java.util.TimeZone tz, final float temp, final float[] hi, final float[] lo, final int[] codes, final boolean fahr) {
                    ui.post(new Runnable() { public void run() { face.setWeather(code, day, place, tz); face.setForecast(code, temp, hi, lo, codes); } });
                } });
                try { Thread.sleep(15 * 60 * 1000); } catch (InterruptedException e) { return; }
            }
        } }, "weather").start();
        engine.warm();
        render();
    }

    void setIdleText(final String t) { ui.post(new Runnable() { public void run() { idleText = t; render(); } }); }
    void setSub(final String t) { ui.post(new Runnable() { public void run() { face.setSub(t); } }); }

    private void render() {
        face.setVolume(AudioIo.volumePercent(am));
        if (engine.inCall()) return;
        if (micOff) face.setState(FaceView.OFF, "Mic off \u2013 press the top button");
        else face.setState(FaceView.IDLE, wakeReady && idleText.equals("Tap to talk") ? "Say \u201cHey Muse\u201d or tap" : idleText);
    }

    private void updateWake() {
        boolean want = resumed && pairing != null && pairing.isPaired() && !engine.inCall() && !micOff && System.currentTimeMillis() >= wakeHoldUntil
                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        try { if (want) wake.start(); else wake.stop(); } catch (Throwable t) { Log.w(TAG, "wake", t); }
        render();
    }

    private void onWake() { Log.i(TAG, "wake word"); if (pairing != null && pairing.isPaired()) startCall(); }

    private void startCall() {
        if (engine.inCall()) return;
        callAskedAt = System.currentTimeMillis();
        try { wake.stop(); } catch (Throwable ignored) {}
        face.setState(FaceView.CONNECTING, "Connecting\u2026");
        engine.start(this);
    }

    private void toggleCall() {
        if (pairing != null && !pairing.isPaired()) {
            if (confirmNeeded) pairing.confirm();
            else if (!pairing.open()) { idleText = "Starting pairing\u2026"; render(); pairing.start(PRESS_TO_CONFIRM); }
            return;
        }
        if (engine.inCall()) engine.end(); else startCall();
    }

    // ---- FaceView ----
    @Override public void onCircleTap() { toggleCall(); }
    @Override public void onVolume(int pct) { AudioIo.setVolumePercent(am, pct); }

    // ---- CallEngine.Events (any thread) ----
    @Override public void onConnecting() { ui.post(new Runnable() { public void run() { face.setState(FaceView.CONNECTING, "Connecting\u2026"); } }); }
    @Override public void onStatus(final String t) { ui.post(new Runnable() { public void run() { if (engine.inCall()) face.setState(FaceView.CONNECTING, t); } }); }
    @Override public void onLive() {
        final long ms = System.currentTimeMillis() - callAskedAt;
        Log.i(TAG, "LIVE after " + ms + " ms");
        ui.post(new Runnable() { public void run() { face.setState(FaceView.LIVE, "Listening \u2013 tap to end"); } });
    }
    @Override public void onEnded(final String problem) {
        Log.i(TAG, "call ended: " + problem);
        ui.post(new Runnable() { public void run() {
            wakeHoldUntil = System.currentTimeMillis() + 1500;
            if (problem != null) { face.setState(FaceView.IDLE, problem); ui.postDelayed(new Runnable() { public void run() { render(); } }, 6000); }
            else render();
            ui.postDelayed(new Runnable() { public void run() { updateWake(); } }, 1600);
        } });
    }

    // ---- buttons: top = mic mute (hardware), volume-down = call start/end, volume-up = cut Muse off ----
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0;
        if (k == KeyEvent.KEYCODE_VOLUME_DOWN) { if (down) toggleCall(); return true; }
        if (k == KeyEvent.KEYCODE_VOLUME_UP) {        // show the volume bar and step the volume up
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                AudioIo.setVolumePercent(am, AudioIo.volumePercent(am) + 7);
                face.setVolume(AudioIo.volumePercent(am));
                face.showVolume(4000);
            }
            return true;
        }
        if (k == KeyEvent.KEYCODE_F12) {
            if (e.getAction() == KeyEvent.ACTION_UP) ui.postDelayed(new Runnable() { public void run() { syncMic(); } }, 300);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    private void syncMic() { micOff = am.isMicrophoneMute(); updateWake(); }

    @Override protected void onResume() { super.onResume(); resumed = true; engine.warm(); syncMic(); }
    @Override protected void onPause() { super.onPause(); resumed = false; updateWake(); }
    static final float DARK_LUX = 1.5f, BRIGHT_LUX = 2.5f;      // off only after 30 s of real darkness (under 1.5 lux); a hand over the sensor or a dim evening room does not count      // off below 3 lux for 8 s; back on above 8
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private World3D world;
    private volatile float lux = -1;
    private boolean displayOff;
    private int darkMode;                 // 0 follow the sensor, 1 force off, 2 force on (testing)
    private volatile long awakeUntil;
    private void setDisplayOff(boolean off) {
        if (off == displayOff) return;
        displayOff = off;
        android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = off ? 0f : android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
        face.setBlank(off);
        try { android.provider.Settings.System.putInt(getContentResolver(), android.provider.Settings.System.SCREEN_BRIGHTNESS, off ? 0 : 255); }
        catch (Throwable t) { android.util.Log.w("MuseNative", "backlight: " + t); }
        android.util.Log.i("MuseNative", "display " + (off ? "off" : "on") + " at " + lux + " lux");
    }
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) { awakeUntil = System.currentTimeMillis() + 20000; return super.dispatchTouchEvent(e); }
    @Override public void onBackPressed() { }
    @Override protected void onNewIntent(android.content.Intent i) { super.onNewIntent(i); applyPreview(i); }
    /** `am start ... --es scene night|sun|cloudy|rain|snow|auto` previews a scene. */
    private SceneMenu menu;
    private void applyPreview(android.content.Intent i) {
        String d = i == null ? null : i.getStringExtra("dark");
        if (d != null) darkMode = "on".equals(d) ? 1 : "off".equals(d) ? 2 : 0;
        String g = i == null ? null : i.getStringExtra("go");
        if (g != null) face.go(g);
        if (i != null && i.getStringExtra("view") != null) { boolean flat2d = "2d".equals(i.getStringExtra("view")); face.setHud(!flat2d); world.setVisibility(flat2d ? android.view.View.GONE : android.view.View.VISIBLE); }
        if (i != null && i.getStringExtra("pet") != null) world.pet(10000);
        if (i != null && "test".equals(i.getStringExtra("wifiheal"))) WifiHeal.test = true;
        if (i != null && i.getStringExtra("mon") != null) try { world.showMon(Integer.parseInt(i.getStringExtra("mon"))); } catch (Throwable ignored) { }
        if (i != null && i.getStringExtra("micdump") != null) { int sec0 = 90; try { sec0 = Integer.parseInt(i.getStringExtra("micdump")); } catch (Throwable ignored) { } final int sec = Math.max(2, Math.min(90, sec0)); final java.io.File out = new java.io.File(getFilesDir(), "ring.wav"); new Thread(new Runnable() { public void run() { Log.i(TAG, "mic ring saved: " + MetaWake.dump(out, sec) + " samples"); } }).start(); }
        if (i != null && i.getStringExtra("tour3d") != null) { String tv = i.getStringExtra("tour3d"); if ("landmarks".equals(tv)) world.landmarkTour(true); else if ("off".equals(tv)) world.landmarkTour(false); else world.tour(); }
        if (i != null && i.getStringExtra("tour") != null) face.tour(!"off".equals(i.getStringExtra("tour")));
        String fe = i == null ? null : i.getStringExtra("fest");
        if (fe != null) face.forceFestival(fe);
        String s = i == null ? null : i.getStringExtra("scene");
        if (s == null) return;
        face.force("night".equals(s) ? FaceView.NIGHT : "sun".equals(s) ? FaceView.SUN : "cloudy".equals(s) ? FaceView.CLOUDY : "rain".equals(s) ? FaceView.RAIN : "snow".equals(s) ? FaceView.SNOW : -1);
    }
    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) { updateWake(); }
    @Override public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }
}
