package com.musenative.app;

import android.opengl.GLES20;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Triangles with position, normal and colour (9 floats a vertex), built from simple solids and kept in a VBO. */
final class Mesh {
    private float[] v = new float[9 * 3 * 256]; private int n;
    int vbo, count;

    private void vert(float x, float y, float z, float nx, float ny, float nz, float r, float g, float b) {
        if (n + 9 > v.length) { float[] t = new float[v.length * 2]; System.arraycopy(v, 0, t, 0, n); v = t; }
        v[n++] = x; v[n++] = y; v[n++] = z; v[n++] = nx; v[n++] = ny; v[n++] = nz; v[n++] = r; v[n++] = g; v[n++] = b;
    }
    void tri(float[] a, float[] b, float[] c, int col) {
        float ux = b[0] - a[0], uy = b[1] - a[1], uz = b[2] - a[2], wx = c[0] - a[0], wy = c[1] - a[1], wz = c[2] - a[2];
        float nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx, l = (float) Math.sqrt(nx * nx + ny * ny + nz * nz); if (l < 1e-9f) return; nx /= l; ny /= l; nz /= l;
        float r = ((col >> 16) & 255) / 255f, g = ((col >> 8) & 255) / 255f, bl = (col & 255) / 255f;
        vert(a[0], a[1], a[2], nx, ny, nz, r, g, bl); vert(b[0], b[1], b[2], nx, ny, nz, r, g, bl); vert(c[0], c[1], c[2], nx, ny, nz, r, g, bl);
    }
    /** Counter-clockwise seen from the front. */
    void quad(float[] a, float[] b, float[] c, float[] d, int col) { tri(a, b, c, col); tri(a, c, d, col); }
    private static float[] p(float x, float y, float z) { return new float[] { x, y, z }; }
    /** Axis-aligned box from its centre and half sizes. */
    void box(float cx, float cy, float cz, float hx, float hy, float hz, int col) {
        float x0 = cx - hx, x1 = cx + hx, y0 = cy - hy, y1 = cy + hy, z0 = cz - hz, z1 = cz + hz;
        quad(p(x0, y0, z1), p(x1, y0, z1), p(x1, y1, z1), p(x0, y1, z1), col); quad(p(x1, y0, z0), p(x0, y0, z0), p(x0, y1, z0), p(x1, y1, z0), col);
        quad(p(x1, y0, z1), p(x1, y0, z0), p(x1, y1, z0), p(x1, y1, z1), col); quad(p(x0, y0, z0), p(x0, y0, z1), p(x0, y1, z1), p(x0, y1, z0), col);
        quad(p(x0, y1, z1), p(x1, y1, z1), p(x1, y1, z0), p(x0, y1, z0), col); quad(p(x0, y0, z0), p(x1, y0, z0), p(x1, y0, z1), p(x0, y0, z1), col);
    }
    /** Upright cylinder or cone frustum: radius r0 at the bottom (y0), r1 at the top. Smooth sides. */
    void cyl(float cx, float y0, float cz, float r0, float r1, float h, int seg, int col) {
        float r = ((col >> 16) & 255) / 255f, g = ((col >> 8) & 255) / 255f, b = (col & 255) / 255f, sl = (r0 - r1) / h;
        for (int i = 0; i < seg; i++) {
            double a0 = i * Math.PI * 2 / seg, a1 = (i + 1) * Math.PI * 2 / seg;
            float c0 = (float) Math.cos(a0), s0 = (float) Math.sin(a0), c1 = (float) Math.cos(a1), s1 = (float) Math.sin(a1);
            float l = (float) Math.sqrt(1 + sl * sl);
            // side (two triangles), normals follow the curve
            vert(cx + c0 * r0, y0, cz + s0 * r0, c0 / l, sl / l, s0 / l, r, g, b); vert(cx + c0 * r1, y0 + h, cz + s0 * r1, c0 / l, sl / l, s0 / l, r, g, b); vert(cx + c1 * r1, y0 + h, cz + s1 * r1, c1 / l, sl / l, s1 / l, r, g, b);
            vert(cx + c0 * r0, y0, cz + s0 * r0, c0 / l, sl / l, s0 / l, r, g, b); vert(cx + c1 * r1, y0 + h, cz + s1 * r1, c1 / l, sl / l, s1 / l, r, g, b); vert(cx + c1 * r0, y0, cz + s1 * r0, c1 / l, sl / l, s1 / l, r, g, b);
            if (r1 > 1e-4f) { vert(cx, y0 + h, cz, 0, 1, 0, r, g, b); vert(cx + c1 * r1, y0 + h, cz + s1 * r1, 0, 1, 0, r, g, b); vert(cx + c0 * r1, y0 + h, cz + s0 * r1, 0, 1, 0, r, g, b); }
            if (r0 > 1e-4f) { vert(cx, y0, cz, 0, -1, 0, r, g, b); vert(cx + c0 * r0, y0, cz + s0 * r0, 0, -1, 0, r, g, b); vert(cx + c1 * r0, y0, cz + s1 * r0, 0, -1, 0, r, g, b); }
        }
    }
    /** Ellipsoid with smooth normals. */
    void sphere(float cx, float cy, float cz, float rx, float ry, float rz, int seg, int rings, int col) {
        float r = ((col >> 16) & 255) / 255f, g = ((col >> 8) & 255) / 255f, b = (col & 255) / 255f;
        for (int j = 0; j < rings; j++) for (int i = 0; i < seg; i++) {
            float[][] q = new float[4][];
            for (int k = 0; k < 4; k++) { int ii = i + (k == 1 || k == 2 ? 1 : 0), jj = j + (k >= 2 ? 1 : 0); double th = ii * Math.PI * 2 / seg, ph = jj * Math.PI / rings; q[k] = new float[] { (float) (Math.sin(ph) * Math.cos(th)), (float) Math.cos(ph), (float) (Math.sin(ph) * Math.sin(th)) }; }
            int[] order = { 0, 2, 1, 0, 3, 2 };
            for (int k : order) { float[] d = q[k]; float nx = d[0] / rx, ny = d[1] / ry, nz = d[2] / rz, l = (float) Math.sqrt(nx * nx + ny * ny + nz * nz); vert(cx + d[0] * rx, cy + d[1] * ry, cz + d[2] * rz, nx / l, ny / l, nz / l, r, g, b); }
        }
    }
    /** Box frustum: half sizes hx0,hz0 at the bottom (y0) and hx1,hz1 at the top. A pyramid when the top is 0. */
    void frust(float cx, float y0, float cz, float hx0, float hz0, float hx1, float hz1, float h, int col) {
        float y1 = y0 + h;
        float[] a = p(cx - hx0, y0, cz + hz0), b = p(cx + hx0, y0, cz + hz0), c = p(cx + hx0, y0, cz - hz0), d = p(cx - hx0, y0, cz - hz0);
        float[] e = p(cx - hx1, y1, cz + hz1), f = p(cx + hx1, y1, cz + hz1), g = p(cx + hx1, y1, cz - hz1), k = p(cx - hx1, y1, cz - hz1);
        quad(a, b, f, e, col); quad(b, c, g, f, col); quad(c, d, k, g, col); quad(d, a, e, k, col); quad(e, f, g, k, col); quad(d, c, b, a, col);
    }
    /** A square bar of half thickness r from one point to another. */
    void seg(float x0, float y0, float z0, float x1, float y1, float z1, float r, int col) {
        float dx = x1 - x0, dy = y1 - y0, dz = z1 - z0, l = (float) Math.sqrt(dx * dx + dy * dy + dz * dz); if (l < 1e-5f) return; dx /= l; dy /= l; dz /= l;
        float rx = 0, ry = 1, rz = 0; if (Math.abs(dy) > 0.9f) { rx = 1; ry = 0; }
        float ux = dy * rz - dz * ry, uy = dz * rx - dx * rz, uz = dx * ry - dy * rx, ul = (float) Math.sqrt(ux * ux + uy * uy + uz * uz); ux /= ul; uy /= ul; uz /= ul;
        float wx = uy * dz - uz * dy, wy = uz * dx - ux * dz, wz = ux * dy - uy * dx;
        float[][] q = new float[8][];
        for (int i = 0; i < 8; i++) { float sx = (i & 1) == 0 ? -r : r, sy = (i & 2) == 0 ? 0 : l, sz = (i & 4) == 0 ? -r : r; q[i] = p(x0 + ux * sx + dx * sy + wx * sz, y0 + uy * sx + dy * sy + wy * sz, z0 + uz * sx + dz * sy + wz * sz); }
        quad(q[4], q[5], q[7], q[6], col); quad(q[1], q[0], q[2], q[3], col); quad(q[5], q[1], q[3], q[7], col); quad(q[0], q[4], q[6], q[2], col); quad(q[6], q[7], q[3], q[2], col); quad(q[0], q[1], q[5], q[4], col);
    }
    void free() { if (vbo != 0) { GLES20.glDeleteBuffers(1, new int[] { vbo }, 0); vbo = 0; } }

    /** Flat disc facing up. */
    void disc(float cx, float y, float cz, float rx, float rz, int seg, int col) {
        float r = ((col >> 16) & 255) / 255f, g = ((col >> 8) & 255) / 255f, b = (col & 255) / 255f;
        for (int i = 0; i < seg; i++) { double a0 = i * Math.PI * 2 / seg, a1 = (i + 1) * Math.PI * 2 / seg; vert(cx, y, cz, 0, 1, 0, r, g, b); vert(cx + (float) Math.cos(a1) * rx, y, cz + (float) Math.sin(a1) * rz, 0, 1, 0, r, g, b); vert(cx + (float) Math.cos(a0) * rx, y, cz + (float) Math.sin(a0) * rz, 0, 1, 0, r, g, b); }
    }
    void point(float x, float y, float z, int col) { vert(x, y, z, 0, 1, 0, ((col >> 16) & 255) / 255f, ((col >> 8) & 255) / 255f, (col & 255) / 255f); }
    /** A tree: trunk and three tiers of needles, with a soft shadow patch underneath. */
    void tree(float x, float z, float s, int needles) {
        cyl(x, 0, z, 0.18f * s, 0.14f * s, 1.2f * s, 8, 0xFF5B3D28);
        for (int k = 0; k < 3; k++) cyl(x, (0.9f + 1.0f * k) * s, z, (1.35f - 0.33f * k) * s, 0, 1.7f * s, 10, k % 2 == 0 ? needles : needles + 0x00060A04);
    }
    Mesh upload() {
        FloatBuffer fb = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer(); fb.put(v, 0, n).position(0);
        int[] id = new int[1]; GLES20.glGenBuffers(1, id, 0); vbo = id[0];
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo); GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, n * 4, fb, GLES20.GL_STATIC_DRAW);
        count = n / 9; v = null; return this;
    }
}
