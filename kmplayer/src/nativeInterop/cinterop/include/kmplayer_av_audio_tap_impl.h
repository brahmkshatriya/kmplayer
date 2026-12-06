#ifndef KMPLAYER_AV_AUDIO_TAP_IMPL_H
#define KMPLAYER_AV_AUDIO_TAP_IMPL_H

#import <AVFoundation/AVFoundation.h>
#import <AudioToolbox/AudioToolbox.h>
#import <CoreMedia/CoreMedia.h>
#import <MediaToolbox/MediaToolbox.h>

#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>

#include "kmplayer_av_audio_tap.h"
#include "kmplayer_av_audio_tap_core.h"

#define KMPLAYER_AV_MAX_CHANNELS 8u

struct kmplayer_av_audio_tap_state {
    _Atomic int ref_count;
    _Atomic int analysis_enabled;
    _Atomic float gain;
    _Atomic uint64_t generation;
    pthread_mutex_t lock;
    kmplayer_av_ring ring;
};

struct kmplayer_av_tap_ctx {
    struct kmplayer_av_audio_tap_state *owner;
    uint64_t generation;
    AudioStreamBasicDescription format;
    int format_valid;
};

static inline struct kmplayer_av_audio_tap_state *km_av_state_retain(
    struct kmplayer_av_audio_tap_state *state
) {
    if (state) atomic_fetch_add_explicit(&state->ref_count, 1, memory_order_relaxed);
    return state;
}

static inline void km_av_state_release(struct kmplayer_av_audio_tap_state *state) {
    if (!state) return;
    if (atomic_fetch_sub_explicit(&state->ref_count, 1, memory_order_acq_rel) == 1) {
        pthread_mutex_destroy(&state->lock);
        free(state);
    }
}

static void km_av_tap_init(MTAudioProcessingTapRef tap, void *clientInfo, void **tapStorageOut) {
    (void)tap;
    *tapStorageOut = clientInfo;
}

static void km_av_tap_finalize(MTAudioProcessingTapRef tap) {
    struct kmplayer_av_tap_ctx *ctx =
        (struct kmplayer_av_tap_ctx *)MTAudioProcessingTapGetStorage(tap);
    if (!ctx) return;
    km_av_state_release(ctx->owner);
    free(ctx);
}

static void km_av_tap_prepare(
    MTAudioProcessingTapRef tap,
    CMItemCount maxFrames,
    const AudioStreamBasicDescription *processingFormat
) {
    (void)maxFrames;
    struct kmplayer_av_tap_ctx *ctx =
        (struct kmplayer_av_tap_ctx *)MTAudioProcessingTapGetStorage(tap);
    if (!ctx || !processingFormat) return;
    ctx->format = *processingFormat;
    ctx->format_valid = (processingFormat->mFormatID == kAudioFormatLinearPCM &&
        (processingFormat->mFormatFlags & kAudioFormatFlagIsBigEndian) == 0 &&
        processingFormat->mSampleRate > 0.0 &&
        processingFormat->mChannelsPerFrame > 0u &&
        processingFormat->mChannelsPerFrame <= KMPLAYER_AV_MAX_CHANNELS);
}

static void km_av_tap_unprepare(MTAudioProcessingTapRef tap) {
    struct kmplayer_av_tap_ctx *ctx =
        (struct kmplayer_av_tap_ctx *)MTAudioProcessingTapGetStorage(tap);
    if (ctx) ctx->format_valid = 0;
}

static void km_av_tap_capture_pcm(
    struct kmplayer_av_audio_tap_state *owner,
    const AudioStreamBasicDescription *format,
    const AudioBufferList *bufferList,
    uint32_t frames,
    double startSeconds
) {
    uint32_t channels = format->mChannelsPerFrame;
    if (channels == 0u || channels > KMPLAYER_AV_MAX_CHANNELS || frames == 0u) return;

    int sampleRate = (int)llround(format->mSampleRate);
    if (sampleRate <= 0) return;

    int isFloat = (format->mFormatFlags & kAudioFormatFlagIsFloat) != 0;
    int isSignedInt = (format->mFormatFlags & kAudioFormatFlagIsSignedInteger) != 0;
    uint32_t bits = format->mBitsPerChannel;
    if (!(isFloat && bits == 32u) && !(isSignedInt && (bits == 16u || bits == 32u))) return;

    int nonInterleaved = ((format->mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0) ||
        bufferList->mNumberBuffers > 1u;
    uint32_t sampleBytes = bits / 8u;

    if (nonInterleaved) {
        uint32_t planesCount = bufferList->mNumberBuffers < channels
            ? bufferList->mNumberBuffers : channels;
        if (planesCount == 0u) return;
        for (uint32_t p = 0u; p < planesCount; ++p) {
            if (!bufferList->mBuffers[p].mData ||
                bufferList->mBuffers[p].mDataByteSize < (uint64_t)frames * sampleBytes) {
                return;
            }
        }
        km_av_ring_begin_block(&owner->ring, sampleRate, startSeconds, frames);
        if (isFloat) {
            const float *planes[KMPLAYER_AV_MAX_CHANNELS] = {0};
            for (uint32_t p = 0u; p < planesCount; ++p) {
                planes[p] = (const float *)bufferList->mBuffers[p].mData;
            }
            km_av_capture_float32_planar(&owner->ring, planes, planesCount, frames);
        } else if (bits == 16u) {
            const int16_t *planes[KMPLAYER_AV_MAX_CHANNELS] = {0};
            for (uint32_t p = 0u; p < planesCount; ++p) {
                planes[p] = (const int16_t *)bufferList->mBuffers[p].mData;
            }
            km_av_capture_int16_planar(&owner->ring, planes, planesCount, frames);
        } else {
            const int32_t *planes[KMPLAYER_AV_MAX_CHANNELS] = {0};
            for (uint32_t p = 0u; p < planesCount; ++p) {
                planes[p] = (const int32_t *)bufferList->mBuffers[p].mData;
            }
            km_av_capture_int32_planar(&owner->ring, planes, planesCount, frames);
        }
    } else if (bufferList->mNumberBuffers >= 1u) {
        const AudioBuffer *buf = &bufferList->mBuffers[0];
        if (!buf->mData || buf->mDataByteSize < (uint64_t)frames * channels * sampleBytes) return;
        km_av_ring_begin_block(&owner->ring, sampleRate, startSeconds, frames);
        if (isFloat) {
            km_av_capture_float32_interleaved(
                &owner->ring, (const float *)buf->mData, channels, frames);
        } else if (bits == 16u) {
            km_av_capture_int16_interleaved(
                &owner->ring, (const int16_t *)buf->mData, channels, frames);
        } else {
            km_av_capture_int32_interleaved(
                &owner->ring, (const int32_t *)buf->mData, channels, frames);
        }
    }
}

static void km_av_tap_boost_pcm(
    const AudioStreamBasicDescription *format,
    AudioBufferList *bufferList,
    uint32_t frames,
    float gain
) {
    int isFloat = (format->mFormatFlags & kAudioFormatFlagIsFloat) != 0;
    int isSignedInt = (format->mFormatFlags & kAudioFormatFlagIsSignedInteger) != 0;
    uint32_t bits = format->mBitsPerChannel;
    if (!(isFloat && bits == 32u) && !(isSignedInt && (bits == 16u || bits == 32u))) return;
    uint32_t sampleBytes = bits / 8u;
    int nonInterleaved = ((format->mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0) ||
        bufferList->mNumberBuffers > 1u;
    uint32_t expectedSamples = nonInterleaved ? frames : frames * format->mChannelsPerFrame;

    for (UInt32 b = 0u; b < bufferList->mNumberBuffers; ++b) {
        AudioBuffer *buf = &bufferList->mBuffers[b];
        if (!buf->mData || buf->mDataByteSize < sampleBytes) continue;
        uint32_t availableSamples = buf->mDataByteSize / sampleBytes;
        uint32_t count = availableSamples < expectedSamples ? availableSamples : expectedSamples;
        if (isFloat) {
            km_av_boost_float32((float *)buf->mData, count, gain);
        } else if (bits == 16u) {
            km_av_boost_int16((int16_t *)buf->mData, count, gain);
        } else {
            km_av_boost_int32((int32_t *)buf->mData, count, gain);
        }
    }
}

static void km_av_tap_process(
    MTAudioProcessingTapRef tap,
    CMItemCount numberFrames,
    MTAudioProcessingTapFlags flags,
    AudioBufferList *bufferListInOut,
    CMItemCount *numberFramesOut,
    MTAudioProcessingTapFlags *flagsOut
) {
    (void)flags;
    struct kmplayer_av_tap_ctx *ctx =
        (struct kmplayer_av_tap_ctx *)MTAudioProcessingTapGetStorage(tap);
    CMTimeRange timeRange = kCMTimeRangeInvalid;
    CMItemCount frames = 0;
    MTAudioProcessingTapFlags sourceFlags = 0;
    OSStatus status = MTAudioProcessingTapGetSourceAudio(
        tap, numberFrames, bufferListInOut, &sourceFlags, &timeRange, &frames);
    if (flagsOut) *flagsOut = sourceFlags;
    if (numberFramesOut) *numberFramesOut = frames;
    if (status != noErr || frames <= 0 || !bufferListInOut || !ctx || !ctx->format_valid) return;

    struct kmplayer_av_audio_tap_state *owner = ctx->owner;
    if (!owner) return;
    if (atomic_load_explicit(&owner->generation, memory_order_acquire) != ctx->generation) return;

    if (atomic_load_explicit(&owner->analysis_enabled, memory_order_relaxed)) {
        if (pthread_mutex_trylock(&owner->lock) == 0) {
            double startSeconds = CMTIME_IS_NUMERIC(timeRange.start)
                ? CMTimeGetSeconds(timeRange.start)
                : (double)NAN;
            km_av_tap_capture_pcm(
                owner, &ctx->format, bufferListInOut, (uint32_t)frames, startSeconds);
            pthread_mutex_unlock(&owner->lock);
        }
    }

    float gain = atomic_load_explicit(&owner->gain, memory_order_relaxed);
    if (gain > 1.0f) {
        km_av_tap_boost_pcm(&ctx->format, bufferListInOut, (uint32_t)frames, gain);
    }
}

kmplayer_av_audio_tap *kmplayer_av_audio_tap_create(void) {
    struct kmplayer_av_audio_tap_state *state =
        (struct kmplayer_av_audio_tap_state *)calloc(1, sizeof(struct kmplayer_av_audio_tap_state));
    if (!state) return NULL;
    atomic_init(&state->ref_count, 1);
    atomic_init(&state->analysis_enabled, 0);
    atomic_init(&state->gain, 1.0f);
    atomic_init(&state->generation, 1ULL);
    if (pthread_mutex_init(&state->lock, NULL) != 0) {
        free(state);
        return NULL;
    }
    km_av_ring_init(&state->ring);
    return (kmplayer_av_audio_tap *)state;
}

void kmplayer_av_audio_tap_destroy(kmplayer_av_audio_tap *tap_ptr) {
    struct kmplayer_av_audio_tap_state *state = (struct kmplayer_av_audio_tap_state *)tap_ptr;
    if (!state) return;
    atomic_store_explicit(&state->analysis_enabled, 0, memory_order_relaxed);
    atomic_store_explicit(&state->gain, 1.0f, memory_order_relaxed);
    atomic_fetch_add_explicit(&state->generation, 1ULL, memory_order_acq_rel);
    km_av_state_release(state);
}

int kmplayer_av_audio_tap_attach(kmplayer_av_audio_tap *tap_ptr, void *av_player_item) {
    struct kmplayer_av_audio_tap_state *state = (struct kmplayer_av_audio_tap_state *)tap_ptr;
    if (!state || !av_player_item) return 0;

    @autoreleasepool {
        AVPlayerItem *item = (__bridge AVPlayerItem *)av_player_item;
        AVAssetTrack *audioTrack = nil;
        for (AVPlayerItemTrack *track in item.tracks) {
            AVAssetTrack *assetTrack = track.assetTrack;
            if (assetTrack && [assetTrack.mediaType isEqualToString:AVMediaTypeAudio]) {
                audioTrack = assetTrack;
                break;
            }
        }
        if (!audioTrack) return 0;

        struct kmplayer_av_tap_ctx *ctx =
            (struct kmplayer_av_tap_ctx *)calloc(1, sizeof(struct kmplayer_av_tap_ctx));
        if (!ctx) return 0;

        uint64_t nextGen = atomic_fetch_add_explicit(&state->generation, 1ULL, memory_order_acq_rel) + 1ULL;
        pthread_mutex_lock(&state->lock);
        km_av_ring_reset(&state->ring);
        pthread_mutex_unlock(&state->lock);

        ctx->owner = km_av_state_retain(state);
        ctx->generation = nextGen;

        MTAudioProcessingTapCallbacks callbacks = {
            .version = kMTAudioProcessingTapCallbacksVersion_0,
            .clientInfo = ctx,
            .init = km_av_tap_init,
            .finalize = km_av_tap_finalize,
            .prepare = km_av_tap_prepare,
            .unprepare = km_av_tap_unprepare,
            .process = km_av_tap_process,
        };
        MTAudioProcessingTapRef audioTap = NULL;
        OSStatus status = MTAudioProcessingTapCreate(
            kCFAllocatorDefault,
            &callbacks,
            kMTAudioProcessingTapCreationFlag_PreEffects,
            &audioTap
        );
        if (status != noErr || !audioTap) {
            km_av_state_release(state);
            free(ctx);
            return 0;
        }

        AVMutableAudioMixInputParameters *params =
            [AVMutableAudioMixInputParameters audioMixInputParametersWithTrack:audioTrack];
        params.audioTapProcessor = audioTap;
        CFRelease(audioTap);

        AVMutableAudioMix *audioMix = [AVMutableAudioMix audioMix];
        audioMix.inputParameters = @[params];
        item.audioMix = audioMix;
        return 1;
    }
}

void kmplayer_av_audio_tap_detach(kmplayer_av_audio_tap *tap_ptr, void *av_player_item) {
    struct kmplayer_av_audio_tap_state *state = (struct kmplayer_av_audio_tap_state *)tap_ptr;
    if (state) {
        atomic_fetch_add_explicit(&state->generation, 1ULL, memory_order_acq_rel);
        pthread_mutex_lock(&state->lock);
        km_av_ring_reset(&state->ring);
        pthread_mutex_unlock(&state->lock);
    }
    if (av_player_item) {
        @autoreleasepool {
            AVPlayerItem *item = (__bridge AVPlayerItem *)av_player_item;
            item.audioMix = nil;
        }
    }
}

void kmplayer_av_audio_tap_set_enabled(kmplayer_av_audio_tap *tap_ptr, int enabled) {
    struct kmplayer_av_audio_tap_state *state = (struct kmplayer_av_audio_tap_state *)tap_ptr;
    if (!state) return;
    atomic_store_explicit(&state->analysis_enabled, enabled != 0 ? 1 : 0, memory_order_relaxed);
    pthread_mutex_lock(&state->lock);
    km_av_ring_reset(&state->ring);
    pthread_mutex_unlock(&state->lock);
}

void kmplayer_av_audio_tap_set_gain(kmplayer_av_audio_tap *tap_ptr, float gain) {
    struct kmplayer_av_audio_tap_state *state = (struct kmplayer_av_audio_tap_state *)tap_ptr;
    if (!state) return;
    if (!isfinite(gain) || gain < 1.0f) gain = 1.0f;
    if (gain > 10.0f) gain = 10.0f;
    atomic_store_explicit(&state->gain, gain, memory_order_relaxed);
}

void kmplayer_av_audio_tap_reset(kmplayer_av_audio_tap *tap_ptr) {
    struct kmplayer_av_audio_tap_state *state = (struct kmplayer_av_audio_tap_state *)tap_ptr;
    if (!state) return;
    pthread_mutex_lock(&state->lock);
    km_av_ring_reset(&state->ring);
    pthread_mutex_unlock(&state->lock);
}

int kmplayer_av_audio_tap_copy_samples(
    kmplayer_av_audio_tap *tap_ptr,
    float *destination,
    int capacity,
    int *sample_rate_hz,
    double playback_time_seconds
) {
    struct kmplayer_av_audio_tap_state *state = (struct kmplayer_av_audio_tap_state *)tap_ptr;
    if (!state || !atomic_load_explicit(&state->analysis_enabled, memory_order_relaxed)) {
        if (sample_rate_hz) *sample_rate_hz = 0;
        return 0;
    }
    pthread_mutex_lock(&state->lock);
    int copied = km_av_ring_copy(
        &state->ring, destination, capacity, sample_rate_hz, playback_time_seconds);
    pthread_mutex_unlock(&state->lock);
    return copied;
}

#endif
