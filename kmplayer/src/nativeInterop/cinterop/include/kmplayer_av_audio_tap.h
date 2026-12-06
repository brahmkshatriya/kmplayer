#ifndef KMPLAYER_AV_AUDIO_TAP_H
#define KMPLAYER_AV_AUDIO_TAP_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef void kmplayer_av_audio_tap;

kmplayer_av_audio_tap *kmplayer_av_audio_tap_create(void);
void kmplayer_av_audio_tap_destroy(kmplayer_av_audio_tap *tap);
int kmplayer_av_audio_tap_attach(kmplayer_av_audio_tap *tap, void *av_player_item);
void kmplayer_av_audio_tap_detach(kmplayer_av_audio_tap *tap, void *av_player_item);
void kmplayer_av_audio_tap_set_enabled(kmplayer_av_audio_tap *tap, int enabled);
void kmplayer_av_audio_tap_set_gain(kmplayer_av_audio_tap *tap, float gain);
void kmplayer_av_audio_tap_reset(kmplayer_av_audio_tap *tap);
int kmplayer_av_audio_tap_copy_samples(
    kmplayer_av_audio_tap *tap,
    float *destination,
    int capacity,
    int *sample_rate_hz,
    double playback_time_seconds
);

#ifdef __cplusplus
}
#endif

#endif
