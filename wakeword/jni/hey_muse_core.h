/*
 * Shared wrapper over Meta's ww_runner, used by the JNI (hey_muse_jni.c) and
 * by the host proof tool (tools/ww_run_host.c) so both exercise the same code.
 *
 * It taps the runner's score hook (raw probability per 30 ms inference),
 * keeps the same 5-inference mean the SDK's ww_detector uses, records the
 * latest and maximum smoothed value, and optionally applies a custom
 * threshold on that mean with the detector's own rules (5 real values
 * needed, 2 s refractory, window cleared after a fire). Meta's sources are
 * not modified.
 */
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "ww_runner.h"

#define HM_WINDOW 5
#define HM_REFRACTORY_FRAMES 200   /* 2 s of 10 ms feature frames */
#define HM_STRIDE 3                /* feature frames per inference */

typedef struct {
    ww_runner_t *runner;
    float probs[HM_WINDOW];
    int count, head;
    int refractory;          /* custom detector only */
    float threshold;         /* <= 0: built-in sensitivity decides */
    float last_raw, last, max, max_raw;
    bool fired;              /* custom detector fired during this feed() */
    unsigned long inferences;
    void (*trace)(void *ctx, float raw, float smoothed);   /* optional */
    void *trace_ctx;
} hm_t;

static void hm_on_score(void *ctx, float p)
{
    hm_t *h = (hm_t *)ctx;
    h->inferences++;
    h->probs[h->head] = p;
    h->head = (h->head + 1) % HM_WINDOW;
    if (h->count < HM_WINDOW) {
        h->count++;
    }
    float mean = 0.0f;
    for (int i = 0; i < h->count; i++) {
        mean += h->probs[i];
    }
    mean = h->count == HM_WINDOW ? mean / HM_WINDOW : 0.0f;
    h->last_raw = p;
    h->last = mean;
    if (mean > h->max) {
        h->max = mean;
    }
    if (p > h->max_raw) {
        h->max_raw = p;
    }
    if (h->trace != NULL) {
        h->trace(h->trace_ctx, p, mean);
    }
    if (h->refractory > 0) {
        h->refractory -= HM_STRIDE;
    } else if (h->threshold > 0.0f && mean > h->threshold) {
        h->refractory = HM_REFRACTORY_FRAMES;
        h->count = 0;
        h->head = 0;
        h->fired = true;
    }
}

static hm_t *hm_create(int sensitivity)
{
    if (sensitivity < WW_SENSITIVITY_LOW || sensitivity > WW_SENSITIVITY_HIGH) {
        sensitivity = WW_SENSITIVITY_DEFAULT;
    }
    hm_t *h = (hm_t *)calloc(1, sizeof(*h));
    if (h == NULL) {
        return NULL;
    }
    ww_config_t cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.sample_rate_hz = 16000;
    cfg.sensitivity = (ww_sensitivity_t)sensitivity;
    cfg.vad = WW_VAD_ENERGY;
    h->runner = ww_runner_create(&cfg);
    if (h->runner == NULL || !ww_runner_ok(h->runner)) {
        if (h->runner != NULL) {
            ww_runner_destroy(h->runner);
        }
        free(h);
        return NULL;
    }
    ww_runner_set_score_hook(h->runner, hm_on_score, h);
    return h;
}

/* 1 when the wake word fired in this chunk, else 0; -1 if inference failed
 * (reset() reloads the model). */
static int hm_feed(hm_t *h, const int16_t *pcm, size_t frames)
{
    h->fired = false;
    bool wake = false;
    while (frames > 0) {   /* one second per native call, as wakeword.py does */
        size_t part = frames > 16000 ? 16000 : frames;
        if (ww_runner_feed(h->runner, pcm, part) == WW_EVENT_WAKE) {
            wake = true;
        }
        pcm += part;
        frames -= part;
    }
    if (!ww_runner_ok(h->runner)) {
        return -1;
    }
    return (h->threshold > 0.0f ? h->fired : wake) ? 1 : 0;
}

static void hm_reset(hm_t *h)
{
    ww_runner_reset(h->runner);
    memset(h->probs, 0, sizeof(h->probs));
    h->count = h->head = h->refractory = 0;
    h->last_raw = h->last = h->max = h->max_raw = 0.0f;
    h->fired = false;
}

static void hm_destroy(hm_t *h)
{
    ww_runner_set_score_hook(h->runner, NULL, NULL);
    ww_runner_destroy(h->runner);
    free(h);
}
