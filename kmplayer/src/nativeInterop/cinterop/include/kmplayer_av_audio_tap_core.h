#ifndef KMPLAYER_AV_AUDIO_TAP_CORE_H
#define KMPLAYER_AV_AUDIO_TAP_CORE_H

#include <math.h>
#include <stdint.h>

#define KMPLAYER_AV_TAP_CAPACITY 65536u

typedef struct kmplayer_av_ring {
    float samples[KMPLAYER_AV_TAP_CAPACITY];
    uint32_t read_pos;
    uint32_t write_pos;
    double buffered_until;
    int sample_rate_hz;
} kmplayer_av_ring;

static inline void km_av_ring_init(kmplayer_av_ring *ring) {
    ring->read_pos = 0u;
    ring->write_pos = 0u;
    ring->buffered_until = (double)NAN;
    ring->sample_rate_hz = 0;
}

static inline void km_av_ring_reset(kmplayer_av_ring *ring) {
    ring->read_pos = 0u;
    ring->write_pos = 0u;
    ring->buffered_until = (double)NAN;
}

static inline void km_av_ring_begin_block(
    kmplayer_av_ring *ring,
    int sample_rate_hz,
    double start_seconds,
    uint32_t frame_count
) {
    if (!ring || sample_rate_hz <= 0 || frame_count == 0u) return;
    if (ring->sample_rate_hz != sample_rate_hz) {
        km_av_ring_reset(ring);
        ring->sample_rate_hz = sample_rate_hz;
    }
    if (isfinite(start_seconds)) {
        if (isfinite(ring->buffered_until) && fabs(start_seconds - ring->buffered_until) > 0.02) {
            km_av_ring_reset(ring);
        }
        ring->buffered_until = start_seconds + (double)frame_count / (double)sample_rate_hz;
    } else if (isfinite(ring->buffered_until)) {
        ring->buffered_until += (double)frame_count / (double)sample_rate_hz;
    }
}

static inline void km_av_ring_push(kmplayer_av_ring *ring, float mono) {
    if (!isfinite(mono)) mono = 0.0f;
    if (mono > 1.0f) mono = 1.0f;
    if (mono < -1.0f) mono = -1.0f;
    ring->samples[ring->write_pos % KMPLAYER_AV_TAP_CAPACITY] = mono;
    ring->write_pos++;
    if (ring->write_pos - ring->read_pos > KMPLAYER_AV_TAP_CAPACITY) {
        ring->read_pos = ring->write_pos - KMPLAYER_AV_TAP_CAPACITY;
    }
}

static inline int km_av_ring_copy(
    kmplayer_av_ring *ring,
    float *destination,
    int capacity,
    int *sample_rate_hz,
    double playback_time_seconds
) {
    if (!ring || !destination || capacity <= 0) return 0;
    uint32_t available = ring->write_pos - ring->read_pos;
    uint32_t count = available < (uint32_t)capacity ? available : (uint32_t)capacity;
    int rate = ring->sample_rate_hz;
    if (count > 0u && rate > 0 && isfinite(ring->buffered_until) &&
        isfinite(playback_time_seconds) && playback_time_seconds >= 0.0) {
        double due = (double)available + floor((playback_time_seconds - ring->buffered_until) * (double)rate + 0.5);
        if (due < 0.0) due = 0.0;
        if (due < (double)count) count = (uint32_t)due;
    }
    for (uint32_t i = 0u; i < count; ++i) {
        destination[i] = ring->samples[(ring->read_pos + i) % KMPLAYER_AV_TAP_CAPACITY];
    }
    ring->read_pos += count;
    if (sample_rate_hz) *sample_rate_hz = rate > 0 ? rate : 0;
    return (int)count;
}

static inline void km_av_capture_float32_planar(
    kmplayer_av_ring *ring,
    const float *const *planes,
    uint32_t channels,
    uint32_t frames
) {
    if (!ring || !planes || channels == 0u || frames == 0u) return;
    for (uint32_t i = 0u; i < frames; ++i) {
        float sum = 0.0f;
        for (uint32_t c = 0u; c < channels; ++c) {
            float s = planes[c] ? planes[c][i] : 0.0f;
            if (isfinite(s)) sum += s;
        }
        km_av_ring_push(ring, sum / (float)channels);
    }
}

static inline void km_av_capture_float32_interleaved(
    kmplayer_av_ring *ring,
    const float *samples,
    uint32_t channels,
    uint32_t frames
) {
    if (!ring || !samples || channels == 0u || frames == 0u) return;
    for (uint32_t i = 0u; i < frames; ++i) {
        float sum = 0.0f;
        const float *frame = samples + i * channels;
        for (uint32_t c = 0u; c < channels; ++c) {
            float s = frame[c];
            if (isfinite(s)) sum += s;
        }
        km_av_ring_push(ring, sum / (float)channels);
    }
}

static inline void km_av_capture_int16_planar(
    kmplayer_av_ring *ring,
    const int16_t *const *planes,
    uint32_t channels,
    uint32_t frames
) {
    if (!ring || !planes || channels == 0u || frames == 0u) return;
    for (uint32_t i = 0u; i < frames; ++i) {
        float sum = 0.0f;
        for (uint32_t c = 0u; c < channels; ++c) {
            int16_t s = planes[c] ? planes[c][i] : 0;
            sum += (float)s / 32768.0f;
        }
        km_av_ring_push(ring, sum / (float)channels);
    }
}

static inline void km_av_capture_int16_interleaved(
    kmplayer_av_ring *ring,
    const int16_t *samples,
    uint32_t channels,
    uint32_t frames
) {
    if (!ring || !samples || channels == 0u || frames == 0u) return;
    for (uint32_t i = 0u; i < frames; ++i) {
        float sum = 0.0f;
        const int16_t *frame = samples + i * channels;
        for (uint32_t c = 0u; c < channels; ++c) {
            sum += (float)frame[c] / 32768.0f;
        }
        km_av_ring_push(ring, sum / (float)channels);
    }
}

static inline void km_av_capture_int32_planar(
    kmplayer_av_ring *ring,
    const int32_t *const *planes,
    uint32_t channels,
    uint32_t frames
) {
    if (!ring || !planes || channels == 0u || frames == 0u) return;
    for (uint32_t i = 0u; i < frames; ++i) {
        double sum = 0.0;
        for (uint32_t c = 0u; c < channels; ++c) {
            int32_t s = planes[c] ? planes[c][i] : 0;
            sum += (double)s / 2147483648.0;
        }
        km_av_ring_push(ring, (float)(sum / (double)channels));
    }
}

static inline void km_av_capture_int32_interleaved(
    kmplayer_av_ring *ring,
    const int32_t *samples,
    uint32_t channels,
    uint32_t frames
) {
    if (!ring || !samples || channels == 0u || frames == 0u) return;
    for (uint32_t i = 0u; i < frames; ++i) {
        double sum = 0.0;
        const int32_t *frame = samples + i * channels;
        for (uint32_t c = 0u; c < channels; ++c) {
            sum += (double)frame[c] / 2147483648.0;
        }
        km_av_ring_push(ring, (float)(sum / (double)channels));
    }
}

static inline void km_av_boost_float32(float *samples, uint32_t count, float gain) {
    if (!samples || gain <= 1.0f) return;
    for (uint32_t i = 0u; i < count; ++i) {
        float v = samples[i];
        v = isfinite(v) ? v * gain : 0.0f;
        if (v > 1.0f) v = 1.0f;
        if (v < -1.0f) v = -1.0f;
        samples[i] = v;
    }
}

static inline void km_av_boost_int16(int16_t *samples, uint32_t count, float gain) {
    if (!samples || gain <= 1.0f) return;
    for (uint32_t i = 0u; i < count; ++i) {
        long scaled = lrintf((float)samples[i] * gain);
        if (scaled > 32767L) scaled = 32767L;
        if (scaled < -32768L) scaled = -32768L;
        samples[i] = (int16_t)scaled;
    }
}

static inline void km_av_boost_int32(int32_t *samples, uint32_t count, float gain) {
    if (!samples || gain <= 1.0f) return;
    double dgain = (double)gain;
    for (uint32_t i = 0u; i < count; ++i) {
        double scaled = (double)samples[i] * dgain;
        if (!isfinite(scaled)) scaled = 0.0;
        if (scaled > 2147483647.0) scaled = 2147483647.0;
        if (scaled < -2147483648.0) scaled = -2147483648.0;
        long long rounded = llround(scaled);
        if (rounded > 2147483647LL) rounded = 2147483647LL;
        if (rounded < -2147483648LL) rounded = -2147483648LL;
        samples[i] = (int32_t)rounded;
    }
}

#endif
