package com.musenative.app;

import android.content.Context;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.util.Log;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Calendar;
import java.util.Random;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** The home screen as a real 3D world: lit, shadowed, with a moving camera that follows Muse about. */
final class World3D extends GLSurfaceView implements GLSurfaceView.Renderer {
    private static final String VS = "uniform mat4 uMVP,uModel;uniform vec3 uSun,uSunCol,uSkyCol,uGndCol,uFog,uCam,uTint;uniform float uUnlit,uShadow,uFogD,uPoint;"
        + "attribute vec3 aPos,aNor,aCol;varying vec4 vCol;void main(){vec4 wp=uModel*vec4(aPos,1.0);gl_Position=uMVP*vec4(aPos,1.0);gl_PointSize=uPoint;"
        + "vec3 n=normalize(mat3(uModel)*aNor);float d=max(dot(n,uSun),0.0);vec3 amb=mix(uGndCol,uSkyCol,n.y*0.5+0.5);vec3 base=aCol*uTint;"
        + "vec3 v=normalize(uCam-wp.xyz);float rim=pow(1.0-max(dot(n,v),0.0),3.0)*0.35;vec3 h=normalize(v+uSun);float sp=pow(max(dot(n,h),0.0),24.0)*0.18;"
        + "vec3 lit=base*(amb+uSunCol*d)+uSkyCol*rim*base+uSunCol*sp;vec3 c=mix(lit,base,uUnlit);"
        + "float f=clamp(1.0-exp(-length(uCam-wp.xyz)*uFogD),0.0,1.0);c=mix(c,uFog,f);"
        + "vCol=uShadow>0.0?vec4(0.0,0.0,0.03,uShadow):vec4(c,1.0);}";
    private static final String FS = "precision mediump float;varying vec4 vCol;void main(){gl_FragColor=vCol;}";
    private static final String SVS = "attribute vec2 aP;varying float vY;void main(){vY=aP.y*0.5+0.5;gl_Position=vec4(aP,0.999,1.0);}";
    private static final String SFS = "precision mediump float;uniform vec3 uTop,uBot;varying float vY;void main(){gl_FragColor=vec4(mix(uBot,uTop,smoothstep(0.35,1.0,vY)),1.0);}";

    static final int T_IDLE = 0, T_DANCE = 1, T_SIT = 2, T_FISH = 3, T_SWING = 4, T_STROLL = 5, T_HOME = 6, T_READ = 7, T_COOK = 8, T_SLEEP = 9, T_SHELF = 10, T_INDANCE = 11, T_KORA = 12;   // 7 and up are indoors
    private static final float[][] WP = { { 0, 3 }, { 4.6f, -2.6f }, { 6, 2.15f }, { -10.45f, 3 }, { 13, -3 }, { 17, 8.5f }, { -9, -6.45f }, { -10, -1.2f }, { 1.5f, -1.7f }, { 12f, 0.3f }, { -12.8f, -2.0f }, { -10, 1.0f }, { 2f, -0.5f } };
    private static final int[] MAP2D = { T_IDLE, T_SIT, T_STROLL, T_READ, T_DANCE, T_COOK, T_SLEEP, T_SHELF, T_SWING, T_FISH };

    private final FaceView face;
    private final Random rnd = new Random();
    private int prog, sky, uMVP, uModel, uSun, uSunCol, uSkyCol, uGndCol, uFog, uCam, uTint, uUnlit, uShadow, uFogD, uPoint, uTop, uBot;
    private Mesh ground, flat, water, stat, far, win, lights, pools, plain, xmas, xmasLights, nepal, stars, ball, cloud;
    private Mesh bj, bjStat, bjFlames, robe, khata; private final float[] bjM = new float[16]; private float koraK, koraA = (float) (Math.PI / 2); private int curFest = -1;
    private boolean monNepal = new Random().nextBoolean(); private final int[] monLast = { -1, -1 };
    private volatile int monForce = -1; /** Put this monument up now (0-20 US, 21-41 Nepal): for looking at one. */ void showMon(int n) { monForce = Math.max(0, Math.min(41, n)); monNew = true; }
    private long monShowUntil, monNext; private float monK; private String monName = ""; private String monLabel = ""; private int sw = 960, sh = 480;   // now and then the camera leaves Muse for a few seconds and looks at the monument
    private Mesh mon; private int monIdx = -1; private boolean monNew = true; private final float[] monM = new float[16];
    private final Mesh[] hatF = new Mesh[16], wearF = new Mesh[16]; private Mesh curHat, wearMuse, wearFriend; private boolean hatTilt;
    private boolean playing; private final float[] dogHop = new float[2];
    private Mesh inStat, inWin, inLights, inPools, inXmas, book;
    private boolean inside; private int pending = -1; private static final float HALL_X = -22.2f;   // the far end of the hallway: where Muse leaves the building and comes back in
    private Mesh museBody, museLeg, museArm, mouth, santa, topi, dogLeg, car1, car2, rope, seat, rod, kite;
    private final Mesh[] dogBody = new Mesh[2], dogTail = new Mesh[2];
    private final float[] proj = new float[16], view = new float[16], vp = new float[16], mvp = new float[16], tmp = new float[16], shadowM = new float[16], ident = new float[16];
    private static final int CAP = 160;
    private final Mesh[] dMesh = new Mesh[CAP]; private final float[][] dMat = new float[CAP][16], dTint = new float[CAP][3]; private final boolean[] dShadow = new boolean[CAP]; private int dn;
    private FloatBuffer skyBuf, pBuf; private int pVbo; private final float[] pSeed = new float[400 * 3];
    // a clock that never jumps: the wall clock leaps weeks forward when the Echo gets the time after a boot, and a float holding that many seconds only ticks in half-second steps
    private static long clk() { return android.os.SystemClock.elapsedRealtime(); }
    private final long t0 = clk(); private long last, actUntil;
    private float mx = 0, mz = 3, heading = 0, act, tx = 0, tz = 3, aspect = 2f;
    private int actv = T_IDLE, pathN, pathI; private final float[][] path = new float[3][2]; private boolean arrived = true, strollFlip;
    private final float[] dx = { -2, 2 }, dz = { 2, 2.5f }, dHead = { 0, 0 }; private final boolean[] dRun = new boolean[2];
    private final float[] fx = { -3, 3 }, fz = { 4, 4 }, fHead = { 0, 0 };

    World3D(Context c, FaceView f) {
        super(c); face = f; Matrix.setIdentityM(ident, 0);
        setEGLContextClientVersion(2); setEGLConfigChooser(8, 8, 8, 0, 16, 8); setRenderer(this); setRenderMode(RENDERMODE_CONTINUOUSLY);
    }

    private static int shader(int type, String src) { int s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s); int[] ok = new int[1]; GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0); if (ok[0] == 0) Log.e("MuseNative", "3D shader: " + GLES20.glGetShaderInfoLog(s)); return s; }
    private static int program(String vs, String fs, String... attrs) { int p = GLES20.glCreateProgram(); GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs)); for (int i = 0; i < attrs.length; i++) GLES20.glBindAttribLocation(p, i, attrs[i]); GLES20.glLinkProgram(p); return p; }
    private int u(String n) { return GLES20.glGetUniformLocation(prog, n); }

    @Override public void onSurfaceCreated(GL10 gl, EGLConfig cfg) {
        prog = program(VS, FS, "aPos", "aNor", "aCol"); sky = program(SVS, SFS, "aP");
        uMVP = u("uMVP"); uModel = u("uModel"); uSun = u("uSun"); uSunCol = u("uSunCol"); uSkyCol = u("uSkyCol"); uGndCol = u("uGndCol"); uFog = u("uFog"); uCam = u("uCam"); uTint = u("uTint"); uUnlit = u("uUnlit"); uShadow = u("uShadow"); uFogD = u("uFogD"); uPoint = u("uPoint");
        uTop = GLES20.glGetUniformLocation(sky, "uTop"); uBot = GLES20.glGetUniformLocation(sky, "uBot");
        skyBuf = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer(); skyBuf.put(new float[] { -1, -1, 1, -1, -1, 1, 1, 1 }).position(0);
        pBuf = ByteBuffer.allocateDirect(400 * 2 * 9 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer(); int[] id = new int[1]; GLES20.glGenBuffers(1, id, 0); pVbo = id[0];
        Random r = new Random(3); for (int i = 0; i < pSeed.length; i++) pSeed[i] = r.nextFloat();
        build(); Log.i("MuseNative", "3D world built");
    }
    @Override public void onSurfaceChanged(GL10 gl, int w, int h) { GLES20.glViewport(0, 0, w, h); sw = w; sh = h; aspect = (float) w / Math.max(1, h); Matrix.perspectiveM(proj, 0, 40f, aspect, 0.5f, 300f); }

    // ---------------------------------------------------------------- the world
    private void build() {
        Random rn = new Random(7);
        ground = new Mesh(); for (int gx = -15; gx < 15; gx++) for (int gz = -15; gz < 15; gz++) ground.quad(new float[] { gx * 10, 0, gz * 10 + 10 }, new float[] { gx * 10 + 10, 0, gz * 10 + 10 }, new float[] { gx * 10 + 10, 0, gz * 10 }, new float[] { gx * 10, 0, gz * 10 }, 0xFFFFFFFF); ground.upload();   // a grid, so the per-corner fog and light are right close up
        flat = new Mesh();
        flat.box(0, 0.01f, 11, 150, 0.02f, 2f, 0xFF3B3F45); for (int x = -70; x <= 70; x += 4) flat.box(x, 0.03f, 11, 1f, 0.02f, 0.07f, 0xFFF2E9B8);
        flat.box(0, 0.03f, 8.5f, 150, 0.03f, 0.6f, 0xFFCFC9BC); flat.box(0, 0.03f, 13.5f, 150, 0.03f, 0.6f, 0xFFCFC9BC);
        flat.disc(2, 0.05f, -6, 4.2f, 4.2f, 28, 0xFFDCCFB4); flat.box(-9, 0.02f, -2f, 0.9f, 0.03f, 4.2f, 0xFFDCCFB4); flat.disc(-13, 0.03f, 3, 5.6f, 4.6f, 28, 0xFFC8B98E); flat.upload();
        water = new Mesh(); water.disc(-13, 0.07f, 3, 5f, 4f, 28, 0xFFFFFFFF); water.upload();
        win = new Mesh(); lights = new Mesh(); pools = new Mesh(); stat = new Mesh(); far = new Mesh();
        // home: three floors, a door and a step
        stat.box(-9, 3.5f, -10, 4, 3.5f, 3, 0xFFEAD6B4); stat.box(-9, 7.15f, -10, 4.35f, 0.16f, 3.35f, 0xFF8A4B3A); stat.box(-6.5f, 8f, -11, 0.4f, 0.8f, 0.4f, 0xFF9A5A48);
        stat.box(-9, 1.3f, -6.96f, 0.7f, 1.3f, 0.06f, 0xFF6B3F2A); stat.box(-9, 0.15f, -6.55f, 1.3f, 0.15f, 0.45f, 0xFFB8B0A0); stat.sphere(-8.55f, 1.3f, -6.88f, 0.07f, 0.07f, 0.07f, 6, 4, 0xFFE8C660);
        for (int fl = 0; fl < 3; fl++) for (int k = 0; k < 5; k++) { if (fl == 0 && k == 2) continue; win.box(-11.6f + k * 1.3f, 1.75f + fl * 2.1f, -6.97f, 0.42f, 0.55f, 0.04f, 0xFFFFFFFF); stat.box(-11.6f + k * 1.3f, 1.14f + fl * 2.1f, -6.94f, 0.5f, 0.05f, 0.09f, 0xFFF6EEE0); }
        for (int fl = 0; fl < 3; fl++) for (int k = 0; k < 3; k++) { win.box(-4.97f, 1.75f + fl * 2.1f, -11.6f + k * 1.6f, 0.04f, 0.55f, 0.42f, 0xFFFFFFFF); win.box(-13.03f, 1.75f + fl * 2.1f, -11.6f + k * 1.6f, 0.04f, 0.55f, 0.42f, 0xFFFFFFFF); }
        pools.disc(-9, 0.09f, -5.2f, 3.4f, 1.9f, 20, 0xFFFFD890);
        // town behind the park
        int[] pal = { 0xFFB9C4D0, 0xFFD9B99A, 0xFF9FB0C4, 0xFFC9A9A0, 0xFFA8B8A0, 0xFFD8CFC0 };
        for (int i = 0; i < 11; i++) { float bx = -62 + i * 12.4f + rn.nextFloat() * 3, hx = 3.6f + rn.nextFloat() * 1.6f, hh = 4 + rn.nextFloat() * 8, bz = -34 - rn.nextFloat() * 6; if (Math.abs(bx + 9) < 9) hh += 5; boolean gap = bx > -8 && bx < 24;   // nothing built behind the monument: it stands against the mountains and the sky
            if (!gap) { far.box(bx, hh, bz, hx, hh, 3.5f, pal[i % pal.length]); far.box(bx, hh * 2 + 0.2f, bz, hx + 0.2f, 0.2f, 3.7f, 0xFF6F6A66); }
            int cols = (int) (hx * 2 / 1.5f); for (float y = 1.8f; y < hh * 2 - 1; y += 2.2f) for (int k = 0; k < cols; k++) if (rn.nextFloat() < 0.8f && !gap) win.box(bx - hx + 0.9f + k * 1.5f, y, bz + 3.52f, 0.42f, 0.6f, 0.04f, 0xFFFFFFFF); }
        for (int s = -1; s <= 1; s += 2) for (int i = 0; i < 3; i++) { float bx = s * (36 + i * 2), bz = -18 + i * 11; int wc = pal[(i + (s > 0 ? 3 : 0)) % 6]; far.box(bx, 2.2f, bz, 3, 2.2f, 3, wc); far.cyl(bx, 4.4f, bz, 4.6f, 0, 2.4f, 4, 0xFF8A4B3A); win.box(bx - s * 3.02f, 2.3f, bz, 0.04f, 0.6f, 0.9f, 0xFFFFFFFF); }
        // mountains all round
        for (int i = 0; i < 18; i++) { double a = i * Math.PI * 2 / 18 + rn.nextFloat() * 0.2; float rr = 105 + rn.nextFloat() * 25, R = 24 + rn.nextFloat() * 16, hh = 24 + rn.nextFloat() * 22, x = (float) Math.cos(a) * rr, z = (float) Math.sin(a) * rr;
            far.cyl(x, -0.5f, z, R, 0, hh, 7, i % 2 == 0 ? 0xFF7F8FA6 : 0xFF8C99AD); far.cyl(x, hh * 0.6f - 0.4f, z, R * 0.415f, 0, hh * 0.4f + 0.25f, 7, 0xFFFFFFFF); }
        // trees: a few by hand near the paths, the rest scattered
        float[][] hand = { { 24, -13, 1.1f }, { -3, -13, 1.2f }, { 19, -9, 1f }, { 19.5f, 3.5f, 0.9f }, { -21, -7, 1.1f }, { 23, -2, 1.2f }, { -4, -9.5f, 0.9f }, { -19.5f, -1.5f, 1f }, { 26, 6, 1f }, { -24, 5.5f, 1.1f } };
        for (float[] t : hand) stat.tree(t[0], t[1], t[2], 0xFF2E7D4F);
        for (int i = 0; i < 90; i++) { float x = -70 + rn.nextFloat() * 140, z = -60 + rn.nextFloat() * 66; if (Math.abs(x) < 27 && z > -16) continue; if (Math.abs(x - 6) < 13 && z > -31 && z < -14) continue; if (z < -27 && z > -46 && Math.abs(x) < 70) continue; if (Math.abs(Math.abs(x) - 38) < 6 && z > -24) continue; stat.tree(x, z, 0.9f + rn.nextFloat() * 0.8f, rn.nextBoolean() ? 0xFF2E7D4F : 0xFF3C8A4A); }
        for (int i = 0; i < 26; i++) { float x = -70 + rn.nextFloat() * 140, z = 17 + rn.nextFloat() * 40; stat.tree(x, z, 0.9f + rn.nextFloat() * 0.7f, 0xFF35804B); }
        // bench, dock, lamps, swing frame, bushes
        stat.box(6, 0.5f, 2, 1.25f, 0.06f, 0.36f, 0xFF9A6B3F); stat.box(6, 0.98f, 1.66f, 1.25f, 0.3f, 0.05f, 0xFF9A6B3F); for (int s = -1; s <= 1; s += 2) { stat.box(6 + s * 1.05f, 0.25f, 2, 0.06f, 0.25f, 0.3f, 0xFF3A3A40); }
        stat.box(-9.2f, 0.27f, 3, 1.7f, 0.05f, 0.55f, 0xFF8A6238); for (int s = -1; s <= 1; s += 2) for (int k = 0; k < 3; k++) stat.cyl(-10.6f + k * 1.3f, 0, 3 + s * 0.5f, 0.07f, 0.07f, 0.3f, 6, 0xFF5E4326);
        for (int k = 0; k < 4; k++) { float lx = -15 + k * 10; stat.cyl(lx, 0, 7.6f, 0.09f, 0.06f, 3.6f, 8, 0xFF2B2B33); stat.cyl(lx, 3.55f, 7.6f, 0.3f, 0.12f, 0.12f, 8, 0xFF2B2B33); lights.sphere(lx, 3.42f, 7.6f, 0.2f, 0.2f, 0.2f, 8, 6, 0xFFFFE9A8); pools.disc(lx, 0.09f, 7.9f, 3.2f, 3.2f, 20, 0xFFFFD890); }
        stat.cyl(11.4f, 0, -3, 0.09f, 0.09f, 3.35f, 8, 0xFFD0473A); stat.cyl(14.6f, 0, -3, 0.09f, 0.09f, 3.35f, 8, 0xFFD0473A); stat.box(13, 3.35f, -3, 1.75f, 0.08f, 0.08f, 0xFFD0473A);
        for (int i = 0; i < 14; i++) { float x = -24 + rn.nextFloat() * 48, z = -14 + rn.nextFloat() * 20; if (Math.hypot(x + 13, z - 3) < 6.5 || Math.hypot(x - 2, z + 6) < 5 || (Math.abs(x + 9) < 5.5 && z < -5) || Math.abs(x) < 2.5 || Math.hypot(x - 6, z - 2) < 2.5 || Math.hypot(x - 13, z + 3) < 3) continue; stat.sphere(x, 0.35f, z, 0.6f, 0.45f, 0.55f, 8, 5, 0xFF4C9A52); if (i % 2 == 0) for (int k = 0; k < 4; k++) stat.sphere(x + (rn.nextFloat() - 0.5f) * 0.8f, 0.6f + rn.nextFloat() * 0.15f, z + (rn.nextFloat() - 0.5f) * 0.8f, 0.09f, 0.09f, 0.09f, 5, 3, k % 2 == 0 ? 0xFFF2C14E : 0xFFE9728A); }
        for (int i = 0; i < 9; i++) { double a = i * 0.7; stat.sphere(-13 + (float) Math.cos(a) * 5.4f, 0.16f, 3 + (float) Math.sin(a) * 4.4f, 0.4f, 0.22f, 0.34f, 7, 4, 0xFF9A9A98); }
        stat.upload(); far.upload(); win.upload(); pools.upload();
        plain = new Mesh(); plain.tree(2, -6, 1.5f, 0xFF2E7D4F); plain.upload();
        // Christmas: a dressed tree, presents, a snowman, lights along the roof
        xmas = new Mesh(); xmasLights = new Mesh(); float s = 1.5f; xmas.tree(2, -6, s, 0xFF2A7A4A); int[] orn = { 0xFFE2574C, 0xFFF2C14E, 0xFF4C8BE2, 0xFFE98AC0, 0xFFFFFFFF };
        for (int k = 0; k < 3; k++) for (int j = 0; j < 9; j++) { double a = j * 0.698 + k; float f = 0.15f + 0.6f * ((j * 7 % 9) / 9f), R = (1.35f - 0.33f * k) * s * (1 - f) + 0.05f; xmasLights.sphere(2 + (float) Math.cos(a) * R, (0.9f + k) * s + f * 1.7f * s, -6 + (float) Math.sin(a) * R, 0.13f, 0.13f, 0.13f, 6, 4, orn[(j + k) % 5]); }
        xmasLights.sphere(2, 4.6f * s + 0.1f, -6, 0.3f, 0.3f, 0.12f, 8, 5, 0xFFFFE066);
        int[] gc = { 0xFFE2574C, 0xFF4C8BE2, 0xFF8E5BD0, 0xFF3FAE6A }; for (int k = 0; k < 4; k++) { double a = 0.6 + k * 0.75; float gx = 2 + (float) Math.cos(a) * 2.1f, gz = -6 + (float) Math.sin(a) * 2.1f, hs = 0.28f + 0.07f * k; xmas.box(gx, hs, gz, hs, hs, hs, gc[k]); xmas.box(gx, hs, gz, hs + 0.01f, hs + 0.01f, 0.06f, 0xFFF7E7A0); xmas.box(gx, hs, gz, 0.06f, hs + 0.01f, hs + 0.01f, 0xFFF7E7A0); }
        xmas.sphere(6.2f, 0.65f, -7.6f, 0.75f, 0.7f, 0.75f, 12, 8, 0xFFFFFFFF); xmas.sphere(6.2f, 1.6f, -7.6f, 0.52f, 0.5f, 0.52f, 12, 8, 0xFFFFFFFF); xmas.sphere(6.2f, 2.32f, -7.6f, 0.37f, 0.36f, 0.37f, 12, 8, 0xFFFFFFFF);
        xmas.cyl(6.2f, 2.6f, -7.6f, 0.42f, 0.42f, 0.05f, 10, 0xFF22222A); xmas.cyl(6.2f, 2.62f, -7.6f, 0.26f, 0.26f, 0.4f, 10, 0xFF22222A); xmas.sphere(6.2f, 2.32f, -7.18f, 0.06f, 0.06f, 0.18f, 6, 4, 0xFFFF8A3C);
        xmas.sphere(6.06f, 2.42f, -7.26f, 0.045f, 0.045f, 0.045f, 5, 3, 0xFF22222A); xmas.sphere(6.34f, 2.42f, -7.26f, 0.045f, 0.045f, 0.045f, 5, 3, 0xFF22222A); xmas.box(6.2f, 2.0f, -7.6f, 0.4f, 0.07f, 0.4f, 0xFF2E9E5A);
        for (int k = 0; k < 3; k++) xmas.sphere(6.2f, 1.35f + k * 0.28f, -7.1f + (k == 1 ? -0.0f : 0.02f), 0.05f, 0.05f, 0.05f, 5, 3, 0xFF22222A);
        for (int k = 0; k <= 14; k++) xmasLights.sphere(-13.2f + k * 0.6f, 6.85f - 0.12f * (float) Math.sin(k * Math.PI / 2 + 0.8), -6.6f, 0.11f, 0.11f, 0.11f, 6, 4, orn[k % 4]);
        for (int k = 0; k < 4; k++) for (int j = 1; j < 9; j++) { float lx = -15 + k * 10 + j * 10 / 9f; if (lx > 15.5f) break; xmasLights.sphere(lx, 3.4f - 0.5f * (float) Math.sin(j * Math.PI / 9), 7.6f, 0.09f, 0.09f, 0.09f, 5, 3, orn[(j + k) % 4]); }
        xmas.upload(); xmasLights.upload(); lights.upload();
        // Nepali festivals: a stupa with prayer flags
        nepal = new Mesh(); for (int k = 0; k < 3; k++) nepal.box(2, 0.2f + k * 0.4f, -6, 3f - k * 0.5f, 0.2f, 3f - k * 0.5f, 0xFFF4F1EA);
        nepal.sphere(2, 1.2f, -6, 1.75f, 1.6f, 1.75f, 18, 10, 0xFFFAF8F2); nepal.box(2, 3.1f, -6, 0.5f, 0.42f, 0.5f, 0xFFE0B040); for (int k = 0; k < 7; k++) nepal.box(2, 3.6f + k * 0.2f, -6, 0.44f - k * 0.055f, 0.1f, 0.44f - k * 0.055f, k % 2 == 0 ? 0xFFE8BC4C : 0xFFD09A30);
        nepal.cyl(2, 5.0f, -6, 0.3f, 0.02f, 0.5f, 8, 0xFFE8BC4C); nepal.sphere(1.82f, 3.15f, -5.49f, 0.09f, 0.05f, 0.03f, 6, 3, 0xFF2A3A8A); nepal.sphere(2.18f, 3.15f, -5.49f, 0.09f, 0.05f, 0.03f, 6, 3, 0xFF2A3A8A);
        int[] fc = { 0xFF3B6FD9, 0xFFFFFFFF, 0xFFE2574C, 0xFF3FAE6A, 0xFFF2C14E };
        for (int q = 0; q < 4; q++) { float px = 2 + (q % 2 == 0 ? -5.2f : 5.2f), pz = -6 + (q < 2 ? -5.2f : 5.2f); nepal.cyl(px, 0, pz, 0.06f, 0.05f, 2.4f, 6, 0xFF7A5A3A); for (int k = 1; k < 13; k++) { float f = k / 13f, sag = (float) Math.sin(f * Math.PI) * 0.5f; nepal.box(2 + (px - 2) * f, 5.3f + (2.35f - 5.3f) * f - sag, -6 + (pz + 6) * f, 0.14f, 0.11f, 0.14f, fc[k % 5]); } }
        nepal.upload();
        stars = new Mesh(); for (int i = 0; i < 260; i++) { double a = rn.nextFloat() * Math.PI * 2, e = 0.08 + rn.nextFloat() * 1.4; stars.point((float) (Math.cos(a) * Math.cos(e)) * 200, (float) Math.sin(e) * 200, (float) (Math.sin(a) * Math.cos(e)) * 200, 0xFFFFFFFF); } stars.upload();
        ball = new Mesh(); ball.sphere(0, 0, 0, 1, 1, 1, 16, 10, 0xFFFFFFFF); ball.upload();
        cloud = new Mesh(); float[][] cl = { { 0, 0, 0, 1.6f }, { 1.5f, -0.2f, 0.2f, 1.2f }, { -1.5f, -0.25f, -0.1f, 1.15f }, { 0.6f, 0.5f, -0.3f, 1.1f }, { -0.7f, 0.35f, 0.4f, 1f }, { 2.5f, -0.45f, 0, 0.8f }, { -2.5f, -0.5f, 0, 0.75f } }; for (float[] k : cl) cloud.sphere(k[0], k[1], k[2], k[3], k[3] * 0.72f, k[3] * 0.9f, 10, 6, 0xFFFFFFFF); cloud.upload();
        // Muse: a woolly round body, a face, ears; legs, arms, mouth and hats are separate so they can move
        museBody = new Mesh(); museBody.sphere(0, 1.45f, 0, 0.93f, 0.93f, 0.93f, 22, 14, 0xFFF4EAD5);
        for (int i = 0; i < 90; i++) { float y = 1 - (i + 0.5f) * 2 / 90f, rr = (float) Math.sqrt(1 - y * y); double a = i * 2.39996; float X = (float) Math.cos(a) * rr, Z = (float) Math.sin(a) * rr; if (Z > 0.55f && Math.abs(y - 0.02f) < 0.56f && Math.abs(X) < 0.62f) continue; museBody.sphere(X * 0.86f, 1.45f + y * 0.86f, Z * 0.86f, 0.25f, 0.25f, 0.25f, 8, 5, i % 3 == 0 ? 0xFFEDE0C6 : i % 3 == 1 ? 0xFFF8F0DE : 0xFFF2E6CE); }
        museBody.sphere(0, 1.44f, 0.60f, 0.62f, 0.56f, 0.42f, 18, 10, 0xFFFADCC8);
        for (int sd = -1; sd <= 1; sd += 2) { museBody.sphere(sd * 0.24f, 1.53f, 0.985f, 0.075f, 0.09f, 0.05f, 8, 6, 0xFF23232B); museBody.sphere(sd * 0.215f, 1.565f, 1.025f, 0.025f, 0.025f, 0.015f, 5, 3, 0xFFFFFFFF); museBody.sphere(sd * 0.42f, 1.33f, 0.88f, 0.1f, 0.075f, 0.05f, 8, 5, 0xFFF3A0A0);
            museBody.sphere(sd * 0.70f, 2.2f, 0.05f, 0.25f, 0.25f, 0.16f, 10, 6, 0xFFF4EAD5); museBody.sphere(sd * 0.70f, 2.2f, 0.15f, 0.15f, 0.15f, 0.09f, 8, 5, 0xFFF3B0B0); }
        museBody.sphere(0, 1.42f, 1.02f, 0.045f, 0.03f, 0.03f, 6, 4, 0xFFD98A7A); museBody.upload();
        museLeg = new Mesh(); museLeg.cyl(0, -0.55f, 0, 0.15f, 0.17f, 0.6f, 10, 0xFFF0E3CA); museLeg.sphere(0, -0.56f, 0.09f, 0.19f, 0.11f, 0.27f, 10, 5, 0xFF8A5A3C); museLeg.upload();
        museArm = new Mesh(); museArm.sphere(0, -0.3f, 0, 0.17f, 0.38f, 0.17f, 10, 6, 0xFFF0E3CA); museArm.sphere(0, -0.62f, 0, 0.14f, 0.13f, 0.14f, 8, 5, 0xFFFADCC8); museArm.upload();
        mouth = new Mesh(); mouth.sphere(0, 0, 0, 0.1f, 0.05f, 0.04f, 10, 5, 0xFF7A2E3A); mouth.upload();
        santa = new Mesh(); santa.cyl(0, 0, 0, 0.56f, 0, 1.05f, 16, 0xFFD0372F); santa.cyl(0, -0.1f, 0, 0.62f, 0.62f, 0.22f, 16, 0xFFFFFFFF); santa.sphere(0, 1.05f, 0, 0.15f, 0.15f, 0.15f, 8, 5, 0xFFFFFFFF); santa.upload();
        topi = new Mesh(); topi.cyl(0, -0.05f, 0, 0.52f, 0.36f, 0.55f, 16, 0xFFC8452F); for (int k = 0; k < 12; k++) { double a = k * Math.PI / 6; topi.sphere((float) Math.cos(a) * 0.5f, 0.12f, (float) Math.sin(a) * 0.5f, 0.06f, 0.06f, 0.06f, 5, 3, k % 3 == 0 ? 0xFFF2C14E : k % 3 == 1 ? 0xFF2A3A8A : 0xFFFFFFFF); } topi.sphere(0, -0.42f, 0.97f, 0.06f, 0.07f, 0.03f, 6, 4, 0xFFD0202A); topi.upload();
        for (int i = 0; i < 2; i++) { int coat = i == 0 ? 0xFFB8742E : 0xFFF0DDB5, lite = i == 0 ? 0xFFD39A55 : 0xFFFAF0DA, ear = i == 0 ? 0xFF94581F : 0xFFE2C48E; Mesh d = new Mesh();
            d.sphere(0, 0.62f, 0, 0.6f, 0.3f, 0.27f, 14, 8, coat); d.sphere(0.36f, 0.58f, 0, 0.3f, 0.34f, 0.28f, 12, 7, lite); d.sphere(0.72f, 0.98f, 0, 0.27f, 0.26f, 0.25f, 12, 8, coat); d.sphere(0.98f, 0.92f, 0, 0.2f, 0.13f, 0.14f, 10, 6, lite);
            d.sphere(1.16f, 0.96f, 0, 0.055f, 0.05f, 0.06f, 6, 4, 0xFF22222A); for (int sd = -1; sd <= 1; sd += 2) { d.sphere(0.88f, 1.07f, sd * 0.13f, 0.04f, 0.045f, 0.035f, 6, 4, 0xFF22222A); d.sphere(0.66f, 0.98f, sd * 0.26f, 0.1f, 0.22f, 0.06f, 8, 5, ear); }
            d.sphere(0.5f, 0.78f, 0, 0.2f, 0.07f, 0.24f, 10, 4, 0xFFD0372F); d.sphere(1.0f, 0.82f, 0, 0.07f, 0.03f, 0.05f, 6, 3, 0xFFE8707A); dogBody[i] = d.upload();
            Mesh tl = new Mesh(); tl.sphere(-0.3f, 0.12f, 0, 0.36f, 0.1f, 0.1f, 10, 5, coat); tl.sphere(-0.34f, 0.02f, 0, 0.3f, 0.12f, 0.06f, 8, 4, lite); dogTail[i] = tl.upload(); }
        dogLeg = new Mesh(); dogLeg.cyl(0, -0.44f, 0, 0.075f, 0.09f, 0.48f, 8, 0xFFFFFFFF); dogLeg.sphere(0.03f, -0.43f, 0, 0.12f, 0.06f, 0.1f, 8, 4, 0xFFFFFFFF); dogLeg.upload();
        car1 = car(0xFFE2574C); car2 = car(0xFF4C8BE2);
        book = new Mesh(); book.box(0, 0, 0, 0.42f, 0.03f, 0.28f, 0xFF2F5D8A); book.box(0, 0.035f, 0, 0.38f, 0.01f, 0.25f, 0xFFF6F0E2); book.upload();
        buildInside();
        // Buddha Jayanti: Boudhanath in the square, butter lamps round its base, lotus on the pond, robes and a khata
        bj = Landmarks3D.build(true, 1); Matrix.setIdentityM(bjM, 0); Matrix.translateM(bjM, 0, 2f, 0.04f, -6.5f); Matrix.scaleM(bjM, 0, 0.6f, 0.6f, 0.6f);
        bjStat = new Mesh(); bjFlames = new Mesh();
        for (int q = 0; q < 4; q++) for (int k = 0; k < 10; k++) { float u = -3.5f + k * 0.78f, lx2 = q < 2 ? u : (q == 2 ? -3.55f : 3.55f), lz2 = q < 2 ? (q == 0 ? -3.55f : 3.55f) : u; bjStat.cyl(2 + lx2, 0.37f, -6.5f + lz2, 0.07f, 0.1f, 0.09f, 8, 0xFFC8962C); bjFlames.sphere(2 + lx2, 0.54f, -6.5f + lz2, 0.05f, 0.09f, 0.05f, 6, 4, 0xFFFFD060); }
        for (int k = 0; k < 14; k++) { float u = -2.6f + k * 0.4f; bjStat.cyl(2 + u, 0.05f, -2.2f, 0.07f, 0.1f, 0.09f, 8, 0xFFC8962C); bjFlames.sphere(2 + u, 0.22f, -2.2f, 0.05f, 0.09f, 0.05f, 6, 4, 0xFFFFD060); }
        bjStat.cyl(2, 0.05f, -1.7f, 0.3f, 0.22f, 0.5f, 10, 0xFF9A7A3A); bjStat.cyl(2, 0.55f, -1.7f, 0.36f, 0.3f, 0.12f, 10, 0xFFC8962C);
        for (int k = 0; k < 9; k++) { double a = k * 0.72 + 0.3; float r0 = 1.2f + (k % 3) * 1.1f, px = -13 + (float) Math.cos(a) * r0 * 1.15f, pz = 3 + (float) Math.sin(a) * r0 * 0.9f; bjStat.disc(px, 0.09f, pz, 0.42f, 0.42f, 12, 0xFF3E8A46); for (int q = 0; q < 6; q++) { double b2 = q * Math.PI / 3; bjStat.sphere(px + (float) Math.cos(b2) * 0.13f, 0.2f, pz + (float) Math.sin(b2) * 0.13f, 0.11f, 0.14f, 0.07f, 6, 4, 0xFFF2A0C0); } bjStat.sphere(px, 0.26f, pz, 0.07f, 0.07f, 0.07f, 6, 4, 0xFFF2C14E); }
        bjStat.upload(); bjFlames.upload();
        robe = new Mesh(); robe.cyl(0, 0.42f, 0, 1.02f, 0.9f, 1.25f, 18, 0xFF8A2030); robe.seg(-0.95f, 0.75f, 0.35f, 0.75f, 1.95f, 0.55f, 0.11f, 0xFFE89A2E); robe.upload();
        khata = new Mesh(); khata.cyl(0, 0.92f, 0, 1.0f, 0.99f, 0.1f, 18, 0xFFFFFFFF); for (int sd = -1; sd <= 1; sd += 2) khata.seg(sd * 0.5f, 0.95f, 0.9f, sd * 0.42f, 0.35f, 0.82f, 0.07f, 0xFFFFFFFF); khata.upload(); buildDress();
        rope = new Mesh(); rope.box(0, -1.375f, 0, 0.025f, 1.375f, 0.025f, 0xFF8A8A90); rope.upload(); seat = new Mesh(); seat.box(0, 0, 0, 0.62f, 0.05f, 0.2f, 0xFF2F5D8A); seat.upload();
        rod = new Mesh(); rod.cyl(0, 0, 0, 0.035f, 0.015f, 2.6f, 6, 0xFF6B4A2E); rod.box(0, 1.5f, 0.0f, 0.006f, 1.1f, 0.006f, 0xFFEFEFEF); rod.upload();
        kite = new Mesh(); float[] ka = { 0, 0.8f, 0 }, kb = { 0.55f, 0, 0 }, kc = { 0, -1.0f, 0 }, kd = { -0.55f, 0, 0 }; kite.quad(ka, kd, kc, kb, 0xFFFFFFFF); kite.quad(ka, kb, kc, kd, 0xFFFFFFFF); kite.box(0, -1.9f, 0, 0.012f, 0.9f, 0.012f, 0xFFFFFFFF); kite.upload();
    }
    /** The apartment, cut open at the front: living room, kitchen, bedroom in a row. */
    private void buildInside() {
        Mesh m = new Mesh(), w = new Mesh(), l = new Mesh(), pl = new Mesh(), x = new Mesh();
        m.box(0, -0.3f, 0.5f, 40, 0.15f, 14, 0xFF4A4038); m.box(0, -0.1f, 0.3f, 15.3f, 0.1f, 4.0f, 0xFFB98A5E); for (int k = -15; k <= 15; k++) m.box(k, 0.002f, 0.3f, 0.015f, 0.003f, 4.0f, 0xFFA27748);
        int[] wall = { 0xFFEADFCB, 0xFFD6E4E0, 0xFFD9D3E8 }; for (int r = 0; r < 3; r++) { float cx = -10 + r * 10; m.box(cx, 2.4f, -3.8f, 5.05f, 2.4f, 0.1f, wall[r]); m.box(cx, 0.18f, -3.68f, 5.0f, 0.18f, 0.03f, 0xFFF6F2EA); }
        m.box(-15.2f, 2.4f, -1.75f, 0.1f, 2.4f, 1.95f, wall[0]); m.box(-15.2f, 2.4f, 2.85f, 0.1f, 2.4f, 1.05f, wall[0]); m.box(-15.2f, 3.9f, 1.0f, 0.1f, 0.9f, 0.8f, wall[0]); m.box(15.2f, 2.4f, 0.1f, 0.1f, 2.4f, 3.8f, wall[2]);
        for (int sd = -1; sd <= 1; sd += 2) { m.box(sd * 5f, 2.4f, -1.9f, 0.1f, 2.4f, 1.8f, sd < 0 ? wall[0] : wall[1]); m.box(sd * 5f, 4.2f, 1.9f, 0.1f, 0.6f, 2.0f, sd < 0 ? wall[0] : wall[1]); }
        // the building's hallway, outside the front door: tiles and a runner, the neighbour's door, stairs going up, a wall light, a plant, shoes and umbrellas
        m.box(-19.25f, -0.1f, 0.3f, 3.95f, 0.1f, 4.0f, 0xFFA9A297); for (int k = 0; k < 8; k++) m.box(-15.8f - k * 1.0f, 0.002f, 0.3f, 0.012f, 0.003f, 4.0f, 0xFF8F887C); for (int k = -3; k <= 3; k++) m.box(-19.25f, 0.002f, 0.3f + k * 1.1f, 3.95f, 0.003f, 0.012f, 0xFF8F887C);
        m.box(-18.2f, 0.012f, 1.0f, 2.7f, 0.012f, 0.75f, 0xFF3F6B7A); m.box(-18.2f, 0.016f, 1.0f, 2.55f, 0.012f, 0.6f, 0xFF4F8294);
        m.box(-19.25f, 2.4f, -3.8f, 3.95f, 2.4f, 0.1f, 0xFFE6DDCB); m.box(-19.25f, 0.18f, -3.68f, 3.95f, 0.18f, 0.03f, 0xFFF6F2EA); m.box(-19.25f, 1.25f, -3.68f, 3.95f, 0.04f, 0.03f, 0xFFCDBFA6); m.box(-23.2f, 2.4f, 0.1f, 0.1f, 2.4f, 3.8f, 0xFFDDD3C0);
        m.box(-17.3f, 1.5f, -3.67f, 0.8f, 1.5f, 0.04f, 0xFF4E6A82); m.box(-17.3f, 3.08f, -3.66f, 0.9f, 0.08f, 0.05f, 0xFFF6F2EA); for (int sd = -1; sd <= 1; sd += 2) m.box(-17.3f + sd * 0.86f, 1.55f, -3.66f, 0.07f, 1.55f, 0.05f, 0xFFF6F2EA); m.sphere(-16.75f, 1.5f, -3.6f, 0.07f, 0.07f, 0.07f, 6, 4, 0xFFE8C660); m.box(-17.3f, 2.3f, -3.62f, 0.16f, 0.11f, 0.02f, 0xFFE8C660); m.box(-17.3f, 0.012f, -3.0f, 0.65f, 0.012f, 0.38f, 0xFF8A6238);
        for (int k = 0; k < 9; k++) { m.box(-19.9f - k * 0.36f, (k + 1) * 0.14f, -2.75f, 0.18f, (k + 1) * 0.14f, 0.85f, k % 2 == 0 ? 0xFFB9B2A6 : 0xFFC6BFB3); if (k % 2 == 0) m.cyl(-19.9f - k * 0.36f, (k + 1) * 0.28f, -1.95f, 0.035f, 0.035f, 0.95f, 6, 0xFF2B2B33); } for (int k = 0; k < 8; k++) m.box(-20.08f - k * 0.36f, 1.37f + k * 0.28f, -1.95f, 0.2f, 0.035f, 0.035f, 0xFF6B3F2A);
        l.sphere(-18.9f, 3.3f, -3.55f, 0.22f, 0.26f, 0.14f, 8, 6, 0xFFFFFFFF); m.box(-18.9f, 3.3f, -3.66f, 0.12f, 0.2f, 0.04f, 0xFF2B2B33); pl.disc(-18.9f, 0.05f, -1.6f, 2.6f, 2.0f, 20, 0xFFFFD890);
        m.box(-19.0f, 2.2f, -3.66f, 0.5f, 0.38f, 0.03f, 0xFF3A3A44); m.box(-19.0f, 2.2f, -3.63f, 0.43f, 0.31f, 0.02f, 0xFFE9C98A); m.sphere(-19.1f, 2.12f, -3.61f, 0.2f, 0.12f, 0.01f, 6, 4, 0xFF5E8AB8);
        m.cyl(-15.9f, 0, -3.1f, 0.3f, 0.22f, 0.5f, 10, 0xFFC96A4A); m.sphere(-15.9f, 1.05f, -3.1f, 0.5f, 0.6f, 0.45f, 8, 6, 0xFF3F8F55); m.sphere(-15.75f, 1.6f, -3.05f, 0.3f, 0.35f, 0.3f, 7, 5, 0xFF4E9A52);
        m.box(-15.75f, 0.3f, 2.9f, 0.35f, 0.3f, 0.7f, 0xFF8A6A4A); m.box(-15.75f, 0.62f, 2.9f, 0.38f, 0.03f, 0.74f, 0xFF6E4E32); int[] sh = { 0xFFE2574C, 0xFF3B6FD9, 0xFFF2F2F2 }; for (int k = 0; k < 3; k++) m.box(-15.72f, 0.72f, 2.42f + k * 0.48f, 0.26f, 0.08f, 0.14f, sh[k]);
        m.cyl(-22.5f, 0, 2.8f, 0.22f, 0.26f, 0.7f, 10, 0xFF55606B); m.cyl(-22.45f, 0.3f, 2.75f, 0.03f, 0.03f, 1.0f, 5, 0xFFE2574C); m.cyl(-22.58f, 0.3f, 2.85f, 0.03f, 0.03f, 0.9f, 5, 0xFF3B6FD9);
        m.box(-16.05f, 1.5f, 0.16f, 0.78f, 1.5f, 0.04f, 0xFF6B3F2A); m.sphere(-16.7f, 1.5f, 0.24f, 0.07f, 0.07f, 0.07f, 6, 4, 0xFFE8C660); m.sphere(-16.7f, 1.5f, 0.08f, 0.07f, 0.07f, 0.07f, 6, 4, 0xFFE8C660);   // the front door, standing open into the hallway
        for (int sd = -1; sd <= 1; sd += 2) m.box(-15.2f, 1.5f, 1.0f + sd * 0.84f, 0.13f, 1.5f, 0.05f, 0xFFF6F2EA); m.box(-15.2f, 3.04f, 1.0f, 0.13f, 0.06f, 0.89f, 0xFFF6F2EA);
        // living room
        m.disc(-10, 0.02f, 0.4f, 3.0f, 2.0f, 28, 0xFF7A3340); m.disc(-10, 0.03f, 0.4f, 2.4f, 1.5f, 28, 0xFF94485A);
        m.box(-10, 0.45f, -2.3f, 1.45f, 0.25f, 0.85f, 0xFF7A3E45); m.box(-10, 1.25f, -3.0f, 1.45f, 0.65f, 0.2f, 0xFF7A3E45); for (int sd = -1; sd <= 1; sd += 2) { m.box(-10 + sd * 1.55f, 0.75f, -2.3f, 0.22f, 0.55f, 0.85f, 0xFF6A3039); m.sphere(-10 + sd * 0.8f, 0.95f, -2.75f, 0.42f, 0.36f, 0.2f, 10, 6, sd < 0 ? 0xFFE8C660 : 0xFF5E8AB8); }
        m.cyl(-7.4f, 0, -2.9f, 0.3f, 0.26f, 0.06f, 12, 0xFF2B2B33); m.cyl(-7.4f, 0, -2.9f, 0.04f, 0.04f, 2.6f, 6, 0xFF2B2B33); l.cyl(-7.4f, 2.5f, -2.9f, 0.5f, 0.3f, 0.6f, 14, 0xFFFFFFFF); pl.disc(-7.9f, 0.05f, -1.6f, 3.2f, 2.4f, 20, 0xFFFFD890);
        m.box(-13.2f, 1.6f, -3.4f, 1.2f, 1.6f, 0.3f, 0xFF6E4E32); int[] bc = { 0xFFE2574C, 0xFF3B6FD9, 0xFFF2C14E, 0xFF3FAE6A, 0xFF8E5BD0, 0xFFE8E0D0 }; for (int r = 0; r < 4; r++) { m.box(-13.2f, 0.45f + r * 0.75f, -3.36f, 1.12f, 0.03f, 0.3f, 0xFF8A6A4A); for (int k = 0; k < 9; k++) m.box(-14.15f + k * 0.235f, 0.74f + r * 0.75f + (k % 3) * 0.02f, -3.3f, 0.09f, 0.24f + (k % 3) * 0.02f, 0.18f, bc[(k + r * 2) % 6]); }
        w.box(-10, 3.0f, -3.68f, 1.3f, 0.9f, 0.03f, 0xFFFFFFFF); m.box(-10, 3.0f, -3.66f, 1.42f, 0.06f, 0.04f, 0xFFF6F2EA); m.box(-10, 3.0f, -3.66f, 0.05f, 1.0f, 0.04f, 0xFFF6F2EA); for (int sd = -1; sd <= 1; sd += 2) { m.box(-10 + sd * 1.4f, 3.0f, -3.66f, 0.07f, 1.0f, 0.05f, 0xFFF6F2EA); m.box(-10, 3.0f + sd * 0.95f, -3.66f, 1.45f, 0.07f, 0.05f, 0xFFF6F2EA); m.box(-10 + sd * 1.8f, 2.8f, -3.6f, 0.28f, 1.25f, 0.05f, 0xFFC96A5A); }
        m.box(-6.3f, 2.9f, -3.66f, 0.55f, 0.4f, 0.03f, 0xFF3A3A44); m.box(-6.3f, 2.9f, -3.63f, 0.47f, 0.32f, 0.02f, 0xFF8FB8D8); m.box(-6.3f, 0.45f, -3.2f, 0.9f, 0.45f, 0.4f, 0xFF8A6A4A); m.cyl(-6.3f, 0.9f, -3.2f, 0.16f, 0.1f, 0.3f, 10, 0xFF3F8FD6); m.sphere(-6.3f, 1.45f, -3.2f, 0.34f, 0.3f, 0.3f, 8, 6, 0xFF4E9A52);
        // kitchen
        m.box(0.6f, 0.55f, -3.1f, 3.6f, 0.55f, 0.6f, 0xFF5E7A8A); m.box(0.6f, 1.13f, -3.1f, 3.7f, 0.04f, 0.65f, 0xFFEDE8DE); for (int k = 0; k < 6; k++) { m.box(-2.4f + k * 1.2f, 0.55f, -2.49f, 0.5f, 0.42f, 0.02f, 0xFF6E8A9A); m.sphere(-2.4f + k * 1.2f, 0.85f, -2.46f, 0.05f, 0.05f, 0.03f, 6, 4, 0xFFE8E8EE); }
        m.box(1.5f, 1.18f, -3.1f, 0.75f, 0.02f, 0.5f, 0xFF2A2A30); m.cyl(1.5f, 1.2f, -2.9f, 0.38f, 0.4f, 0.4f, 16, 0xFFD0473A); m.cyl(1.5f, 1.6f, -2.9f, 0.42f, 0.42f, 0.04f, 16, 0xFFB03A30); m.seg(1.85f, 1.45f, -2.9f, 2.35f, 1.5f, -2.9f, 0.04f, 0xFF2A2A30); m.cyl(0.9f, 1.2f, -3.3f, 0.2f, 0.2f, 0.25f, 12, 0xFFB8B8C0);
        m.box(-3.9f, 1.5f, -3.1f, 0.75f, 1.5f, 0.6f, 0xFFE8ECEF); m.box(-3.9f, 1.95f, -2.49f, 0.73f, 0.01f, 0.01f, 0xFFB8BEC4); m.box(-3.3f, 2.4f, -2.47f, 0.03f, 0.3f, 0.03f, 0xFF9AA2AA); m.box(-3.3f, 1.2f, -2.47f, 0.03f, 0.45f, 0.03f, 0xFF9AA2AA);
        m.box(-0.6f, 3.4f, -3.4f, 2.3f, 0.55f, 0.32f, 0xFF7C96A6); for (int k = 0; k < 4; k++) m.box(-2.3f + k * 1.15f, 3.4f, -3.07f, 0.5f, 0.47f, 0.01f, 0xFF8AA4B4);
        w.box(3.3f, 3.0f, -3.68f, 0.9f, 0.75f, 0.03f, 0xFFFFFFFF); for (int sd = -1; sd <= 1; sd += 2) { m.box(3.3f + sd * 0.95f, 3.0f, -3.66f, 0.06f, 0.85f, 0.05f, 0xFFF6F2EA); m.box(3.3f, 3.0f + sd * 0.8f, -3.66f, 1.0f, 0.06f, 0.05f, 0xFFF6F2EA); } m.box(3.3f, 3.0f, -3.66f, 0.04f, 0.8f, 0.04f, 0xFFF6F2EA);
        m.box(0, 4.3f, 0.2f, 0.015f, 0.5f, 0.015f, 0xFF2B2B33); l.cyl(0, 3.3f, 0.2f, 0.55f, 0.12f, 0.5f, 14, 0xFFFFFFFF); pl.disc(0, 0.05f, 0.2f, 3.0f, 2.4f, 20, 0xFFFFD890);
        m.cyl(3.6f, 0, 1.4f, 0.5f, 0.45f, 0.08f, 12, 0xFF6E4E32); m.cyl(3.6f, 0, 1.4f, 0.08f, 0.08f, 1.0f, 8, 0xFF6E4E32); m.cyl(3.6f, 1.0f, 1.4f, 1.0f, 1.0f, 0.08f, 20, 0xFF9A7A52); m.cyl(3.6f, 1.08f, 1.4f, 0.28f, 0.2f, 0.14f, 12, 0xFFF4F1EA); for (int k = 0; k < 3; k++) m.sphere(3.5f + k * 0.11f, 1.26f, 1.4f + (k % 2) * 0.1f, 0.1f, 0.1f, 0.1f, 6, 4, k == 1 ? 0xFFF2C14E : 0xFFE2574C);
        // bedroom
        m.disc(10.5f, 0.02f, 1.0f, 2.6f, 1.5f, 24, 0xFF5A6AB0);
        m.box(11.2f, 0.3f, -2.1f, 2.2f, 0.3f, 1.45f, 0xFF6E4E32); m.box(11.2f, 0.72f, -2.1f, 2.1f, 0.14f, 1.38f, 0xFFF4F1EA); m.box(12.2f, 0.9f, -2.1f, 1.15f, 0.06f, 1.42f, 0xFF6C7BD9); m.box(8.95f, 1.1f, -2.1f, 0.1f, 0.85f, 1.5f, 0xFF5E3E26); m.sphere(9.7f, 0.98f, -2.1f, 0.5f, 0.16f, 0.9f, 10, 5, 0xFFFFFFFF);
        m.box(7.0f, 1.8f, -3.3f, 1.1f, 1.8f, 0.42f, 0xFF8A6A4A); m.box(7.0f, 1.8f, -2.87f, 0.02f, 1.7f, 0.01f, 0xFF5E4326); for (int sd = -1; sd <= 1; sd += 2) m.sphere(7.0f + sd * 0.14f, 1.8f, -2.85f, 0.05f, 0.05f, 0.03f, 6, 4, 0xFFE8C660);
        m.box(14.2f, 0.45f, -3.1f, 0.6f, 0.45f, 0.5f, 0xFF8A6A4A); m.cyl(14.2f, 0.9f, -3.1f, 0.14f, 0.1f, 0.4f, 10, 0xFFB8B8C0); l.cyl(14.2f, 1.3f, -3.1f, 0.36f, 0.22f, 0.42f, 12, 0xFFFFFFFF); pl.disc(13.4f, 0.05f, -1.8f, 2.6f, 2.2f, 20, 0xFFFFD890);
        w.box(11.6f, 3.0f, -3.68f, 1.2f, 0.85f, 0.03f, 0xFFFFFFFF); for (int sd = -1; sd <= 1; sd += 2) { m.box(11.6f + sd * 1.28f, 3.0f, -3.66f, 0.07f, 0.95f, 0.05f, 0xFFF6F2EA); m.box(11.6f, 3.0f + sd * 0.9f, -3.66f, 1.33f, 0.07f, 0.05f, 0xFFF6F2EA); m.box(11.6f + sd * 1.7f, 2.8f, -3.6f, 0.26f, 1.2f, 0.05f, 0xFF7C8AD0); } m.box(11.6f, 3.0f, -3.66f, 0.05f, 0.9f, 0.04f, 0xFFF6F2EA);
        // Christmas indoors: a tree by the sofa, presents, lights along the wall
        x.tree(-6.4f, 0.6f, 0.62f, 0xFF2A7A4A); int[] orn = { 0xFFE2574C, 0xFFF2C14E, 0xFF4C8BE2, 0xFFE98AC0, 0xFFFFFFFF }; for (int k = 0; k < 3; k++) for (int j = 0; j < 7; j++) { double a = j * 0.9 + k; float f = 0.2f + 0.5f * ((j * 5 % 7) / 7f), R = (1.35f - 0.33f * k) * 0.62f * (1 - f) + 0.03f; x.sphere(-6.4f + (float) Math.cos(a) * R, (0.9f + k) * 0.62f + f * 1.7f * 0.62f, 0.6f + (float) Math.sin(a) * R, 0.07f, 0.07f, 0.07f, 6, 4, orn[(j + k) % 5]); }
        x.sphere(-6.4f, 2.92f, 0.6f, 0.14f, 0.14f, 0.06f, 8, 5, 0xFFFFE066); x.box(-7.2f, 0.2f, 1.2f, 0.2f, 0.2f, 0.2f, 0xFFE2574C); x.box(-5.8f, 0.16f, 1.4f, 0.24f, 0.16f, 0.18f, 0xFF4C8BE2); x.box(-6.5f, 0.14f, 1.7f, 0.16f, 0.14f, 0.16f, 0xFF8E5BD0);
        for (int k = 0; k <= 60; k++) x.sphere(-14.8f + k * 0.49f, 4.4f - 0.14f * (float) Math.abs(Math.sin(k * Math.PI / 6)), -3.66f, 0.07f, 0.07f, 0.05f, 5, 3, orn[k % 4]);
        inStat = m.upload(); inWin = w.upload(); inLights = l.upload(); inPools = pl.upload(); inXmas = x.upload();
    }
    private Mesh scarf(int col, int tip) { Mesh m = new Mesh(); m.cyl(0, 0.9f, 0, 1.01f, 1.0f, 0.14f, 18, col); for (int sd = -1; sd <= 1; sd += 2) { m.seg(sd * 0.3f, 0.95f, 0.95f, sd * 0.36f, 0.4f, 0.9f, 0.09f, col); m.sphere(sd * 0.36f, 0.36f, 0.9f, 0.11f, 0.08f, 0.09f, 6, 4, tip); } return m.upload(); }
    private Mesh tophat(int crown, int brim, int band, int buckle, boolean stripes) { Mesh m = new Mesh(); m.cyl(0, -0.08f, 0, 0.78f, 0.78f, 0.07f, 18, brim); m.cyl(0, -0.02f, 0, 0.44f, 0.48f, 0.78f, 18, crown); m.cyl(0, -0.01f, 0, 0.46f, 0.47f, 0.17f, 18, band);
        if (stripes) for (int k = 0; k < 9; k++) { double a = k * Math.PI * 2 / 9; m.seg((float) Math.cos(a) * 0.455f, 0.18f, (float) Math.sin(a) * 0.455f, (float) Math.cos(a) * 0.485f, 0.76f, (float) Math.sin(a) * 0.485f, 0.05f, 0xFFD0372F); }
        if (stripes) for (int k = 0; k < 8; k++) { double a = k * Math.PI / 4 + 0.3; m.sphere((float) Math.cos(a) * 0.475f, 0.075f, (float) Math.sin(a) * 0.475f, 0.045f, 0.045f, 0.03f, 5, 3, 0xFFFFFFFF); }
        if (buckle != 0) m.box(0, 0.075f, 0.475f, 0.1f, 0.09f, 0.02f, buckle); return m.upload(); }
    /** What Muse, the friends and the dogs wear for each festival. */
    private void buildDress() {
        int F = 0; Mesh m;
        hatF[FaceView.F_CHRISTMAS] = santa; wearF[FaceView.F_CHRISTMAS] = scarf(0xFF2E8A4A, 0xFFD0372F);
        m = new Mesh(); m.cyl(0, -0.05f, 0, 0.42f, 0, 1.1f, 16, 0xFF7A4FD0); for (int k = 0; k < 14; k++) { double a = k * 1.9; float h = 0.06f + k * 0.065f, r = 0.42f * (1 - h / 1.1f) + 0.02f; m.sphere((float) Math.cos(a) * r, h - 0.05f, (float) Math.sin(a) * r, 0.06f, 0.06f, 0.06f, 5, 3, k % 2 == 0 ? 0xFFF2C14E : 0xFFFFFFFF); } m.sphere(0, 1.08f, 0, 0.13f, 0.13f, 0.13f, 8, 5, 0xFFF2C14E); for (int k = 0; k < 12; k++) { double a = k * Math.PI / 6; m.sphere((float) Math.cos(a) * 0.43f, -0.04f, (float) Math.sin(a) * 0.43f, 0.07f, 0.07f, 0.07f, 5, 3, 0xFFF2C14E); }
        hatF[FaceView.F_NEWYEAR] = m.upload(); wearF[FaceView.F_NEWYEAR] = scarf(0xFFF2C14E, 0xFF7A4FD0);
        m = new Mesh(); m.cyl(0, -0.12f, 0, 0.57f, 0.55f, 0.1f, 16, 0xFFF08AA8); for (int sd = -1; sd <= 1; sd += 2) { m.seg(sd * 0.3f, -0.05f, 0, sd * 0.42f, 0.62f, 0, 0.03f, 0xFFF08AA8); for (int q = -1; q <= 1; q += 2) m.sphere(sd * 0.42f + q * 0.09f, 0.74f, 0, 0.12f, 0.12f, 0.08f, 8, 5, 0xFFE0304A); m.cyl(sd * 0.42f, 0.5f, 0, 0.0f, 0.2f, 0.22f, 4, 0xFFE0304A); }
        hatF[FaceView.F_VALENTINE] = m.upload(); wearF[FaceView.F_VALENTINE] = scarf(0xFFE0304A, 0xFFF8C0D0);
        hatF[FaceView.F_STPATRICK] = tophat(0xFF2E9A4A, 0xFF2E9A4A, 0xFF1E2A22, 0xFFF2C14E, false); wearF[FaceView.F_STPATRICK] = scarf(0xFF2E9A4A, 0xFFF2C14E);
        m = new Mesh(); int[] hc = { 0xFFE83A7A, 0xFFF2C14E, 0xFF3FAEE0, 0xFF58C060, 0xFF9A5AE0, 0xFFF07A2E }; java.util.Random hr = new java.util.Random(5); for (int k = 0; k < 26; k++) { double a = hr.nextDouble() * Math.PI * 2, e = -0.5 + hr.nextDouble() * 1.4; float r = 1.0f * (float) Math.cos(e) + 0.02f, sz = 0.13f + hr.nextFloat() * 0.12f; m.sphere((float) Math.cos(a) * r, 1.25f + (float) Math.sin(e) * 0.98f, (float) Math.sin(a) * r, sz, sz, sz, 6, 4, hc[k % 6]); }
        wearF[FaceView.F_HOLI] = m.upload();
        m = new Mesh(); for (int sd = -1; sd <= 1; sd += 2) { m.sphere(sd * 0.26f, 0.5f, 0, 0.15f, 0.62f, 0.1f, 8, 6, 0xFFFFFFFF); m.sphere(sd * 0.26f, 0.5f, 0.07f, 0.08f, 0.46f, 0.05f, 8, 6, 0xFFF4A8C0); }
        hatF[FaceView.F_EASTER] = m.upload(); wearF[FaceView.F_EASTER] = scarf(0xFFB8E0A0, 0xFFF4A8C0);
        hatF[FaceView.F_NEPALI_NEW_YEAR] = topi; wearF[FaceView.F_NEPALI_NEW_YEAR] = scarf(0xFFFFFFFF, 0xFFFFFFFF);
        hatF[FaceView.F_JULY4] = tophat(0xFFFFFFFF, 0xFFD0372F, 0xFF2A4AA0, 0, true); wearF[FaceView.F_JULY4] = scarf(0xFF2A4AA0, 0xFFD0372F);
        m = new Mesh(); m.cyl(0, 0.38f, 0, 1.05f, 0.92f, 1.3f, 18, 0xFFD0202A); m.cyl(0, 0.38f, 0, 1.065f, 1.055f, 0.12f, 18, 0xFFF2C14E); m.seg(-0.95f, 0.8f, 0.4f, 0.72f, 1.98f, 0.55f, 0.12f, 0xFFF2C14E); for (int k = 0; k < 16; k++) { double a = k * Math.PI / 8; m.sphere((float) Math.cos(a) * 1.0f, 1.05f, (float) Math.sin(a) * 1.0f, 0.05f, 0.05f, 0.05f, 5, 3, 0xFFF2C14E); }
        wearF[FaceView.F_TEEJ] = m.upload(); m = new Mesh(); m.cyl(0, -0.1f, 0, 0.58f, 0.3f, 0.36f, 16, 0xFFD0202A); m.cyl(0, -0.1f, 0, 0.6f, 0.59f, 0.07f, 16, 0xFFF2C14E); m.sphere(0, -0.42f, 0.97f, 0.06f, 0.07f, 0.03f, 6, 4, 0xFFD0202A); hatF[FaceView.F_TEEJ] = m.upload();
        hatF[FaceView.F_DASHAIN] = topi; m = new Mesh(); m.cyl(0, 0.9f, 0, 1.01f, 1.0f, 0.1f, 18, 0xFFD0202A); for (int k = 0; k < 7; k++) m.seg(-0.3f + k * 0.1f, 2.2f, 0.2f, -0.34f + k * 0.11f, 2.72f + (k % 2) * 0.1f, 0.12f, 0.025f, 0xFFE8D04A); wearF[FaceView.F_DASHAIN] = m.upload();   // jamara tucked behind the topi
        m = new Mesh(); m.cyl(0, -0.08f, 0, 0.85f, 0.85f, 0.06f, 18, 0xFF22202A); m.cyl(0, -0.02f, 0, 0.48f, 0, 1.25f, 16, 0xFF2A2634); m.cyl(0, -0.01f, 0, 0.5f, 0.44f, 0.16f, 16, 0xFFF07A1E); m.box(0, 0.07f, 0.48f, 0.09f, 0.08f, 0.02f, 0xFFF2C14E);
        hatF[FaceView.F_HALLOWEEN] = m.upload(); wearF[FaceView.F_HALLOWEEN] = scarf(0xFFF07A1E, 0xFF2A2634);
        hatF[FaceView.F_TIHAR] = topi; m = new Mesh(); for (int k = 0; k < 30; k++) { double a = k * Math.PI / 15; float dip = (float) Math.max(0, Math.sin(a)) * 0.38f; m.sphere((float) Math.cos(a) * 1.03f, 1.0f - dip, (float) Math.sin(a) * (1.03f - dip * 0.15f), 0.11f, 0.11f, 0.11f, 6, 4, k % 2 == 0 ? 0xFFF59A1E : 0xFFF7C63A); } wearF[FaceView.F_TIHAR] = m.upload();
        hatF[FaceView.F_THANKSGIVING] = tophat(0xFF2A2420, 0xFF2A2420, 0xFF8A5A2E, 0xFFF2C14E, false); wearF[FaceView.F_THANKSGIVING] = scarf(0xFFC8742E, 0xFF8A3A1E);
        hatF[FaceView.F_MAGHE] = topi; wearF[FaceView.F_MAGHE] = scarf(0xFFE8A02E, 0xFFD0372F);
        wearF[FaceView.F_BUDDHA] = khata;
    }
    private Mesh car(int col) { Mesh m = new Mesh(); m.box(0, 0.5f, 0, 1.25f, 0.27f, 0.6f, col); m.box(-0.1f, 0.98f, 0, 0.68f, 0.23f, 0.52f, 0xFFBFD8EE); m.box(-0.1f, 1.22f, 0, 0.7f, 0.03f, 0.54f, col);
        for (int sx = -1; sx <= 1; sx += 2) for (int sz = -1; sz <= 1; sz += 2) { m.sphere(sx * 0.75f, 0.27f, sz * 0.6f, 0.27f, 0.27f, 0.11f, 10, 6, 0xFF22222A); m.sphere(sx * 0.75f, 0.27f, sz * 0.68f, 0.12f, 0.12f, 0.05f, 8, 4, 0xFFC8C8D0); }
        m.box(1.25f, 0.55f, 0.38f, 0.03f, 0.08f, 0.13f, 0xFFFFF3B0); m.box(1.25f, 0.55f, -0.38f, 0.03f, 0.08f, 0.13f, 0xFFFFF3B0); m.box(-1.25f, 0.55f, 0.38f, 0.03f, 0.07f, 0.13f, 0xFFE03A30); m.box(-1.25f, 0.55f, -0.38f, 0.03f, 0.07f, 0.13f, 0xFFE03A30); return m.upload(); }

    // ---------------------------------------------------------------- drawing
    private float[] put(Mesh m, float[] parent, float r, float g, float b, boolean shadow) { if (dn >= CAP) dn = CAP - 1; dMesh[dn] = m; System.arraycopy(parent, 0, dMat[dn], 0, 16); dTint[dn][0] = r; dTint[dn][1] = g; dTint[dn][2] = b; dShadow[dn] = shadow; return dMat[dn++]; }
    private void bind(int vbo) { GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo); GLES20.glVertexAttribPointer(0, 3, GLES20.GL_FLOAT, false, 36, 0); GLES20.glVertexAttribPointer(1, 3, GLES20.GL_FLOAT, false, 36, 12); GLES20.glVertexAttribPointer(2, 3, GLES20.GL_FLOAT, false, 36, 24); }
    private void draw(Mesh m, float[] model, float r, float g, float b, float unlit, int mode) {
        Matrix.multiplyMM(mvp, 0, vp, 0, model, 0); GLES20.glUniformMatrix4fv(uMVP, 1, false, mvp, 0); GLES20.glUniformMatrix4fv(uModel, 1, false, model, 0); GLES20.glUniform3f(uTint, r, g, b); GLES20.glUniform1f(uUnlit, unlit);
        bind(m.vbo); GLES20.glDrawArrays(mode, 0, m.count);
    }
    private void shadow(Mesh m, float[] model) { Matrix.multiplyMM(tmp, 0, shadowM, 0, model, 0); Matrix.multiplyMM(mvp, 0, vp, 0, tmp, 0); GLES20.glUniformMatrix4fv(uMVP, 1, false, mvp, 0); GLES20.glUniformMatrix4fv(uModel, 1, false, tmp, 0); bind(m.vbo); GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, m.count); }

    /** Muse (or a small friend): feet at y, facing headDeg (0 = towards +z). */
    private void museDraw(float x, float y, float z, float headDeg, float sc, float walk, boolean sit, float tiltX, float wave, float open, int hat, float tr, float tg, float tb, float t, int wear) {
        float[] b = put(museBody, ident, tr, tg, tb, true); Matrix.translateM(b, 0, x, y, z); Matrix.rotateM(b, 0, headDeg, 0, 1, 0); Matrix.rotateM(b, 0, tiltX, 1, 0, 0); Matrix.scaleM(b, 0, sc, sc, sc);
        for (int s = -1; s <= 1; s += 2) {
            float[] l = put(museLeg, b, tr, tg, tb, true); Matrix.translateM(l, 0, s * 0.34f, 0.66f, sit ? 0.25f : 0); Matrix.rotateM(l, 0, sit ? -78 + s * walk * 14 : s * walk * 38, 1, 0, 0);
            float[] a = put(museArm, b, tr, tg, tb, true); Matrix.translateM(a, 0, s * 0.93f, 1.6f, 0.12f);
            if (wave > 0 && (s > 0 || wave > 1.5f)) Matrix.rotateM(a, 0, s * (150 + (float) Math.sin(t * 9 + s) * 24), 0, 0, 1); else { Matrix.rotateM(a, 0, -s * walk * 34 - (sit ? 30 : 0), 1, 0, 0); Matrix.rotateM(a, 0, s * 14, 0, 0, 1); }
        }
        float[] m = put(mouth, b, 1, 1, 1, false); Matrix.translateM(m, 0, 0, 1.23f, 1.0f); Matrix.scaleM(m, 0, 1f + open * 0.3f, 0.6f + open * 2.6f, 1);
        Mesh wm = wear == 1 ? wearFriend : wearMuse; if (wm != null) put(wm, b, 1, 1, 1, true);
        if (hat != 0 && curHat != null) { float[] h = put(curHat, b, 1, 1, 1, true); Matrix.translateM(h, 0, 0, 2.27f, 0); if (hatTilt) Matrix.rotateM(h, 0, -10, 0, 0, 1); }
    }
    private void dogDraw(int i, float x, float z, float headDeg, boolean run, float t, boolean hat, float belly) {
        float c = i == 0 ? 0.72f : 0.94f, g = i == 0 ? 0.45f : 0.87f, bl = i == 0 ? 0.18f : 0.71f, bob = run ? Math.abs((float) Math.sin(t * 11)) * 0.07f : (float) Math.sin(t * 5) * 0.012f;
        float[] b = put(dogBody[i], ident, 1, 1, 1, true); Matrix.translateM(b, 0, x, bob + dogHop[i], z); Matrix.rotateM(b, 0, headDeg, 0, 1, 0); if (dogHop[i] > 0.02f) Matrix.rotateM(b, 0, dogHop[i] * 40, 0, 0, 1); float sc = i == 0 ? 1.05f : 0.98f; Matrix.scaleM(b, 0, sc, sc, sc);
        if (belly > 0.01f) { Matrix.translateM(b, 0, 0, 0.6f + 0.1f * belly, 0); Matrix.rotateM(b, 0, belly * (180 + (float) Math.sin(t * 5) * 18), 1, 0, 0); Matrix.translateM(b, 0, 0, -0.6f, 0); }
        if (!run && belly < 0.5f && !playing) { Matrix.translateM(b, 0, -0.4f, 0.3f, 0); Matrix.rotateM(b, 0, 24, 0, 0, 1); Matrix.translateM(b, 0, 0.4f, -0.42f, 0); }
        for (int k = 0; k < 4; k++) { float[] l = put(dogLeg, b, c, g, bl, true); boolean front = k < 2; Matrix.translateM(l, 0, front ? 0.36f : -0.36f, 0.46f, (k % 2 == 0 ? 0.15f : -0.15f)); float sw = belly > 0.5f ? (float) Math.sin(t * 8 + k * 1.7f) * 30 + (front ? -28 : 28) : run ? (float) Math.sin(t * 11 + (k == 0 || k == 3 ? 0 : Math.PI)) * 34 : front ? -24 : 62; Matrix.rotateM(l, 0, sw, 0, 0, 1); }
        float[] tl = put(dogTail[i], b, 1, 1, 1, true); Matrix.translateM(tl, 0, -0.52f, 0.7f, 0); Matrix.rotateM(tl, 0, (float) Math.sin(t * (run ? 9 : 13)) * 34, 0, 1, 0); Matrix.rotateM(tl, 0, run ? -18 : -40, 0, 0, 1);
        if (hat && curHat != null) { float[] h = put(curHat, b, 1, 1, 1, false); Matrix.translateM(h, 0, 0.7f, 1.2f, 0); Matrix.scaleM(h, 0, 0.36f, 0.36f, 0.36f); }
    }

    private static float turn(float from, float to, float k) { float d = ((to - from) % 360 + 540) % 360 - 180; return from + d * Math.min(1f, k); }
    private boolean blocked(float ax, float az, float bx, float bz, float cx, float cz, float r) { float vx = bx - ax, vz = bz - az, l2 = vx * vx + vz * vz; if (l2 < 0.01f) return false; float f = Math.max(0, Math.min(1, ((cx - ax) * vx + (cz - az) * vz) / l2)), px = ax + vx * f - cx, pz = az + vz * f - cz; return px * px + pz * pz < r * r; }
    private void teleportPets() { for (int i = 0; i < 2; i++) { dx[i] = mx + (i == 0 ? -1.2f : 1.2f); dz[i] = mz + 0.8f; fx[i] = mx + (i == 0 ? -1.8f : 1.8f); fz[i] = mz + 0.2f; } tx = mx; tz = mz; }
    /** Walk to a place and do its activity; going between indoors and outdoors passes through the front door. */
    private void go(int type) {
        boolean indoor = type >= T_READ && type <= T_INDANCE;
        if (indoor != inside) { pending = type; if (inside) routeIn(T_IDLE, HALL_X, 0.9f); else { routeOut(T_HOME); path[pathN - 1][1] = -6.1f; } actv = T_IDLE; return; }
        pending = -1; if (inside) routeIn(type, WP[type][0], WP[type][1]); else routeOut(type);
    }
    private void routeIn(int type, float gx, float gz) {                // indoors: along the open front of the rooms, then in to the spot
        actv = type; pathN = 0; pathI = 0; arrived = false; actvFrom = type;
        if (Math.abs(gx - mx) > 1.5f) { path[pathN][0] = mx; path[pathN++][1] = 0.9f; path[pathN][0] = gx; path[pathN++][1] = 0.9f; }
        path[pathN][0] = gx; path[pathN++][1] = gz;
    }
    private void routeOut(int type) {
        float gx = WP[type][0], gz = WP[type][1]; if (type == T_STROLL) { strollFlip = !strollFlip; gx = strollFlip ? -18 : 17; }
        if (type == T_IDLE) { gx = -3 + rnd.nextFloat() * 6; gz = 2 + rnd.nextFloat() * 3.5f; }
        actv = type; pathN = 0; pathI = 0; arrived = false;
        boolean a = mz > 7.6f, b = gz > 7.6f;
        if (a != b) { path[pathN][0] = 0; path[pathN++][1] = 8.5f; path[pathN][0] = 0; path[pathN++][1] = 4.5f; if (b) { float[] sw = path[0]; path[0] = path[1]; path[1] = sw; } }
        else if (!b) { boolean hit = (type != T_FISH && actvFrom != T_FISH && blocked(mx, mz, gx, gz, -13, 3, 6.2f)) || blocked(mx, mz, gx, gz, 2, -6, 3.2f) || (type != T_HOME && actvFrom != T_HOME && blocked(mx, mz, gx, gz, -9, -10, 5.6f)) || (type != T_SIT && actvFrom != T_SIT && blocked(mx, mz, gx, gz, 6, 1.9f, 1.7f)); if (hit) { path[pathN][0] = 0; path[pathN++][1] = 4.5f; } }
        path[pathN][0] = gx; path[pathN++][1] = gz; actvFrom = type;
    }
    private int actvFrom = T_IDLE;
    // petting: the dogs come to the front, roll onto their backs and wriggle while the camera moves in on them
    private volatile long petUntil; private float petK; private final float[] belly = new float[2];
    void pet(long ms) { petUntil = Math.max(petUntil, clk() + ms); }
    // a slide show of every place in the world, 10 seconds each
    private static final int[] TOUR = { T_HOME, T_DANCE, T_IDLE, T_SIT, T_SWING, T_FISH, T_STROLL, T_READ, T_COOK, T_SLEEP };
    private static final String[] TOUR_NAMES = { "Home", "The festival square", "The park", "The bench", "The swing", "The pond and dock", "The street", "Living room", "Kitchen", "Bedroom" };
    private volatile long tourAt; private int tourIdx = -1;
    void tour() { tourIdx = -1; tourAt = clk(); }
    // the 42 landmarks, one at a time on an empty lawn, 10 seconds each
    private volatile long lmAt; private int lmIdx = -1; private Mesh lmMesh;
    void tourStop() { tourAt = 0; lmAt = 0; lmIdx = -1; face.setHudLabel(""); }
    void landmarkTour(boolean on) { lmIdx = -1; lmAt = on ? clk() : 0; }
    private void pick(boolean day, boolean rain, boolean snow) {
        int hr = Calendar.getInstance().get(Calendar.HOUR_OF_DAY); if ((hr >= 23 || hr < 6) && actv != T_SLEEP) { go(T_SLEEP); return; }
        if (curFest == FaceView.F_BUDDHA && actv != T_KORA && rnd.nextInt(100) < 55) { go(T_KORA); return; }
        int[] opts = !day ? new int[] { T_READ, T_COOK, T_SHELF, T_INDANCE, T_READ, T_STROLL, T_DANCE, T_SIT } : rain ? new int[] { T_READ, T_COOK, T_SHELF, T_INDANCE, T_STROLL, T_IDLE }
            : new int[] { T_STROLL, T_SWING, T_FISH, T_SIT, T_DANCE, T_IDLE, T_HOME, T_STROLL, T_READ, T_COOK, T_SLEEP, T_SHELF };
        int n; do { n = opts[rnd.nextInt(opts.length)]; } while (n == actv && n != T_STROLL && n != T_IDLE); go(n);
    }

    @Override public void onDrawFrame(GL10 gl) {
        long now = clk(); float t = ((now - t0) % 65536000L) / 1000f,   // wraps every 18 h so the float keeps millisecond steps however long the app runs
             dt = last == 0 ? 0.03f : Math.min(0.1f, (now - last) / 1000f); last = now;
        if (face.envBlank()) { GLES20.glClearColor(0, 0, 0, 1); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT); try { Thread.sleep(250); } catch (InterruptedException e) { } return; }
        boolean day = face.envDay(), rain = face.envRain(), snow = face.envSnow(), clear = face.envClear(); int st = face.envState(), fest = face.festival();
        boolean xm = fest == FaceView.F_CHRISTMAS, np = fest == FaceView.F_HOLI || fest == FaceView.F_NEPALI_NEW_YEAR || fest == FaceView.F_TEEJ || fest == FaceView.F_DASHAIN || fest == FaceView.F_TIHAR || fest == FaceView.F_MAGHE || fest == FaceView.F_BUDDHA;
        boolean bjF = fest == FaceView.F_BUDDHA; boolean partyOn = fest != FaceView.F_NONE; int hat = curHat != null ? 1 : 0;
        if (fest != curFest) { curFest = fest; monNew = true; if (bjF) go(T_KORA); }
        if (monNew && lmAt == 0) { monNew = false; boolean mnp = monNepal = !monNepal; int n; do { n = rnd.nextInt(21); } while (n == monLast[mnp ? 1 : 0] || (bjF && mnp && n == 1)); monLast[mnp ? 1 : 0] = n;   // one from the US, then one from Nepal, in turn; never the same one twice running if (monForce >= 0) { n = monForce % 21; mnp = monForce >= 21; monForce = -1; } monIdx = n;   // a different monument every time we come outside
            if (mon != null) mon.free(); mon = Landmarks3D.build(mnp, n); Matrix.setIdentityM(monM, 0); Matrix.translateM(monM, 0, 6f, 0.04f, -22f); Matrix.scaleM(monM, 0, 1.2f, 1.2f, 1.2f); monName = (mnp ? Landmarks.NEPAL_NAMES : Landmarks.US_NAMES)[n]; Log.i("MuseNative", "monument: " + monName + (mnp ? " (Nepal)" : " (US)")); monShowUntil = now + 16000; monNext = now + 150000; }
        curHat = hatF[fest]; hatTilt = xm; wearMuse = wearF[fest]; wearFriend = bjF ? robe : wearF[fest];
        act += ((st == FaceView.LIVE || st == FaceView.CONNECTING ? 1f : 0f) - act) * Math.min(1f, dt * 5f);
        // ---- Muse: walk the path, then do the thing
        int g = face.takeGo(); if (g >= 0 && g < MAP2D.length) go(MAP2D[g]);
        boolean lm = lmAt != 0;
        if (lm) { int total = Landmarks.US + Landmarks.NEPAL, idx = (int) ((now - lmAt) / 10000L);
            if (idx >= total) { lmAt = 0; lm = false; lmIdx = -1; if (lmMesh != null) { lmMesh.free(); lmMesh = null; } face.setHudLabel(""); mx = 0; mz = 3; tx = 0; tz = 3; arrived = true; actv = T_IDLE; actUntil = now; for (int i = 0; i < 2; i++) { dx[i] = mx + (i == 0 ? -2 : 2); dz[i] = mz + 1; fx[i] = mx + (i == 0 ? -3 : 3); fz[i] = mz - 1; } }
            else { inside = false; pending = -1; if (idx != lmIdx) { lmIdx = idx; boolean np2 = idx >= Landmarks.US; int li = np2 ? idx - Landmarks.US : idx; if (lmMesh != null) lmMesh.free(); lmMesh = Landmarks3D.build(np2, li); face.setHudLabel((idx + 1) + " / " + total + "   " + (np2 ? Landmarks.NEPAL_NAMES : Landmarks.US_NAMES)[li]); for (int i = 0; i < 2; i++) { dx[i] = 7.5f + (i == 0 ? -1.6f : 1.6f); dz[i] = 9.5f; fx[i] = 7.5f + (i == 0 ? -2.6f : 2.6f); fz[i] = 7.5f; } }
                mx = 7.5f; mz = 8.5f; arrived = true; actv = T_IDLE; actUntil = now + 5000; pathN = pathI = 0; } }
        if (tourAt != 0) { int idx = (int) ((now - tourAt) / 10000L);
            if (idx >= TOUR.length) { tourAt = 0; tourIdx = -1; face.setHudLabel(""); actUntil = now; }
            else if (idx != tourIdx) { tourIdx = idx; int ty = TOUR[idx]; face.setHudLabel((idx + 1) + " / " + TOUR.length + "   " + TOUR_NAMES[idx]);
                pending = -1; inside = ty >= T_READ && ty <= T_INDANCE; if (ty == T_STROLL) { mx = -7; mz = 8.5f; strollFlip = false; go(T_STROLL); } else { mx = WP[ty][0]; mz = WP[ty][1]; actv = ty; actvFrom = ty; arrived = true; pathN = pathI = 0; }
                actUntil = now + 12000; tx = mx; tz = mz; heading = 0; for (int i = 0; i < 2; i++) { dx[i] = mx + (i == 0 ? -2.1f : 2.2f); dz[i] = mz + 1.2f; fx[i] = mx + (i == 0 ? -2.6f : 2.7f); fz[i] = mz - 1f; } } }
        boolean petting = now < petUntil && lmAt == 0; petK += ((petting ? 1f : 0f) - petK) * Math.min(1f, dt * 3f);
        boolean walking = false; float wantHead = heading;
        if (act < 0.3f && !petting) {
            if (!arrived) { float gx = path[pathI][0], gz = path[pathI][1], ddx = gx - mx, ddz = gz - mz, d = (float) Math.sqrt(ddx * ddx + ddz * ddz), stp = 1.9f * dt;
                if (d <= stp) { mx = gx; mz = gz; if (++pathI >= pathN) { if (actv == T_KORA) koraA = (float) (Math.PI / 2); if (pending >= 0) { int p2 = pending; pending = -1; inside = !inside; if (inside) { mx = HALL_X; mz = 0.9f; } else { monNew = true; mx = -9f; mz = -6.0f; } teleportPets(); go(p2); } else { arrived = true; actUntil = now + (actv == T_STROLL ? 1200 : actv == T_IDLE ? 5000 : actv == T_SLEEP ? (day ? 25000 : 90000) : actv == T_KORA ? 44000 : actv == T_HOME && !day ? 30000 : 10000 + rnd.nextInt(9000)); } } }
                else { mx += ddx / d * stp; mz += ddz / d * stp; wantHead = (float) Math.toDegrees(Math.atan2(ddx, ddz)); walking = true; } }
            else if (now > actUntil) pick(day, rain, snow);
        }
        // ---- camera: sways round the front of Muse, comes in close during a call
        boolean koraView = arrived && actv == T_KORA && !inside; koraK += ((koraView ? 1f : 0f) - koraK) * Math.min(1f, dt * 1.5f);
        tx += ((koraView ? 2f : mx) - tx) * Math.min(1f, dt * 1.6f); tz += ((koraView ? -5.5f : mz) - tz) * Math.min(1f, dt * 1.6f);
        float ca = (float) (Math.PI / 2 + 1.0 * Math.sin(t * 0.075)), R = 12.5f - 7.0f * act, H = 4.6f + 1.2f * (float) Math.sin(t * 0.05) - 2.6f * act;
        if (koraK > 0.01f) { R += (17f - 6f * act - R) * koraK; H += (7.5f - H) * koraK; }
        if (inside && lmAt == 0) { ca = (float) (Math.PI / 2 + 0.42 * Math.sin(t * 0.075)); R = 11.5f - 6.5f * act; H = 3.9f + 0.5f * (float) Math.sin(t * 0.05) - 1.6f * act; }
        float ctx = inside ? Math.max(tx, -17f) : tx, ctz = tz; if (petK > 0.01f) { float px = (dx[0] + dx[1]) / 2, pz = (dz[0] + dz[1]) / 2; ctx += (px - tx) * petK; ctz += (pz - tz) * petK; R += (5.0f - R) * petK; H += (3.3f - H) * petK; }
        float ex = ctx + (float) Math.cos(ca) * R, ez = ctz + (float) Math.sin(ca) * R;
        float lookY = 1.5f + 0.25f * act - 1.0f * petK + 1.3f * koraK * (1f - petK);
        if (!inside && mon != null && now > monNext) { monShowUntil = now + 10000; monNext = now + 150000; }
        boolean monShow = !inside && mon != null && now < monShowUntil && act < 0.3f && petK < 0.01f && !lm; monK += ((monShow ? 1f : 0f) - monK) * Math.min(1f, dt * 1.2f);
        if (monK > 0.01f) { float mex = 10f + 2.5f * (float) Math.sin(t * 0.2), k = monK * monK * (3 - 2 * monK); ex += (mex - ex) * k; ez += (5f - ez) * k; H += (6f - H) * k; ctx += (6f - ctx) * k; ctz += (-22f - ctz) * k; lookY += (5.4f - lookY) * k; }
        if (lm) { float e = ((now - lmAt) % 10000L) / 10000f; ca = (float) (Math.PI / 2 + (e - 0.5f) * 1.3f); R = 25f; H = 7.5f; tx = 0; tz = 0; ctx = 0; ctz = 0; lookY = 4.6f; ex = (float) Math.cos(ca) * R; ez = (float) Math.sin(ca) * R; }
        Matrix.setLookAtM(view, 0, ex, H, ez, ctx, lookY, ctz, 0, 1, 0); Matrix.multiplyMM(vp, 0, proj, 0, view, 0);
        { String ml = monK > 0.6f && monShow ? monName : ""; if (!ml.equals(monLabel)) { monLabel = ml; face.setPlaceLabel(ml); } }   // its name on a road sign, while the camera is on it
        float py = 0, tilt = 0, wave = 0, walkPh = walking ? (float) Math.sin(t * 9) : 0; boolean sit = false; float sx = mx, sz = mz, swingA = (float) Math.sin(t * 1.1) * 3f;
        if (arrived && actv == T_KORA && act < 0.3f && !petting) { koraA += 1.8f / 6.0f * dt; mx = 2f + (float) Math.cos(koraA) * 6.0f; mz = -6.5f + (float) Math.sin(koraA) * 6.0f; sx = mx; sz = mz; wantHead = (float) Math.toDegrees(Math.atan2(-Math.sin(koraA), Math.cos(koraA))); walking = true; walkPh = (float) Math.sin(t * 9); }
        if (arrived) switch (actv) {
            case T_KORA: break;
            case T_SIT: sit = true; py = -0.08f; wantHead = 0; walkPh = (float) Math.sin(t * 2); break;
            case T_FISH: sit = true; py = -0.26f; wantHead = -90; walkPh = (float) Math.sin(t * 1.6); break;
            case T_HOME: sit = true; py = -0.3f; wantHead = 0; tilt = !day ? -8 + (float) Math.sin(t * 1.1) * 2 : 0; walkPh = (float) Math.sin(t * 1.3) * 0.5f; break;
            case T_SWING: { sit = true; wantHead = 0; swingA = (float) Math.sin(t * 2.2) * 28f; double ar = Math.toRadians(swingA); float sy = 3.35f - 2.75f * (float) Math.cos(ar); sz = -3 + 2.75f * (float) Math.sin(ar); py = sy - 0.55f * (float) Math.cos(ar) - 0.05f; sz += 0.55f * (float) Math.sin(ar); tilt = -swingA; walkPh = (float) Math.sin(t * 2.2); break; }
            case T_READ: sit = true; sx = -10f; sz = -2.0f; py = 0.15f; wantHead = 0; walkPh = (float) Math.sin(t * 1.2) * 0.4f; break;
            case T_COOK: wantHead = 180; wave = 1; break;
            case T_SHELF: wantHead = 180 + (float) Math.sin(t * 0.6) * 25; py = Math.abs((float) Math.sin(t * 1.5)) * 0.06f; break;
            case T_SLEEP: if (act < 0.3f && !petting) { sx = 12.0f; sz = -1.9f; py = 1.76f + (float) Math.sin(t * 1.1) * 0.025f; tilt = -90; wantHead = 90; heading = 90; } break;
            case T_INDANCE:
            case T_DANCE: py = Math.abs((float) Math.sin(t * 5.2)) * 0.4f; wantHead = heading + 150 * dt; wave = 2; walkPh = (float) Math.sin(t * 10.4); break;
            default: py = Math.abs((float) Math.sin(t * 2.6)) * 0.08f; wantHead = (float) Math.toDegrees(Math.atan2(ex - mx, ez - mz)) + (float) Math.sin(t * 0.5) * 40;
        }
        if (lm) { wantHead = (float) Math.toDegrees(Math.atan2(ex - mx, ez - mz)); wave = 1; }
        if (act > 0.3f) { wantHead = (float) Math.toDegrees(Math.atan2(ex - sx, ez - sz)); wave = 1; if (!sit) py = face.envTalking() ? Math.abs((float) Math.sin(t * 6)) * 0.12f : 0; }
        heading = turn(heading, wantHead, dt * 6f);
        float open = face.envTalking() ? 0.25f + 0.75f * Math.abs((float) Math.sin(t * 13) * (float) Math.sin(t * 3.7)) : st == FaceView.LIVE ? 0.12f : 0;
        dn = 0;
        museDraw(sx, py, sz, heading, 1f, walkPh, sit, tilt, wave, open, hat, 1, 1, 1, t, 2);
        if (arrived && actv == T_READ && act < 0.3f && !lm) { float[] bk = put(book, ident, 1, 1, 1, true); Matrix.translateM(bk, 0, sx, 1.42f + (float) Math.sin(t * 1.4) * 0.02f, sz + 1.0f); Matrix.rotateM(bk, 0, -55, 1, 0, 0); }
        if (inside && !lm) for (int i = 0; i < 5; i++) { float k = (t * 0.45f + i / 5f) % 1f; float[] st2 = put(ball, ident, 1, 1, 1, false); Matrix.translateM(st2, 0, 1.5f + (float) Math.sin(t * 2 + i * 2) * 0.15f, 1.7f + k * 1.3f, -2.9f); float ss = 0.07f + 0.13f * k; Matrix.scaleM(st2, 0, ss, ss, ss); }
        if (inside && arrived && actv == T_SLEEP && act < 0.3f && !petting) for (int i = 0; i < 3; i++) { float k = (t * 0.3f + i / 3f) % 1f; float[] z2 = put(ball, ident, 0.8f, 0.85f, 1f, false); Matrix.translateM(z2, 0, 9.6f - k * 0.8f, 2.4f + k * 1.5f, -1.9f); float ss = 0.06f + 0.1f * k; Matrix.scaleM(z2, 0, ss, ss, ss); }
        if (!lm && arrived && actv == T_FISH && act < 0.3f) { float[] rd = put(rod, ident, 1, 1, 1, true); Matrix.translateM(rd, 0, mx - 0.5f, 1.25f, mz + 0.75f); Matrix.rotateM(rd, 0, 52 + (float) Math.sin(t * 1.7) * 3, 0, 0, 1); }
        if (!lm && !inside) for (int s = -1; s <= 1; s += 2) { float[] rp = put(rope, ident, 1, 1, 1, true); Matrix.translateM(rp, 0, 13 + s * 0.5f, 3.35f, -3); Matrix.rotateM(rp, 0, -swingA, 1, 0, 0); }
        if (!lm && !inside) { float[] se = put(seat, ident, 1, 1, 1, true); Matrix.translateM(se, 0, 13, 3.35f, -3); Matrix.rotateM(se, 0, -swingA, 1, 0, 0); Matrix.translateM(se, 0, 0, -2.75f, 0); }
        // ---- two golden retrievers who tag along
        double hr = Math.toRadians(heading);
        playing = inside && !petting && !lm && arrived && mx < -5.5f; float bu = (t * 0.55f) % 2f, bk = bu % 1f, bs = bu < 1 ? bu : 2 - bu, ballX = -11.25f + 2.5f * bs, ballY = 0.24f + 1.25f * 4 * bk * (1 - bk);
        if (playing && !dRun[0] && !dRun[1]) { float[] bb = put(ball, ident, 0.92f, 0.25f, 0.22f, true); Matrix.translateM(bb, 0, ballX, ballY, 1.0f); Matrix.rotateM(bb, 0, t * 300, 0, 0, 1); Matrix.scaleM(bb, 0, 0.24f, 0.24f, 0.24f); }
        for (int i = 0; i < 2; i++) { float ox = i == 0 ? -1.9f : 2.0f, oz = i == 0 ? -0.6f : 0.5f, wx = mx + ox * (float) Math.cos(hr) + oz * (float) Math.sin(hr), wz = mz - ox * (float) Math.sin(hr) + oz * (float) Math.cos(hr);
            if (arrived && !walking) { wx = mx + (i == 0 ? -2.1f : 2.2f); wz = mz + 0.9f + i * 0.5f; } else if (walking && actv == T_KORA) { float ka = koraA - (i == 0 ? 0.45f : 0.75f); wx = 2f + (float) Math.cos(ka) * (i == 0 ? 6.9f : 5.4f); wz = -6.5f + (float) Math.sin(ka) * (i == 0 ? 6.9f : 5.4f); }
            if (playing) { wx = i == 0 ? -12.0f : -8.0f; wz = 1.0f; }
            dogHop[i] = playing && !dRun[i] ? Math.max(0f, 1f - Math.abs(ballX - dx[i]) / 1.3f) * 0.32f : 0f;
            if (petting) { float qx = ex - mx, qz = ez - mz, ql = (float) Math.sqrt(qx * qx + qz * qz); if (ql < 0.01f) ql = 1; qx /= ql; qz /= ql; float sd = i == 0 ? -1.15f : 1.15f; wx = mx + qx * 2.7f - qz * sd; wz = mz + qz * 2.7f + qx * sd; }
            belly[i] += ((petting && !dRun[i] ? 1f : 0f) - belly[i]) * Math.min(1f, dt * 4f);
            float ddx = wx - dx[i], ddz = wz - dz[i], d = (float) Math.sqrt(ddx * ddx + ddz * ddz);
            if (!dRun[i] && d > 1.2f) dRun[i] = true; else if (dRun[i] && d < 0.15f) dRun[i] = false;
            if (dRun[i]) { float stp = Math.min(d, (d > 5 ? 5.5f : 2.7f) * dt); dx[i] += ddx / d * stp; dz[i] += ddz / d * stp; dHead[i] = turn(dHead[i], (float) Math.toDegrees(Math.atan2(-ddz, ddx)), dt * 8); }
            else if (playing) dHead[i] = turn(dHead[i], i == 0 ? 0 : 180, dt * 6);
            else dHead[i] = turn(dHead[i], (float) Math.toDegrees(Math.atan2(-(mz - dz[i]), mx - dx[i])), dt * 3);
            dogDraw(i, dx[i], dz[i], dHead[i], dRun[i], t + i * 1.7f, curHat != null, belly[i]); }
        if (petK > 0.3f) for (int i = 0; i < 6; i++) { float k = (t * 0.5f + i / 6f) % 1f; float[] hm = put(ball, ident, 1f, 0.42f, 0.58f, false); Matrix.translateM(hm, 0, (dx[i % 2]) + (float) Math.sin(t * 2 + i * 2.1f) * 0.5f, 0.9f + k * 1.9f, dz[i % 2] + (float) Math.cos(t * 1.7f + i) * 0.3f); float hs = 0.11f * (1f - k * 0.5f) * petK; Matrix.scaleM(hm, 0, hs, hs, hs); }
        // ---- festival friends
        if (partyOn) for (int i = 0; i < 2; i++) { float kx = 0, kz = 0; boolean kora = walking && actv == T_KORA; if (kora) { float ka = koraA - (i == 0 ? 1.1f : 1.45f); kx = 2f + (float) Math.cos(ka) * 6.0f; kz = -6.5f + (float) Math.sin(ka) * 6.0f; } float wx = kora ? kx : mx + (i == 0 ? -1.4f : 1.5f) * (float) Math.cos(hr) - 2.2f * (float) Math.sin(hr) * (walking ? 1 : 0) + (walking ? 0 : (i == 0 ? -2.6f : 2.7f)), wz = kora ? kz : mz + (walking ? -2.2f * (float) Math.cos(hr) : -1.0f - i * 0.4f);
            float ddx = wx - fx[i], ddz = wz - fz[i], d = (float) Math.sqrt(ddx * ddx + ddz * ddz); boolean mv = d > 0.3f; if (mv) { float stp = Math.min(d, 2.1f * dt); fx[i] += ddx / d * stp; fz[i] += ddz / d * stp; fHead[i] = turn(fHead[i], (float) Math.toDegrees(Math.atan2(ddx, ddz)), dt * 6); } else fHead[i] = turn(fHead[i], (float) Math.toDegrees(Math.atan2(mx - fx[i], mz - fz[i])), dt * 3);
            museDraw(fx[i], Math.abs((float) Math.sin(t * (mv ? 9 : 3) + i)) * (mv ? 0.1f : 0.18f), fz[i], fHead[i], 0.5f, mv ? (float) Math.sin(t * 12 + i) : 0, false, 0, mv || bjF ? 0 : 2, 0, hat, i == 0 ? 1f : 0.78f, i == 0 ? 0.84f : 1f, i == 0 ? 0.74f : 0.82f, t + i, 1); }
        if (bjF && !inside && !lm) for (int i = 0; i < 6; i++) { float k = (t * 0.25f + i / 6f) % 1f; float[] sm = put(ball, ident, 0.85f, 0.85f, 0.88f, false); Matrix.translateM(sm, 0, 2f + (float) Math.sin(t * 0.9 + i * 1.3) * 0.25f * (1 + k), 0.8f + k * 3.0f, -1.7f); float ss = 0.06f + 0.16f * k; Matrix.scaleM(sm, 0, ss, ss, ss); }
        // ---- traffic, clouds, kites
        if (!lm && !inside) for (int i = 0; i < 2; i++) { float cx = ((t * (5.5f + i * 1.7f) + i * 60) % 150) - 75; float[] c = put(i == 0 ? car1 : car2, ident, 1, 1, 1, true); if (i == 0) Matrix.translateM(c, 0, cx, 0.04f, 10); else { Matrix.translateM(c, 0, -cx, 0.04f, 12); Matrix.rotateM(c, 0, 180, 0, 1, 0); } }
        float cr = !day ? 0.24f : rain ? 0.55f : 1f, cg = !day ? 0.27f : rain ? 0.58f : 1f, cb = !day ? 0.38f : rain ? 0.63f : 1f;
        if (!inside) for (int i = 0; i < (clear ? 5 : 10); i++) { float[] c = put(cloud, ident, cr, cg, cb, false); Matrix.translateM(c, 0, ((i * 37 + t * 0.7f) % 180) - 90, 22 + 4 * (i % 3), -70 + i * 11); float sc = 3.2f + (i % 4) * 0.9f; Matrix.scaleM(c, 0, sc, sc * 0.8f, sc); }
        if (np && !bjF && day && !inside) for (int i = 0; i < 3; i++) { float[] k = put(kite, ident, i == 0 ? 0.95f : i == 1 ? 0.25f : 0.65f, i == 0 ? 0.3f : i == 1 ? 0.7f : 0.35f, i == 0 ? 0.55f : i == 1 ? 0.95f : 0.9f, false); Matrix.translateM(k, 0, -8 + i * 8 + (float) Math.sin(t * 0.5 + i * 2) * 2.5f, 8.5f + i * 1.2f + (float) Math.sin(t * 0.8 + i) * 0.8f, -4 - i * 2); Matrix.rotateM(k, 0, (float) Math.sin(t * 1.3 + i) * 16, 0, 0, 1); Matrix.rotateM(k, 0, 25, 1, 0, 0); }

        // ---- light for the hour and the weather
        float[] top, bot, sunCol, skyAmb, gndAmb; float fogD, shA; float lx = 0.42f, ly = 0.80f, lz = 0.43f;
        if (!day) { top = new float[] { 0.02f, 0.035f, 0.10f }; bot = new float[] { 0.10f, 0.14f, 0.27f }; sunCol = new float[] { 0.40f, 0.47f, 0.68f }; skyAmb = new float[] { 0.34f, 0.40f, 0.62f }; gndAmb = new float[] { 0.20f, 0.21f, 0.30f }; fogD = 0.011f; shA = 0.22f; lx = -0.45f; ly = 0.75f; lz = 0.3f; }
        else if (rain) { top = new float[] { 0.30f, 0.36f, 0.42f }; bot = new float[] { 0.53f, 0.58f, 0.63f }; sunCol = new float[] { 0.22f, 0.22f, 0.22f }; skyAmb = new float[] { 0.52f, 0.56f, 0.6f }; gndAmb = new float[] { 0.3f, 0.32f, 0.32f }; fogD = 0.022f; shA = 0.08f; }
        else if (snow) { top = new float[] { 0.66f, 0.74f, 0.82f }; bot = new float[] { 0.90f, 0.93f, 0.96f }; sunCol = new float[] { 0.34f, 0.34f, 0.34f }; skyAmb = new float[] { 0.72f, 0.75f, 0.8f }; gndAmb = new float[] { 0.5f, 0.52f, 0.56f }; fogD = 0.026f; shA = 0.10f; }
        else if (clear) { top = new float[] { 0.16f, 0.48f, 0.90f }; bot = new float[] { 0.74f, 0.89f, 1.0f }; sunCol = new float[] { 0.95f, 0.88f, 0.74f }; skyAmb = new float[] { 0.50f, 0.58f, 0.72f }; gndAmb = new float[] { 0.30f, 0.30f, 0.26f }; fogD = 0.008f; shA = 0.34f; }
        else { top = new float[] { 0.47f, 0.57f, 0.67f }; bot = new float[] { 0.78f, 0.83f, 0.87f }; sunCol = new float[] { 0.40f, 0.39f, 0.36f }; skyAmb = new float[] { 0.62f, 0.66f, 0.72f }; gndAmb = new float[] { 0.38f, 0.38f, 0.36f }; fogD = 0.015f; shA = 0.16f; }
        if (inside && !lm) { lx = 0.22f; ly = 0.85f; lz = 0.5f; fogD = 0f; shA = 0.2f; if (day) { sunCol = new float[] { 0.5f, 0.48f, 0.42f }; skyAmb = new float[] { 0.64f, 0.62f, 0.58f }; gndAmb = new float[] { 0.40f, 0.36f, 0.32f }; } else { sunCol = new float[] { 0.40f, 0.32f, 0.22f }; skyAmb = new float[] { 0.46f, 0.38f, 0.30f }; gndAmb = new float[] { 0.26f, 0.22f, 0.20f }; } }
        float ll = (float) Math.sqrt(lx * lx + ly * ly + lz * lz); lx /= ll; ly /= ll; lz /= ll;

        GLES20.glClearColor(bot[0], bot[1], bot[2], 1); GLES20.glClearStencil(0); GLES20.glDepthMask(true); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT | GLES20.GL_STENCIL_BUFFER_BIT);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_STENCIL_TEST); GLES20.glEnable(GLES20.GL_CULL_FACE);
        GLES20.glUseProgram(sky); GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); GLES20.glEnableVertexAttribArray(0); GLES20.glDisableVertexAttribArray(1); GLES20.glDisableVertexAttribArray(2);
        GLES20.glUniform3f(uTop, top[0], top[1], top[2]); GLES20.glUniform3f(uBot, bot[0], bot[1], bot[2]); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, skyBuf); GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glUseProgram(prog); GLES20.glEnableVertexAttribArray(1); GLES20.glEnableVertexAttribArray(2);
        GLES20.glUniform3f(uSun, lx, ly, lz); GLES20.glUniform3f(uSunCol, sunCol[0], sunCol[1], sunCol[2]); GLES20.glUniform3f(uSkyCol, skyAmb[0], skyAmb[1], skyAmb[2]); GLES20.glUniform3f(uGndCol, gndAmb[0], gndAmb[1], gndAmb[2]);
        GLES20.glUniform3f(uFog, bot[0], bot[1], bot[2]); GLES20.glUniform3f(uCam, ex, H, ez); GLES20.glUniform1f(uShadow, 0); GLES20.glUniform1f(uPoint, 2f); GLES20.glUniform1f(uFogD, 0f);
        // sun or moon, and stars, painted on the sky
        if (!inside && (!day || clear)) { Matrix.setIdentityM(tmp, 0); Matrix.translateM(tmp, 0, ex + (day ? 0.25f : -0.5f) * 200, H + (day ? 0.42f : 0.5f) * 200, ez - 0.86f * 200); float ss = day ? 13 : 8; Matrix.scaleM(tmp, 0, ss, ss, ss); if (day) draw(ball, tmp, 1f, 0.93f, 0.6f, 1f, GLES20.GL_TRIANGLES); else draw(ball, tmp, 0.96f, 0.94f, 0.8f, 1f, GLES20.GL_TRIANGLES); }
        if (!day && !inside) { Matrix.setIdentityM(tmp, 0); Matrix.translateM(tmp, 0, ex, H - 10, ez); Matrix.rotateM(tmp, 0, t * 0.15f, 0, 1, 0); draw(stars, tmp, 1, 1, 1, 1f, GLES20.GL_POINTS); }
        GLES20.glEnable(GLES20.GL_DEPTH_TEST); GLES20.glDepthFunc(GLES20.GL_LEQUAL); GLES20.glUniform1f(uFogD, fogD);
        Mesh centre = null;
        if (lm) { draw(ground, ident, 0.40f, 0.68f, 0.38f, 0, GLES20.GL_TRIANGLES); GLES20.glDisable(GLES20.GL_CULL_FACE); if (lmMesh != null) draw(lmMesh, ident, 1, 1, 1, 0, GLES20.GL_TRIANGLES); } else if (inside) {
            GLES20.glDisable(GLES20.GL_CULL_FACE); draw(inStat, ident, 1, 1, 1, 0, GLES20.GL_TRIANGLES);
            if (day) { if (rain) draw(inWin, ident, 0.55f, 0.6f, 0.66f, 1, GLES20.GL_TRIANGLES); else draw(inWin, ident, 0.62f, 0.82f, 1f, 1, GLES20.GL_TRIANGLES); } else draw(inWin, ident, 0.07f, 0.09f, 0.2f, 1, GLES20.GL_TRIANGLES);
            if (day) draw(inLights, ident, 0.95f, 0.9f, 0.8f, 0.5f, GLES20.GL_TRIANGLES); else draw(inLights, ident, 1f, 0.86f, 0.56f, 1f, GLES20.GL_TRIANGLES);
            if (xm) { float tw = 0.75f + 0.25f * (float) Math.sin(t * 3); draw(inXmas, ident, tw, tw, tw, 0.35f, GLES20.GL_TRIANGLES); }
        } else {
        boolean white = snow || (xm && !rain);
        if (white) draw(ground, ident, 0.93f, 0.95f, 0.98f, 0, GLES20.GL_TRIANGLES); else if (rain) draw(ground, ident, 0.25f, 0.42f, 0.28f, 0, GLES20.GL_TRIANGLES); else draw(ground, ident, 0.38f, 0.66f, 0.36f, 0, GLES20.GL_TRIANGLES);
        draw(flat, ident, 1, 1, 1, 0, GLES20.GL_TRIANGLES);
        if (white) draw(water, ident, 0.80f, 0.90f, 0.97f, 0, GLES20.GL_TRIANGLES); else draw(water, ident, 0.24f, 0.58f, 0.86f, 0, GLES20.GL_TRIANGLES);
        draw(far, ident, 1, 1, 1, 0, GLES20.GL_TRIANGLES); draw(stat, ident, 1, 1, 1, 0, GLES20.GL_TRIANGLES);
        centre = bjF ? bj : xm ? xmas : np ? nepal : plain; GLES20.glDisable(GLES20.GL_CULL_FACE); draw(centre, bjF ? bjM : ident, 1, 1, 1, 0, GLES20.GL_TRIANGLES); if (bjF) { draw(bjStat, ident, 1, 1, 1, 0, GLES20.GL_TRIANGLES); float fl = 0.8f + 0.2f * (float) Math.sin(t * 17); draw(bjFlames, ident, fl, fl, fl, 1, GLES20.GL_TRIANGLES); } if (mon != null) draw(mon, monM, 1, 1, 1, 0, GLES20.GL_TRIANGLES); GLES20.glEnable(GLES20.GL_CULL_FACE);
        if (day) draw(win, ident, 0.42f, 0.58f, 0.78f, 0, GLES20.GL_TRIANGLES); else draw(win, ident, 1f, 0.82f, 0.46f, 1, GLES20.GL_TRIANGLES);
        draw(lights, ident, day ? 0.95f : 1f, day ? 0.95f : 1f, day ? 0.95f : 1f, day ? 0.4f : 1f, GLES20.GL_TRIANGLES);
        if (xm) { float tw = 0.75f + 0.25f * (float) Math.sin(t * 3); draw(xmasLights, ident, tw, tw, tw, day ? 0.55f : 1f, GLES20.GL_TRIANGLES); }
        }
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        for (int i = 0; i < dn; i++) draw(dMesh[i], dMat[i], dTint[i][0], dTint[i][1], dTint[i][2], 0, GLES20.GL_TRIANGLES);
        // ---- shadows: everything flattened onto the ground along the light, each pixel darkened once
        float y0 = 0.085f, a = lx / ly, b = lz / ly; Matrix.setIdentityM(shadowM, 0); shadowM[4] = -a; shadowM[5] = 0; shadowM[6] = -b; shadowM[12] = a * y0; shadowM[13] = y0; shadowM[14] = b * y0;
        GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA); GLES20.glDepthMask(false);
        GLES20.glEnable(GLES20.GL_STENCIL_TEST); GLES20.glStencilFunc(GLES20.GL_EQUAL, 0, 0xFF); GLES20.glStencilOp(GLES20.GL_KEEP, GLES20.GL_KEEP, GLES20.GL_INCR);
        GLES20.glUniform1f(uShadow, shA); if (lm) { if (lmMesh != null) shadow(lmMesh, ident); } else if (inside) { shadow(inStat, ident); if (xm) shadow(inXmas, ident); } else { shadow(stat, ident); shadow(centre, bjF ? bjM : ident); if (mon != null) shadow(mon, monM); } for (int i = 0; i < dn; i++) if (dShadow[i]) shadow(dMesh[i], dMat[i]);
        GLES20.glUniform1f(uShadow, 0); GLES20.glDisable(GLES20.GL_STENCIL_TEST);
        // ---- pools of lamp light at night
        if (!day && inside && !lm) { GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE); draw(inPools, ident, 0.30f, 0.22f, 0.10f, 1, GLES20.GL_TRIANGLES); }
        if (!day && !lm && !inside) { GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE); draw(pools, ident, 0.26f, 0.20f, 0.09f, 1, GLES20.GL_TRIANGLES); }
        // ---- snow or rain around the camera
        boolean petals = bjF && !snow && !rain; if (petals) snow = true;
        if ((snow || rain) && !inside && !lm) { pBuf.position(0); int n = petals ? 170 : snow ? 400 : 300, verts = 0; float fall = petals ? 1.3f : snow ? 2.2f : 16f;
            for (int i = 0; i < n; i++) { float bx = tx - 16 + pSeed[i * 3] * 32 + (snow ? (float) Math.sin(t * 0.9 + i) * 0.5f : 0), bz = tz - 12 + pSeed[i * 3 + 2] * 30, by = 14 - ((pSeed[i * 3 + 1] * 14 + t * fall * (0.7f + 0.6f * pSeed[i * 3])) % 14);
                pBuf.put(bx).put(by).put(bz).put(0).put(1).put(0).put(1).put(1).put(1); verts++;
                if (!snow) { pBuf.put(bx + 0.05f).put(by + 0.55f).put(bz).put(0).put(1).put(0).put(1).put(1).put(1); verts++; } }
            pBuf.position(0); GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, pVbo); GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, verts * 36, pBuf, GLES20.GL_DYNAMIC_DRAW);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA); GLES20.glUniform1f(uPoint, 3.5f); GLES20.glUniform1f(uFogD, 0);
            Matrix.multiplyMM(mvp, 0, vp, 0, ident, 0); GLES20.glUniformMatrix4fv(uMVP, 1, false, mvp, 0); GLES20.glUniformMatrix4fv(uModel, 1, false, ident, 0); GLES20.glUniform1f(uUnlit, 1);
            if (petals) { GLES20.glUniform3f(uTint, 1f, 0.62f, 0.78f); GLES20.glUniform1f(uPoint, 5f); } else if (snow) GLES20.glUniform3f(uTint, 1, 1, 1); else GLES20.glUniform3f(uTint, 0.72f, 0.8f, 0.92f);
            GLES20.glVertexAttribPointer(0, 3, GLES20.GL_FLOAT, false, 36, 0); GLES20.glVertexAttribPointer(1, 3, GLES20.GL_FLOAT, false, 36, 12); GLES20.glVertexAttribPointer(2, 3, GLES20.GL_FLOAT, false, 36, 24);
            GLES20.glDrawArrays(snow ? GLES20.GL_POINTS : GLES20.GL_LINES, 0, verts); }
        GLES20.glDepthMask(true); GLES20.glDisable(GLES20.GL_BLEND);
        long spent = clk() - now; if (spent < 45) try { Thread.sleep(45 - spent); } catch (InterruptedException e) { }   // ~22 frames a second: smooth enough, and the Echo stays cooler
    }
}
