/*
 * ww-run (host proof): Meta's Hey Muse runner on WAV files, through the same
 * wrapper the JNI uses. WAV parsing follows the SDK's linux/wakeword/tools/
 * ww_run.c (walk RIFF chunks to "data"), extended to accept
 * WAVE_FORMAT_EXTENSIBLE with a PCM subformat.
 *
 *   ww-run [--sens low|default|high] [--threshold T] [--chunk N] [--trace OUT.csv] FILE...
 *
 * One line per file: detected yes/no, wake times (s), max smoothed
 * probability (5-inference mean, what the detector compares to its cutoff)
 * and max raw probability.
 */
#include <stdio.h>
#include <time.h>

#include "hey_muse_core.h"

static uint32_t le32(const unsigned char *b) { return b[0] | b[1] << 8 | b[2] << 16 | (uint32_t)b[3] << 24; }
static uint16_t le16(const unsigned char *b) { return (uint16_t)(b[0] | b[1] << 8); }

static int wav_data(FILE *f, unsigned long long *bytes)
{
    unsigned char h[12];
    if (fread(h, 1, 12, f) != 12 || memcmp(h, "RIFF", 4) || memcmp(h + 8, "WAVE", 4)) {
        return 0;
    }
    int fmt_ok = 0;
    for (;;) {
        unsigned char c[8];
        if (fread(c, 1, 8, f) != 8) {
            return 0;
        }
        uint32_t len = le32(c + 4);
        if (!memcmp(c, "fmt ", 4)) {
            unsigned char fm[40];
            uint32_t take = len < sizeof(fm) ? len : (uint32_t)sizeof(fm);
            if (len < 16 || fread(fm, 1, take, f) != take) {
                return 0;
            }
            unsigned tag = le16(fm);
            if (tag == 0xFFFE && take >= 26) {
                tag = le16(fm + 24);   /* SubFormat GUID's first two bytes */
            }
            fmt_ok = tag == 1 && le16(fm + 2) == 1 && le32(fm + 4) == 16000 && le16(fm + 14) == 16;
            if (fseek(f, (long)(len - take + (len & 1)), SEEK_CUR)) {
                return 0;
            }
        } else if (!memcmp(c, "data", 4)) {
            *bytes = len;
            return fmt_ok;
        } else if (fseek(f, (long)(len + (len & 1)), SEEK_CUR)) {
            return 0;
        }
    }
}

static FILE *g_trace;
static void on_trace(void *ctx, float raw, float smoothed)
{
    hm_t *h = (hm_t *)ctx;
    fprintf(g_trace, "%.3f,%.5f,%.5f\n", h->inferences * 0.03, raw, smoothed);
}

int main(int argc, char **argv)
{
    int sens = WW_SENSITIVITY_DEFAULT;
    float threshold = 0.0f;
    size_t chunk = 480;
    const char *trace = NULL;
    int first = argc;
    for (int i = 1; i < argc; i++) {
        if (strncmp(argv[i], "--", 2)) {
            first = i;
            break;
        }
        if (i + 1 >= argc) {
            first = argc;
            break;
        }
        const char *v = argv[i + 1];
        if (!strcmp(argv[i], "--sens") || !strcmp(argv[i], "--sensitivity")) {
            sens = !strcmp(v, "low") ? WW_SENSITIVITY_LOW : !strcmp(v, "high") ? WW_SENSITIVITY_HIGH :
                   !strcmp(v, "default") ? WW_SENSITIVITY_DEFAULT : -1;
        } else if (!strcmp(argv[i], "--threshold")) {
            threshold = (float)atof(v);
        } else if (!strcmp(argv[i], "--chunk")) {
            chunk = (size_t)strtoul(v, NULL, 10);
        } else if (!strcmp(argv[i], "--trace")) {
            trace = v;
        } else {
            sens = -1;
        }
        i++;
        first = i + 1;
    }
    if (first >= argc || sens < 0 || chunk == 0 || chunk > 16000) {
        fprintf(stderr, "usage: ww-run [--sens low|default|high] [--threshold T] [--chunk N] [--trace OUT.csv] FILE...\n");
        return 2;
    }
    int16_t *pcm = malloc(chunk * sizeof(int16_t));
    int rc = 0;
    for (int a = first; a < argc; a++) {
        const char *path = argv[a];
        FILE *f = fopen(path, "rb");
        unsigned long long left = 0;
        if (f == NULL || !wav_data(f, &left)) {
            fprintf(stderr, "%s: need a 16 kHz mono 16-bit PCM WAV\n", path);
            if (f) fclose(f);
            rc = 1;
            continue;
        }
        hm_t *h = hm_create(sens);   /* a fresh runner per file */
        if (h == NULL) {
            fprintf(stderr, "the runner didn't start\n");
            return 1;
        }
        h->threshold = threshold > 0.0f ? threshold : 0.0f;
        if (trace != NULL && (g_trace = fopen(trace, a == first ? "w" : "a")) != NULL) {
            fprintf(g_trace, "# %s\n", path);
            h->trace = on_trace;
            h->trace_ctx = h;
        }
        char times[256] = "";
        size_t tl = 0;
        int wakes = 0;
        unsigned long long fed = 0;
        size_t want, got;
        struct timespec t0, t1;
        clock_gettime(CLOCK_MONOTONIC, &t0);
        while ((want = left / 2 < chunk ? (size_t)(left / 2) : chunk) > 0 &&
               (got = fread(pcm, sizeof(int16_t), want, f)) > 0) {
            left -= got * 2;
            int r = hm_feed(h, pcm, got);
            fed += got;
            if (r < 0) {
                fprintf(stderr, "%s: inference failed\n", path);
                rc = 1;
                break;
            }
            if (r == 1) {
                wakes++;
                if (tl < sizeof(times) - 16) {
                    tl += (size_t)snprintf(times + tl, sizeof(times) - tl, "%s%.2f", tl ? "," : "", (double)fed / 16000.0);
                }
            }
        }
        clock_gettime(CLOCK_MONOTONIC, &t1);
        double ms = (t1.tv_sec - t0.tv_sec) * 1e3 + (t1.tv_nsec - t0.tv_nsec) / 1e6;
        printf("%-12s detected=%-3s wakes=%d at=[%s] max_smoothed=%.3f max_raw=%.3f audio=%.2fs cpu=%.1fms inferences=%lu\n",
               strrchr(path, '/') ? strrchr(path, '/') + 1 : path, wakes ? "yes" : "no", wakes, times,
               h->max, h->max_raw, (double)fed / 16000.0, ms, h->inferences);
        if (g_trace != NULL) {
            fclose(g_trace);
            g_trace = NULL;
        }
        hm_destroy(h);
        fclose(f);
    }
    free(pcm);
    return rc;
}
