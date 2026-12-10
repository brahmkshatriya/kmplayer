#include "kmplayer_gst_bridge.h"

#include <gst/app/gstappsink.h>
#include <gst/gst.h>
#include <gst/video/video.h>
#include <math.h>
#include <string.h>
#include <stdlib.h>

#define KMPLAYER_LEVEL_HISTORY 64

typedef struct {
    GstClockTime running_time;
    float peak;
} kmplayer_gst_level;

struct kmplayer_gst_player {
    GstElement *playbin;
    GstBus *bus;
    GstAppSink *video_sink;
    GstElement *spectrum;
    GstElement *level;
    kmplayer_gst_level levels[KMPLAYER_LEVEL_HISTORY];
    guint level_count;
    guint next_level;
    float spectrum_bands[4096];
    int spectrum_band_count;
    int spectrum_sample_rate;
    int64_t spectrum_running_time_us;
    float spectrum_peak;
    GstSample *last_sample;
    double speed;
    GMutex header_lock;
    GstStructure *extra_headers;
    gchar *user_agent;
    gchar *cookie;
    gulong source_setup_handler;
    gulong deep_element_handler;
};

static void kmplayer_copy_message(char *destination, size_t size, const char *source) {
    if (!destination || size == 0) return;
    if (!source) source = "";
    g_strlcpy(destination, source, size);
}

static int kmplayer_has_element(const char *name) {
    GstElementFactory *factory = gst_element_factory_find(name);
    if (!factory) return 0;
    gst_object_unref(factory);
    return 1;
}

static void kmplayer_gst_configure_http_element(kmplayer_gst_player *player, GstElement *element) {
    if (!player || !element) return;
    GObjectClass *klass = G_OBJECT_GET_CLASS(element);
    if (!klass) return;
    GParamSpec *extra_spec = g_object_class_find_property(klass, "extra-headers");
    GParamSpec *ua_spec = g_object_class_find_property(klass, "user-agent");
    GParamSpec *cookies_spec = g_object_class_find_property(klass, "cookies");
    if (!extra_spec && !ua_spec && !cookies_spec) return;

    const int has_cookies_prop = cookies_spec && G_PARAM_SPEC_VALUE_TYPE(cookies_spec) == G_TYPE_STRV;

    g_mutex_lock(&player->header_lock);
    if (has_cookies_prop) {
        if (player->cookie != NULL) {
            const gchar *cookies[2] = { player->cookie, NULL };
            g_object_set(G_OBJECT(element), "cookies", cookies, NULL);
        } else {
            g_object_set(G_OBJECT(element), "cookies", NULL, NULL);
        }
    }
    if (extra_spec && G_PARAM_SPEC_VALUE_TYPE(extra_spec) == GST_TYPE_STRUCTURE) {
        if (!has_cookies_prop && player->cookie != NULL) {
            GstStructure *combined = player->extra_headers
                ? gst_structure_copy(player->extra_headers)
                : gst_structure_new_empty("headers");
            if (combined) {
                GValue gval = G_VALUE_INIT;
                g_value_init(&gval, G_TYPE_STRING);
                g_value_set_string(&gval, player->cookie);
                gst_structure_set_value(combined, "Cookie", &gval);
                g_value_unset(&gval);
                g_object_set(G_OBJECT(element), "extra-headers", combined, NULL);
                gst_structure_free(combined);
            }
        } else {
            g_object_set(G_OBJECT(element), "extra-headers", player->extra_headers, NULL);
        }
    }
    if (ua_spec && G_PARAM_SPEC_VALUE_TYPE(ua_spec) == G_TYPE_STRING && player->user_agent != NULL) {
        g_object_set(G_OBJECT(element), "user-agent", player->user_agent, NULL);
    }
    g_mutex_unlock(&player->header_lock);
}

static void kmplayer_gst_on_source_setup(GstElement *playbin, GstElement *source, gpointer data) {
    (void)playbin;
    kmplayer_gst_configure_http_element((kmplayer_gst_player *)data, source);
}

static void kmplayer_gst_on_deep_element_added(GstBin *bin, GstBin *sub_bin, GstElement *element, gpointer data) {
    (void)bin;
    (void)sub_bin;
    kmplayer_gst_configure_http_element((kmplayer_gst_player *)data, element);
}

static void kmplayer_gst_replace_headers(
    kmplayer_gst_player *player,
    const char *const *header_names,
    const char *const *header_values,
    int header_count
) {
    GstStructure *next_headers = NULL;
    gchar *next_ua = NULL;
    gchar *next_cookie = NULL;
    for (int i = 0; i < header_count; ++i) {
        const char *name = header_names ? header_names[i] : NULL;
        const char *value = header_values ? header_values[i] : NULL;
        if (!name || !name[0] || !value) continue;
        if (g_ascii_strcasecmp(name, "User-Agent") == 0) {
            g_free(next_ua);
            next_ua = g_strdup(value);
        } else if (g_ascii_strcasecmp(name, "Cookie") == 0) {
            if (!next_cookie) {
                next_cookie = g_strdup(value);
            } else {
                gchar *joined = g_strconcat(next_cookie, "; ", value, NULL);
                g_free(next_cookie);
                next_cookie = joined;
            }
        } else {
            if (!next_headers) next_headers = gst_structure_new_empty("headers");
            if (next_headers) {
                GValue gval = G_VALUE_INIT;
                g_value_init(&gval, G_TYPE_STRING);
                g_value_set_string(&gval, value);
                gst_structure_set_value(next_headers, name, &gval);
                g_value_unset(&gval);
            }
        }
    }
    g_mutex_lock(&player->header_lock);
    if (player->extra_headers) gst_structure_free(player->extra_headers);
    if (player->user_agent) g_free(player->user_agent);
    if (player->cookie) g_free(player->cookie);
    player->extra_headers = next_headers;
    player->user_agent = next_ua;
    player->cookie = next_cookie;
    g_mutex_unlock(&player->header_lock);
}

static GstElement *kmplayer_gst_analysis_filter(kmplayer_gst_player *player) {
    GstElement *spectrum = gst_element_factory_make("spectrum", NULL);
    if (!spectrum) return NULL;
    gst_object_ref_sink(spectrum);
    player->spectrum = spectrum;
    g_object_set(spectrum, "post-messages", FALSE, "message-phase", FALSE, "threshold", -120, NULL);

    GstElement *level = gst_element_factory_make("level", NULL);
    if (!level) return spectrum;
    GstElement *bin = gst_bin_new(NULL);
    gst_bin_add_many(GST_BIN(bin), level, spectrum, NULL);
    if (!gst_element_link(level, spectrum)) {
        gst_object_unref(bin);
        return spectrum;
    }

    player->level = level;
    g_object_set(level, "post-messages", FALSE, NULL);
    GstPad *sink = gst_element_get_static_pad(level, "sink");
    GstPad *source = gst_element_get_static_pad(spectrum, "src");
    gst_element_add_pad(bin, gst_ghost_pad_new("sink", sink));
    gst_element_add_pad(bin, gst_ghost_pad_new("src", source));
    gst_object_unref(sink);
    gst_object_unref(source);
    gst_object_unref(spectrum);
    return gst_object_ref_sink(bin);
}

static void kmplayer_gst_record_level(kmplayer_gst_player *player, const GstStructure *structure) {
    GstClockTime running_time;
    if (!gst_structure_get_clock_time(structure, "running-time", &running_time) ||
        !GST_CLOCK_TIME_IS_VALID(running_time)) return;
    const GValue *value = gst_structure_get_value(structure, "peak");
    const GValueArray *peaks = value ? g_value_get_boxed(value) : NULL;
    if (!peaks || peaks->n_values == 0) return;

    double peak_db = -INFINITY;
    for (guint i = 0; i < peaks->n_values; i++)
        peak_db = fmax(peak_db, g_value_get_double(&peaks->values[i]));

    guint previous = (player->next_level + KMPLAYER_LEVEL_HISTORY - 1) % KMPLAYER_LEVEL_HISTORY;
    if (player->level_count && running_time <= player->levels[previous].running_time)
        player->level_count = 0;
    player->levels[player->next_level] =
        (kmplayer_gst_level){running_time, (float)fmin(1.0, pow(10.0, peak_db / 20.0))};
    player->next_level = (player->next_level + 1) % KMPLAYER_LEVEL_HISTORY;
    if (player->level_count < KMPLAYER_LEVEL_HISTORY) player->level_count++;
}

static float kmplayer_gst_spectrum_peak(
    const kmplayer_gst_player *player, GstClockTime running_time, GstClockTime duration
) {
    // Level is upstream of spectrum, so its messages can arrive several samples ahead.
    // Match the nearest interval and reject samples from unrelated intervals.
    if (!GST_CLOCK_TIME_IS_VALID(running_time) || !GST_CLOCK_TIME_IS_VALID(duration)) return NAN;
    GstClockTime closest = duration / 2;
    float peak = NAN;
    for (guint i = 0; i < player->level_count; i++) {
        guint index = (player->next_level + KMPLAYER_LEVEL_HISTORY - 1 - i) % KMPLAYER_LEVEL_HISTORY;
        kmplayer_gst_level level = player->levels[index];
        GstClockTime distance = running_time > level.running_time
            ? running_time - level.running_time : level.running_time - running_time;
        if (distance < closest) {
            closest = distance;
            peak = level.peak;
        }
    }
    return peak;
}

int kmplayer_gst_init(char *error_message, size_t error_message_size) {
    GError *error = NULL;
    if (gst_is_initialized()) return 1;
    if (!gst_init_check(NULL, NULL, &error)) {
        kmplayer_copy_message(error_message, error_message_size, error ? error->message : "gst_init_check failed");
        if (error) g_error_free(error);
        return 0;
    }
    return 1;
}

int kmplayer_gst_has_hls(void) {
    const int demux = kmplayer_has_element("hlsdemux2") || kmplayer_has_element("hlsdemux");
    const int http = kmplayer_has_element("souphttpsrc") || kmplayer_has_element("curlhttpsrc");
    return demux && http && kmplayer_has_element("playbin");
}

kmplayer_gst_player *kmplayer_gst_player_create(int audio_only, char *error_message, size_t error_message_size) {
    if (!kmplayer_gst_init(error_message, error_message_size)) return NULL;

    kmplayer_gst_player *player = (kmplayer_gst_player *)calloc(1, sizeof(kmplayer_gst_player));
    if (!player) {
        kmplayer_copy_message(error_message, error_message_size, "out of memory");
        return NULL;
    }

    player->playbin = gst_element_factory_make("playbin", NULL);
    if (!player->playbin) {
        kmplayer_copy_message(error_message, error_message_size, "GStreamer playbin is unavailable");
        free(player);
        return NULL;
    }
    g_mutex_init(&player->header_lock);
    player->source_setup_handler = g_signal_connect(
        player->playbin, "source-setup", G_CALLBACK(kmplayer_gst_on_source_setup), player);
    player->deep_element_handler = g_signal_connect(
        player->playbin, "deep-element-added", G_CALLBACK(kmplayer_gst_on_deep_element_added), player);
    player->bus = gst_element_get_bus(player->playbin);

    // Optional filters only post analysis messages while an analyzer is active.
    GstElement *analysis = kmplayer_gst_analysis_filter(player);
    if (analysis) {
        g_object_set(player->playbin, "audio-filter", analysis, NULL);
        gst_object_unref(analysis);
    }

    if (audio_only) {
        guint flags = 0;
        g_object_get(G_OBJECT(player->playbin), "flags", &flags, NULL);
        flags &= ~1u; /* GstPlayFlags::VIDEO */
        g_object_set(G_OBJECT(player->playbin), "flags", flags, NULL);
        player->speed = 1.0;
        return player;
    }

    GstElement *sink = gst_element_factory_make("appsink", NULL);
    if (!sink) {
        kmplayer_copy_message(error_message, error_message_size, "GStreamer appsink is unavailable");
        kmplayer_gst_player_destroy(player);
        return NULL;
    }
    GstCaps *caps = gst_caps_from_string("video/x-raw,format=BGRA");
    g_object_set(
        G_OBJECT(sink),
        "caps", caps,
        "emit-signals", FALSE,
        "sync", TRUE,
        "max-buffers", 2,
        "drop", TRUE,
        NULL
    );
    gst_caps_unref(caps);
    g_object_set(G_OBJECT(player->playbin), "video-sink", sink, NULL);
    player->video_sink = GST_APP_SINK(sink);
    player->speed = 1.0;
    return player;
}

void kmplayer_gst_player_destroy(kmplayer_gst_player *player) {
    if (!player) return;
    if (player->playbin) {
        if (player->source_setup_handler) {
            g_signal_handler_disconnect(player->playbin, player->source_setup_handler);
            player->source_setup_handler = 0;
        }
        if (player->deep_element_handler) {
            g_signal_handler_disconnect(player->playbin, player->deep_element_handler);
            player->deep_element_handler = 0;
        }
        gst_element_set_state(player->playbin, GST_STATE_NULL);
    }
    g_mutex_lock(&player->header_lock);
    if (player->extra_headers) {
        gst_structure_free(player->extra_headers);
        player->extra_headers = NULL;
    }
    if (player->user_agent) {
        g_free(player->user_agent);
        player->user_agent = NULL;
    }
    if (player->cookie) {
        g_free(player->cookie);
        player->cookie = NULL;
    }
    g_mutex_unlock(&player->header_lock);
    g_mutex_clear(&player->header_lock);
    if (player->last_sample) gst_sample_unref(player->last_sample);
    if (player->bus) gst_object_unref(player->bus);
    if (player->playbin) gst_object_unref(player->playbin);
    free(player);
}

int kmplayer_gst_player_load_with_headers(
    kmplayer_gst_player *player,
    const char *uri,
    const char *const *header_names,
    const char *const *header_values,
    int header_count,
    int play_when_ready
) {
    if (!player || !uri) return 0;
    gst_element_set_state(player->playbin, GST_STATE_NULL);
    if (player->last_sample) {
        gst_sample_unref(player->last_sample);
        player->last_sample = NULL;
    }
    kmplayer_gst_replace_headers(player, header_names, header_values, header_count);
    g_object_set(G_OBJECT(player->playbin), "uri", uri, NULL);
    player->speed = 1.0;
    GstStateChangeReturn result = gst_element_set_state(
        player->playbin,
        play_when_ready ? GST_STATE_PLAYING : GST_STATE_PAUSED
    );
    return result != GST_STATE_CHANGE_FAILURE;
}

int kmplayer_gst_player_load(kmplayer_gst_player *player, const char *uri, int play_when_ready) {
    return kmplayer_gst_player_load_with_headers(player, uri, NULL, NULL, 0, play_when_ready);
}

int kmplayer_gst_player_play(kmplayer_gst_player *player) {
    if (!player) return 0;
    return gst_element_set_state(player->playbin, GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE;
}

int kmplayer_gst_player_pause(kmplayer_gst_player *player) {
    if (!player) return 0;
    return gst_element_set_state(player->playbin, GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE;
}

int kmplayer_gst_player_stop(kmplayer_gst_player *player) {
    if (!player) return 0;
    return gst_element_set_state(player->playbin, GST_STATE_READY) != GST_STATE_CHANGE_FAILURE;
}

int kmplayer_gst_player_seek_ms(kmplayer_gst_player *player, int64_t position_ms) {
    if (!player) return 0;
    if (position_ms < 0) position_ms = 0;
    double rate = player->speed > 0.0 ? player->speed : 1.0;
    return gst_element_seek(
        player->playbin,
        rate,
        GST_FORMAT_TIME,
        GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE,
        GST_SEEK_TYPE_SET,
        (gint64)position_ms * GST_MSECOND,
        GST_SEEK_TYPE_NONE,
        GST_CLOCK_TIME_NONE
    );
}

int kmplayer_gst_player_set_volume(kmplayer_gst_player *player, double volume_0_to_1) {
    if (!player || !isfinite(volume_0_to_1) || volume_0_to_1 < 0.0 || volume_0_to_1 > 10.0) return 0;
    g_object_set(G_OBJECT(player->playbin), "volume", volume_0_to_1, NULL);
    return 1;
}

int kmplayer_gst_player_set_muted(kmplayer_gst_player *player, int muted) {
    if (!player) return 0;
    g_object_set(G_OBJECT(player->playbin), "mute", muted ? TRUE : FALSE, NULL);
    return 1;
}

int kmplayer_gst_player_set_spectrum(kmplayer_gst_player *player, int bands, int update_rate_hz) {
    if (!player || !player->spectrum) return 0;
    if (bands <= 0 || update_rate_hz <= 0) {
        g_object_set(G_OBJECT(player->spectrum), "post-messages", FALSE, NULL);
        if (player->level) g_object_set(player->level, "post-messages", FALSE, NULL);
        player->spectrum_band_count = 0;
        return 1;
    }
    if (bands > 4096) return 0;
    player->spectrum_band_count = 0;
    guint64 interval = GST_SECOND / update_rate_hz;
    if (player->level)
        g_object_set(player->level, "interval", interval, "post-messages", TRUE, NULL);
    g_object_set(G_OBJECT(player->spectrum),
        "post-messages", FALSE,
        "bands", (guint)bands,
        "interval", interval,
        "post-messages", TRUE, NULL);
    return 1;
}

int kmplayer_gst_player_copy_spectrum(kmplayer_gst_player *player,
    float *bands, int capacity, int *sample_rate_hz, int64_t *running_time_us, float *peak) {
    if (!player || !bands || capacity <= 0 || player->spectrum_band_count <= 0) return 0;
    int count = player->spectrum_band_count < capacity ? player->spectrum_band_count : capacity;
    memcpy(bands, player->spectrum_bands, (size_t)count * sizeof(float));
    if (sample_rate_hz) *sample_rate_hz = player->spectrum_sample_rate;
    if (running_time_us) *running_time_us = player->spectrum_running_time_us;
    if (peak) *peak = player->spectrum_peak;
    return count;
}

int64_t kmplayer_gst_player_running_time_us(kmplayer_gst_player *player) {
    if (!player) return -1;
    GstClockTime running_time = gst_element_get_current_running_time(player->playbin);
    return GST_CLOCK_TIME_IS_VALID(running_time) ? (int64_t)(running_time / GST_USECOND) : -1;
}

int kmplayer_gst_player_set_speed(kmplayer_gst_player *player, double speed) {
    if (!player || speed <= 0.0) return 0;

    gint64 position = GST_CLOCK_TIME_NONE;
    if (!gst_element_query_position(player->playbin, GST_FORMAT_TIME, &position)) return 0;

    GstEvent *event = gst_event_new_seek(
        speed,
        GST_FORMAT_TIME,
        GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE,
        GST_SEEK_TYPE_SET,
        position,
        GST_SEEK_TYPE_NONE,
        GST_CLOCK_TIME_NONE
    );
    if (!gst_element_send_event(player->playbin, event)) return 0;
    player->speed = speed;
    return 1;
}

int kmplayer_gst_player_set_video_enabled(kmplayer_gst_player *player, int enabled) {
    if (!player) return 0;
    guint flags = 0;
    g_object_get(G_OBJECT(player->playbin), "flags", &flags, NULL);

    if (enabled) {
        if (!player->video_sink) {
            GstElement *sink = gst_element_factory_make("appsink", NULL);
            if (!sink) return 0;
            GstCaps *caps = gst_caps_from_string("video/x-raw,format=BGRA");
            g_object_set(
                G_OBJECT(sink),
                "caps", caps,
                "emit-signals", FALSE,
                "sync", TRUE,
                "max-buffers", 2,
                "drop", TRUE,
                NULL
            );
            gst_caps_unref(caps);
            g_object_set(G_OBJECT(player->playbin), "video-sink", sink, NULL);
            player->video_sink = GST_APP_SINK(sink);
        }
        flags |= 1u;
        g_object_set(G_OBJECT(player->playbin), "flags", flags, NULL);
    } else {
        flags &= ~1u;
        g_object_set(G_OBJECT(player->playbin), "flags", flags, NULL);
        if (player->last_sample) {
            gst_sample_unref(player->last_sample);
            player->last_sample = NULL;
        }
        if (player->video_sink) {
            g_object_set(G_OBJECT(player->playbin), "video-sink", NULL, NULL);
            player->video_sink = NULL;
        }
    }
    return 1;
}

int64_t kmplayer_gst_player_position_ms(kmplayer_gst_player *player) {
    if (!player) return -1;
    gint64 position = GST_CLOCK_TIME_NONE;
    if (!gst_element_query_position(player->playbin, GST_FORMAT_TIME, &position) || position < 0) return -1;
    return (int64_t)(position / GST_MSECOND);
}

int64_t kmplayer_gst_player_duration_ms(kmplayer_gst_player *player) {
    if (!player) return -1;
    gint64 duration = GST_CLOCK_TIME_NONE;
    if (!gst_element_query_duration(player->playbin, GST_FORMAT_TIME, &duration) || duration < 0) return -1;
    return (int64_t)(duration / GST_MSECOND);
}

int64_t kmplayer_gst_player_buffered_end_ms(kmplayer_gst_player *player) {
    if (!player || !player->playbin) return -1;
    GstQuery *query = gst_query_new_buffering(GST_FORMAT_TIME);
    if (!gst_element_query(player->playbin, query)) {
        gst_query_unref(query);
        return -1;
    }
    const gint64 position = (gint64)kmplayer_gst_player_position_ms(player) * GST_MSECOND;
    int64_t end_ms = -1;
    const guint count = gst_query_get_n_buffering_ranges(query);
    for (guint i = 0; i < count; ++i) {
        gint64 start = -1, end = -1;
        if (gst_query_parse_nth_buffering_range(query, i, &start, &end) &&
            start <= position + 100 * GST_MSECOND && end >= position) {
            end_ms = (int64_t)(end / GST_MSECOND);
            break;
        }
    }
    gst_query_unref(query);
    return end_ms;
}

int kmplayer_gst_player_is_seekable(kmplayer_gst_player *player) {
    if (!player) return 0;
    GstQuery *query = gst_query_new_seeking(GST_FORMAT_TIME);
    if (!gst_element_query(player->playbin, query)) {
        gst_query_unref(query);
        return 0;
    }
    gboolean seekable = FALSE;
    gst_query_parse_seeking(query, NULL, &seekable, NULL, NULL);
    gst_query_unref(query);
    return seekable ? 1 : 0;
}

uintptr_t kmplayer_gst_player_pipeline(kmplayer_gst_player *player) {
    return player ? (uintptr_t)player->playbin : (uintptr_t)0;
}

static void kmplayer_clear_bgra(unsigned char *pixels, int width, int height, int stride) {
    if (!pixels || width <= 0 || height <= 0 || stride < width * 4) return;
    for (int y = 0; y < height; ++y) {
        unsigned char *row = pixels + (size_t)y * (size_t)stride;
        for (int x = 0; x < width; ++x) {
            row[(size_t)x * 4u + 0u] = 0;
            row[(size_t)x * 4u + 1u] = 0;
            row[(size_t)x * 4u + 2u] = 0;
            row[(size_t)x * 4u + 3u] = 255;
        }
    }
}

int kmplayer_gst_player_render_bgra(
    kmplayer_gst_player *player,
    void *pixels_void,
    int width,
    int height,
    int stride,
    int scale_mode
) {
    if (!player || !player->video_sink || !pixels_void || width <= 0 || height <= 0 || stride < width * 4) {
        return 0;
    }

    unsigned char *destination = (unsigned char *)pixels_void;
    kmplayer_clear_bgra(destination, width, height, stride);

    GstSample *sample = NULL;
    for (;;) {
        GstSample *next = gst_app_sink_try_pull_sample(player->video_sink, 0);
        if (!next) break;
        if (sample) gst_sample_unref(sample);
        sample = next;
    }
    if (sample) {
        if (player->last_sample) gst_sample_unref(player->last_sample);
        player->last_sample = sample;
    }
    if (!player->last_sample) return 1;

    GstCaps *caps = gst_sample_get_caps(player->last_sample);
    GstBuffer *buffer = gst_sample_get_buffer(player->last_sample);
    if (!caps || !buffer) return 0;

    GstVideoInfo info;
    if (!gst_video_info_from_caps(&info, caps)) return 0;
    GstVideoFrame frame;
    if (!gst_video_frame_map(&frame, &info, buffer, GST_MAP_READ)) return 0;

    const int src_width = GST_VIDEO_FRAME_WIDTH(&frame);
    const int src_height = GST_VIDEO_FRAME_HEIGHT(&frame);
    const int src_stride = GST_VIDEO_FRAME_PLANE_STRIDE(&frame, 0);
    const unsigned char *source = GST_VIDEO_FRAME_PLANE_DATA(&frame, 0);
    if (src_width <= 0 || src_height <= 0 || !source) {
        gst_video_frame_unmap(&frame);
        return 0;
    }

    if (scale_mode == 2) {
        for (int y = 0; y < height; ++y) {
            const int sy = (int)((long long)y * src_height / height);
            unsigned char *dst_row = destination + (size_t)y * (size_t)stride;
            const unsigned char *src_row = source + (size_t)sy * (size_t)src_stride;
            for (int x = 0; x < width; ++x) {
                const int sx = (int)((long long)x * src_width / width);
                memcpy(dst_row + (size_t)x * 4u, src_row + (size_t)sx * 4u, 4u);
            }
        }
    } else {
        const double sx_scale = (double)width / (double)src_width;
        const double sy_scale = (double)height / (double)src_height;
        const double scale = scale_mode == 1 ? fmax(sx_scale, sy_scale) : fmin(sx_scale, sy_scale);
        const double scaled_width = (double)src_width * scale;
        const double scaled_height = (double)src_height * scale;
        const double offset_x = ((double)width - scaled_width) * 0.5;
        const double offset_y = ((double)height - scaled_height) * 0.5;

        for (int y = 0; y < height; ++y) {
            const double source_y = ((double)y - offset_y) / scale;
            if (source_y < 0.0 || source_y >= src_height) continue;
            const int sy = (int)source_y;
            unsigned char *dst_row = destination + (size_t)y * (size_t)stride;
            const unsigned char *src_row = source + (size_t)sy * (size_t)src_stride;
            for (int x = 0; x < width; ++x) {
                const double source_x = ((double)x - offset_x) / scale;
                if (source_x < 0.0 || source_x >= src_width) continue;
                const int sx = (int)source_x;
                memcpy(dst_row + (size_t)x * 4u, src_row + (size_t)sx * 4u, 4u);
            }
        }
    }

    gst_video_frame_unmap(&frame);
    return 1;
}

int kmplayer_gst_player_poll_event(
    kmplayer_gst_player *player,
    char *message,
    size_t message_size,
    int *value,
    unsigned int timeout_ms
) {
    if (!player || !player->bus) return KMPLAYER_GST_EVENT_NONE;
    if (value) *value = 0;

    GstMessage *event = gst_bus_timed_pop_filtered(
        player->bus,
        (GstClockTime)timeout_ms * GST_MSECOND,
        GST_MESSAGE_ERROR |
        GST_MESSAGE_EOS |
        GST_MESSAGE_ASYNC_DONE |
        GST_MESSAGE_BUFFERING |
        GST_MESSAGE_TAG |
        GST_MESSAGE_ELEMENT
    );
    if (!event) return KMPLAYER_GST_EVENT_NONE;

    int result = KMPLAYER_GST_EVENT_NONE;
    switch (GST_MESSAGE_TYPE(event)) {
        case GST_MESSAGE_ERROR: {
            GError *error = NULL;
            gchar *debug = NULL;
            gst_message_parse_error(event, &error, &debug);
            kmplayer_copy_message(message, message_size, error ? error->message : "GStreamer playback error");
            if (error) g_error_free(error);
            g_free(debug);
            result = KMPLAYER_GST_EVENT_ERROR;
            break;
        }
        case GST_MESSAGE_EOS:
            result = KMPLAYER_GST_EVENT_ENDED;
            break;
        case GST_MESSAGE_ASYNC_DONE:
            result = KMPLAYER_GST_EVENT_READY;
            break;
        case GST_MESSAGE_BUFFERING: {
            gint percent = 0;
            gst_message_parse_buffering(event, &percent);
            if (value) *value = percent;
            result = KMPLAYER_GST_EVENT_BUFFERING;
            break;
        }
        case GST_MESSAGE_TAG: {
            GstTagList *tags = NULL;
            gst_message_parse_tag(event, &tags);
            gchar *title = NULL;
            if (tags && gst_tag_list_get_string(tags, GST_TAG_TITLE, &title)) {
                kmplayer_copy_message(message, message_size, title);
                result = KMPLAYER_GST_EVENT_TITLE;
            }
            g_free(title);
            if (tags) gst_tag_list_unref(tags);
            break;
        }
        case GST_MESSAGE_ELEMENT: {
            if (!player->spectrum) break;
            const GstStructure *structure = gst_message_get_structure(event);
            if (player->level && GST_MESSAGE_SRC(event) == GST_OBJECT(player->level)) {
                if (structure && gst_structure_has_name(structure, "level"))
                    kmplayer_gst_record_level(player, structure);
                break;
            }
            if (!structure || !gst_structure_has_name(structure, "spectrum")) break;
            const GValue *magnitudes = gst_structure_get_value(structure, "magnitude");
            if (!magnitudes || !GST_VALUE_HOLDS_LIST(magnitudes)) break;
            GstPad *pad = gst_element_get_static_pad(player->spectrum, "sink");
            GstCaps *caps = pad ? gst_pad_get_current_caps(pad) : NULL;
            int rate = 0;
            if (caps && gst_caps_get_size(caps) > 0)
                gst_structure_get_int(gst_caps_get_structure(caps, 0), "rate", &rate);
            if (caps) gst_caps_unref(caps);
            if (pad) gst_object_unref(pad);
            if (rate <= 0) break;
            guint count = gst_value_list_get_size(magnitudes);
            if (count > 4096) count = 4096;
            for (guint i = 0; i < count; i++) {
                const GValue *v = gst_value_list_get_value(magnitudes, i);
                player->spectrum_bands[i] = G_VALUE_HOLDS_FLOAT(v) ? g_value_get_float(v) :
                    G_VALUE_HOLDS_DOUBLE(v) ? (float)g_value_get_double(v) : -120.0f;
            }
            player->spectrum_band_count = (int)count;
            player->spectrum_sample_rate = rate;
            GstClockTime running_time = GST_CLOCK_TIME_NONE;
            GstClockTime duration = GST_CLOCK_TIME_NONE;
            gst_structure_get_clock_time(structure, "running-time", &running_time);
            gst_structure_get_clock_time(structure, "duration", &duration);
            player->spectrum_running_time_us = GST_CLOCK_TIME_IS_VALID(running_time)
                ? (int64_t)(running_time / GST_USECOND) : -1;
            player->spectrum_peak = kmplayer_gst_spectrum_peak(player, running_time, duration);
            result = KMPLAYER_GST_EVENT_SPECTRUM;
            break;
        }
        default:
            break;
    }

    gst_message_unref(event);
    return result;
}
