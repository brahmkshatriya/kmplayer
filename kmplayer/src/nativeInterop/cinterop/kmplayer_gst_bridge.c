#include "kmplayer_gst_bridge.h"

#include <gst/app/gstappsink.h>
#include <gst/app/gstappsrc.h>
#include <gst/gst.h>
#include <gst/video/video.h>
#include <math.h>
#include <string.h>
#include <stdlib.h>

#define KMPLAYER_PCM_STACK_FRAMES 2048

typedef struct {
    kmplayer_gst_player *player;
    GstSegment segment;
    int has_segment;
    int sample_rate;
    int channels;
} kmplayer_gst_pcm_tap;

typedef struct {
    GMutex lock;
    GstStructure *extra_headers;
    gchar *user_agent;
    gchar *cookie;
} kmplayer_gst_header_bag;

typedef struct {
    kmplayer_gst_raw_callbacks cb;
    GMutex lock;
    int64_t offset;
    int destroyed;
} kmplayer_gst_raw_source;

typedef struct {
    kmplayer_gst_header_bag *headers;
    kmplayer_gst_raw_source *raw;
} kmplayer_gst_source_config;

struct kmplayer_gst_player {
    GstElement *playbin;
    GstElement *playbin_volume;
    GstBus *bus;
    GstAppSink *video_sink;

    GstElement *merged_pipeline;
    GstBus *merged_bus;
    GstElement *merged_volume;
    GstAppSink *merged_video_sink;
    kmplayer_gst_header_bag merged_audio_headers;
    kmplayer_gst_header_bag merged_video_headers;
    kmplayer_gst_raw_source *merged_audio_raw;
    kmplayer_gst_raw_source *merged_video_raw;
    kmplayer_gst_source_config merged_audio_cfg;
    kmplayer_gst_source_config merged_video_cfg;

    GMutex pcm_lock;
    gint pcm_enabled;
    kmplayer_gst_pcm_callback pcm_callback;
    void *pcm_user_data;

    GstSample *last_sample;
    double speed;
    double volume;
    int muted;
    int video_enabled;

    kmplayer_gst_header_bag playbin_headers;
    kmplayer_gst_raw_source *playbin_raw;
    GMutex bus_lock;
    GMutex audio_info_lock;
    GMutex missing_plugins_lock;
    int audio_bitrate_bps;
    int audio_sample_rate_hz;
    int audio_bit_depth;
    int audio_channel_count;
    char audio_codec[128];
    char missing_plugins[1024];
    char current_uri[1024];
    gulong source_setup_handler;
    gulong deep_element_handler;
};

static int kmplayer_has_element(const char *name);
static int kmplayer_has_autoplug_element(const char *name);

static void kmplayer_gst_reset_missing_plugins(kmplayer_gst_player *player) {
    if (!player) return;
    g_mutex_lock(&player->missing_plugins_lock);
    player->missing_plugins[0] = '\0';
    g_mutex_unlock(&player->missing_plugins_lock);
}

static void kmplayer_gst_set_current_uri(kmplayer_gst_player *player, const char *uri) {
    if (!player) return;
    g_mutex_lock(&player->missing_plugins_lock);
    g_strlcpy(player->current_uri, uri ? uri : "", sizeof(player->current_uri));
    g_mutex_unlock(&player->missing_plugins_lock);
}

static gboolean kmplayer_gst_uri_has_ext(const char *uri, const char *ext) {
    if (!uri || !uri[0] || !ext || !ext[0]) return FALSE;
    const char *end = uri + strlen(uri);
    const char *q = strchr(uri, '?');
    const char *h = strchr(uri, '#');
    if (q && q < end) end = q;
    if (h && h < end) end = h;
    size_t ext_len = strlen(ext);
    if ((size_t)(end - uri) < ext_len) return FALSE;
    return g_ascii_strncasecmp(end - ext_len, ext, ext_len) == 0;
}

static void kmplayer_gst_extract_debug_reason(const gchar *debug, char *out, size_t out_size) {
    if (!out || out_size == 0) return;
    out[0] = '\0';
    if (!debug || !debug[0]) return;
    const char *start = strchr(debug, '\n');
    if (start) {
        start++;
    } else {
        const char *colon = strstr(debug, "): ");
        if (colon) {
            const char *after = colon + 3;
            const char *last_colon = strstr(after, ": ");
            start = last_colon ? (last_colon + 2) : after;
        } else {
            const char *detail = strstr(debug, ": ");
            start = detail ? (detail + 2) : debug;
        }
    }
    while (*start == ' ' || *start == '\t' || *start == '\r' || *start == '\n') start++;
    size_t wi = 0;
    gboolean prev_sep = FALSE;
    for (const char *p = start; *p && wi + 1 < out_size; ++p) {
        char c = *p;
        if (c == '\r' || c == '\n') {
            if (!prev_sep && wi > 0) {
                if (wi + 2 < out_size) {
                    out[wi++] = ';';
                    out[wi++] = ' ';
                }
                prev_sep = TRUE;
            }
            continue;
        }
        if (c == '\t') c = ' ';
        if (c == ' ' && (wi == 0 || prev_sep || out[wi - 1] == ' ')) continue;
        out[wi++] = c;
        prev_sep = FALSE;
    }
    while (wi > 0 && (out[wi - 1] == ' ' || out[wi - 1] == ';')) wi--;
    out[wi] = '\0';
}

static void kmplayer_gst_format_missing_caps(const GstCaps *caps, char *out, size_t out_size) {
    if (!out || out_size == 0) return;
    out[0] = '\0';
    if (!caps || gst_caps_is_empty(caps)) return;
    const GstStructure *cs = gst_caps_get_structure(caps, 0);
    const char *media_type = cs ? gst_structure_get_name(cs) : NULL;
    if (media_type && media_type[0]) {
        gint mpeg_version = 0;
        gint layer = 0;
        const gboolean has_mpeg = gst_structure_get_int(cs, "mpegversion", &mpeg_version);
        const gboolean has_layer = gst_structure_get_int(cs, "layer", &layer);
        if (has_mpeg && has_layer) {
            g_snprintf(out, out_size, "%s, mpegversion=%d, layer=%d", media_type, mpeg_version, layer);
        } else if (has_mpeg) {
            g_snprintf(out, out_size, "%s, mpegversion=%d", media_type, mpeg_version);
        } else if (has_layer) {
            g_snprintf(out, out_size, "%s, layer=%d", media_type, layer);
        } else {
            g_strlcpy(out, media_type, out_size);
        }
        return;
    }
    gchar *caps_str = gst_caps_to_string(caps);
    if (caps_str) {
        g_strlcpy(out, caps_str, out_size);
        g_free(caps_str);
    }
}

static void kmplayer_gst_record_missing_plugin(kmplayer_gst_player *player, const GstStructure *s) {
    if (!player || !s || !gst_structure_has_name(s, "missing-plugin")) return;
    const char *type = gst_structure_get_string(s, "type");
    const char *name = gst_structure_get_string(s, "name");
    char detail_buf[256];
    detail_buf[0] = '\0';

    const GValue *detail_val = gst_structure_get_value(s, "detail");
    if (detail_val) {
        if (G_VALUE_HOLDS_STRING(detail_val)) {
            const char *ds = g_value_get_string(detail_val);
            if (ds) g_strlcpy(detail_buf, ds, sizeof(detail_buf));
        } else if (GST_VALUE_HOLDS_CAPS(detail_val)) {
            kmplayer_gst_format_missing_caps(gst_value_get_caps(detail_val), detail_buf, sizeof(detail_buf));
        } else {
            gchar *serialized = gst_value_serialize(detail_val);
            if (serialized) {
                g_strlcpy(detail_buf, serialized, sizeof(detail_buf));
                g_free(serialized);
            }
        }
    }

    const char *kind = (type && type[0]) ? type : "plugin";
    char entry[384];
    if (name && name[0] && detail_buf[0] && g_ascii_strcasecmp(name, detail_buf) != 0) {
        g_snprintf(entry, sizeof(entry), "%s: %s (%s)", kind, name, detail_buf);
    } else if (name && name[0]) {
        g_snprintf(entry, sizeof(entry), "%s: %s", kind, name);
    } else if (detail_buf[0]) {
        g_snprintf(entry, sizeof(entry), "%s: %s", kind, detail_buf);
    } else {
        g_snprintf(entry, sizeof(entry), "%s", kind);
    }

    g_mutex_lock(&player->missing_plugins_lock);
    if (!strstr(player->missing_plugins, entry)) {
        if (player->missing_plugins[0] != '\0') {
            g_strlcat(player->missing_plugins, "; ", sizeof(player->missing_plugins));
        }
        g_strlcat(player->missing_plugins, entry, sizeof(player->missing_plugins));
    }
    g_mutex_unlock(&player->missing_plugins_lock);
}

static void kmplayer_gst_format_error_message(
    kmplayer_gst_player *player,
    const char *src_name,
    const GError *error,
    const gchar *debug,
    char *message,
    size_t message_size
) {
    const char *base = (error && error->message && error->message[0])
        ? error->message
        : "GStreamer playback error";
    char missing[1024];
    char uri_copy[1024];
    missing[0] = '\0';
    uri_copy[0] = '\0';
    if (player) {
        g_mutex_lock(&player->missing_plugins_lock);
        g_strlcpy(missing, player->missing_plugins, sizeof(missing));
        g_strlcpy(uri_copy, player->current_uri, sizeof(uri_copy));
        g_mutex_unlock(&player->missing_plugins_lock);
    }
    if (!message || message_size == 0) return;
    if (missing[0] != '\0') {
        g_snprintf(message, message_size, "%s (missing: %s)", base, missing);
        return;
    }

    char reason[512];
    kmplayer_gst_extract_debug_reason(debug, reason, sizeof(reason));
    if (reason[0] != '\0' && g_ascii_strcasecmp(reason, base) == 0) {
        reason[0] = '\0';
    }

    const gboolean has_src = src_name != NULL && src_name[0] != '\0';
    const gboolean is_missing_flacparse =
        error &&
        error->domain == GST_STREAM_ERROR &&
        kmplayer_gst_uri_has_ext(uri_copy, ".flac") &&
        !kmplayer_has_autoplug_element("flacparse");

    if (is_missing_flacparse) {
        if (has_src && reason[0] != '\0') {
            g_snprintf(
                message,
                message_size,
                "%s (%s: %s; missing GStreamer plugin: flacparse / gst-plugins-good)",
                base,
                src_name,
                reason
            );
        } else if (reason[0] != '\0') {
            g_snprintf(
                message,
                message_size,
                "%s (%s; missing GStreamer plugin: flacparse / gst-plugins-good)",
                base,
                reason
            );
        } else {
            g_snprintf(
                message,
                message_size,
                "%s (missing GStreamer plugin: flacparse / gst-plugins-good)",
                base
            );
        }
        return;
    }

    if (has_src && reason[0] != '\0') {
        g_snprintf(message, message_size, "%s (%s: %s)", base, src_name, reason);
        return;
    }
    if (reason[0] != '\0') {
        g_snprintf(message, message_size, "%s (%s)", base, reason);
        return;
    }
    if (has_src) {
        g_snprintf(message, message_size, "%s (%s)", base, src_name);
        return;
    }
    g_strlcpy(message, base, message_size);
}

static void kmplayer_gst_reset_audio_info(kmplayer_gst_player *player) {
    if (!player) return;
    g_mutex_lock(&player->audio_info_lock);
    player->audio_bitrate_bps = 0;
    player->audio_sample_rate_hz = 0;
    player->audio_bit_depth = 0;
    player->audio_channel_count = 0;
    player->audio_codec[0] = '\0';
    g_mutex_unlock(&player->audio_info_lock);
}

static int kmplayer_gst_format_bit_depth(const char *fmt) {
    if (!fmt || !fmt[0]) return 0;
    if (strncmp(fmt, "S8", 2) == 0 || strncmp(fmt, "U8", 2) == 0) return 8;
    if (strncmp(fmt, "S16", 3) == 0 || strncmp(fmt, "U16", 3) == 0) return 16;
    if (strncmp(fmt, "S24", 3) == 0 || strncmp(fmt, "U24", 3) == 0) return 24;
    if (strncmp(fmt, "S32", 3) == 0 || strncmp(fmt, "U32", 3) == 0 || strncmp(fmt, "F32", 3) == 0) return 32;
    return 0;
}

static GstElement *kmplayer_active_pipeline(kmplayer_gst_player *player) {
    return player->merged_pipeline ? player->merged_pipeline : player->playbin;
}

static GstBus *kmplayer_active_bus_ref(kmplayer_gst_player *player) {
    g_mutex_lock(&player->bus_lock);
    GstBus *bus = player->merged_bus ? player->merged_bus : player->bus;
    if (bus) gst_object_ref(bus);
    g_mutex_unlock(&player->bus_lock);
    return bus;
}

static GstAppSink *kmplayer_active_video_sink(kmplayer_gst_player *player) {
    return player->merged_pipeline ? player->merged_video_sink : player->video_sink;
}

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

static int kmplayer_has_autoplug_element(const char *name) {
    GstElementFactory *factory = gst_element_factory_find(name);
    if (!factory) return 0;
    const guint rank = gst_plugin_feature_get_rank(GST_PLUGIN_FEATURE(factory));
    gst_object_unref(factory);
    return rank > GST_RANK_NONE ? 1 : 0;
}

static void kmplayer_header_bag_init(kmplayer_gst_header_bag *bag) {
    memset(bag, 0, sizeof(*bag));
    g_mutex_init(&bag->lock);
}

static void kmplayer_header_bag_replace(
    kmplayer_gst_header_bag *bag,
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
    g_mutex_lock(&bag->lock);
    if (bag->extra_headers) gst_structure_free(bag->extra_headers);
    if (bag->user_agent) g_free(bag->user_agent);
    if (bag->cookie) g_free(bag->cookie);
    bag->extra_headers = next_headers;
    bag->user_agent = next_ua;
    bag->cookie = next_cookie;
    g_mutex_unlock(&bag->lock);
}

static void kmplayer_header_bag_destroy(kmplayer_gst_header_bag *bag) {
    kmplayer_header_bag_replace(bag, NULL, NULL, 0);
    g_mutex_clear(&bag->lock);
}

static void kmplayer_gst_configure_http_element(kmplayer_gst_header_bag *bag, GstElement *element) {
    if (!bag || !element) return;
    GObjectClass *klass = G_OBJECT_GET_CLASS(element);
    if (!klass) return;
    GParamSpec *extra_spec = g_object_class_find_property(klass, "extra-headers");
    GParamSpec *ua_spec = g_object_class_find_property(klass, "user-agent");
    GParamSpec *cookies_spec = g_object_class_find_property(klass, "cookies");
    if (!extra_spec && !ua_spec && !cookies_spec) return;

    const int has_cookies_prop = cookies_spec && G_PARAM_SPEC_VALUE_TYPE(cookies_spec) == G_TYPE_STRV;

    g_mutex_lock(&bag->lock);
    if (has_cookies_prop) {
        if (bag->cookie != NULL) {
            const gchar *cookies[2] = { bag->cookie, NULL };
            g_object_set(G_OBJECT(element), "cookies", cookies, NULL);
        } else {
            g_object_set(G_OBJECT(element), "cookies", NULL, NULL);
        }
    }
    if (extra_spec && G_PARAM_SPEC_VALUE_TYPE(extra_spec) == GST_TYPE_STRUCTURE) {
        if (!has_cookies_prop && bag->cookie != NULL) {
            GstStructure *combined = bag->extra_headers
                ? gst_structure_copy(bag->extra_headers)
                : gst_structure_new_empty("headers");
            if (combined) {
                GValue gval = G_VALUE_INIT;
                g_value_init(&gval, G_TYPE_STRING);
                g_value_set_string(&gval, bag->cookie);
                gst_structure_set_value(combined, "Cookie", &gval);
                g_value_unset(&gval);
                g_object_set(G_OBJECT(element), "extra-headers", combined, NULL);
                gst_structure_free(combined);
            }
        } else {
            g_object_set(G_OBJECT(element), "extra-headers", bag->extra_headers, NULL);
        }
    }
    if (ua_spec && G_PARAM_SPEC_VALUE_TYPE(ua_spec) == G_TYPE_STRING && bag->user_agent != NULL) {
        g_object_set(G_OBJECT(element), "user-agent", bag->user_agent, NULL);
    }
    g_mutex_unlock(&bag->lock);
}

static kmplayer_gst_raw_source *kmplayer_raw_source_create(const kmplayer_gst_raw_callbacks *cb) {
    if (!cb || !cb->read) return NULL;
    kmplayer_gst_raw_source *src = (kmplayer_gst_raw_source *)calloc(1, sizeof(kmplayer_gst_raw_source));
    if (!src) return NULL;
    src->cb = *cb;
    src->offset = 0;
    src->destroyed = 0;
    g_mutex_init(&src->lock);
    return src;
}

static void kmplayer_raw_source_mark_destroyed(kmplayer_gst_raw_source *src) {
    if (!src) return;
    g_mutex_lock(&src->lock);
    src->destroyed = 1;
    g_mutex_unlock(&src->lock);
}

static void kmplayer_raw_source_free(kmplayer_gst_raw_source *src, int call_destroy) {
    if (!src) return;
    g_mutex_lock(&src->lock);
    src->destroyed = 1;
    void (*destroy_fn)(void *) = call_destroy ? src->cb.destroy : NULL;
    void *user_data = src->cb.user_data;
    src->cb.destroy = NULL;
    src->cb.user_data = NULL;
    g_mutex_unlock(&src->lock);
    if (destroy_fn) destroy_fn(user_data);
    g_mutex_clear(&src->lock);
    free(src);
}

static void kmplayer_gst_raw_need_data(GstAppSrc *appsrc, guint length, gpointer user_data) {
    kmplayer_gst_raw_source *raw = (kmplayer_gst_raw_source *)user_data;
    if (!raw) return;
    g_mutex_lock(&raw->lock);
    if (raw->destroyed || !raw->cb.read) {
        g_mutex_unlock(&raw->lock);
        return;
    }
    guint to_read = (length > 0 && length <= 65536u) ? length : 32768u;
    GstBuffer *buffer = gst_buffer_new_allocate(NULL, to_read, NULL);
    if (!buffer) {
        g_mutex_unlock(&raw->lock);
        gst_app_src_end_of_stream(appsrc);
        return;
    }
    GstMapInfo map;
    if (!gst_buffer_map(buffer, &map, GST_MAP_WRITE)) {
        gst_buffer_unref(buffer);
        g_mutex_unlock(&raw->lock);
        gst_app_src_end_of_stream(appsrc);
        return;
    }
    int n = raw->cb.read(raw->cb.user_data, map.data, (int)to_read);
    gst_buffer_unmap(buffer, &map);
    if (n <= 0) {
        gst_buffer_unref(buffer);
        g_mutex_unlock(&raw->lock);
        gst_app_src_end_of_stream(appsrc);
        return;
    }
    if ((guint)n < to_read) {
        gst_buffer_resize(buffer, 0, (gssize)n);
    }
    GST_BUFFER_OFFSET(buffer) = (guint64)raw->offset;
    raw->offset += n;
    GST_BUFFER_OFFSET_END(buffer) = (guint64)raw->offset;
    g_mutex_unlock(&raw->lock);
    gst_app_src_push_buffer(appsrc, buffer);
}

static gboolean kmplayer_gst_raw_seek_data(GstAppSrc *appsrc, guint64 offset, gpointer user_data) {
    (void)appsrc;
    kmplayer_gst_raw_source *raw = (kmplayer_gst_raw_source *)user_data;
    if (!raw) return FALSE;
    g_mutex_lock(&raw->lock);
    if (raw->destroyed || !raw->cb.seekable || !raw->cb.seek) {
        g_mutex_unlock(&raw->lock);
        return FALSE;
    }
    int ok = raw->cb.seek(raw->cb.user_data, (int64_t)offset);
    if (ok) raw->offset = (int64_t)offset;
    g_mutex_unlock(&raw->lock);
    return ok ? TRUE : FALSE;
}

static void kmplayer_gst_configure_appsrc(GstElement *source, kmplayer_gst_raw_source *raw) {
    if (!source || !raw || !GST_IS_APP_SRC(source)) return;
    GstAppSrc *appsrc = GST_APP_SRC(source);
    GstAppStreamType stream_type = GST_APP_STREAM_TYPE_STREAM;
    if (raw->cb.seekable) {
        stream_type = raw->cb.content_length >= 0
            ? GST_APP_STREAM_TYPE_RANDOM_ACCESS
            : GST_APP_STREAM_TYPE_SEEKABLE;
    }
    g_object_set(
        G_OBJECT(appsrc),
        "format", GST_FORMAT_BYTES,
        "size", (gint64)raw->cb.content_length,
        "stream-type", stream_type,
        NULL
    );
    g_signal_connect(appsrc, "need-data", G_CALLBACK(kmplayer_gst_raw_need_data), raw);
    if (raw->cb.seekable && raw->cb.seek) {
        g_signal_connect(appsrc, "seek-data", G_CALLBACK(kmplayer_gst_raw_seek_data), raw);
    }
}

static void kmplayer_gst_on_source_setup(GstElement *playbin, GstElement *source, gpointer data) {
    (void)playbin;
    kmplayer_gst_player *player = (kmplayer_gst_player *)data;
    if (!player || !source) return;
    if (player->playbin_raw && GST_IS_APP_SRC(source)) {
        kmplayer_gst_configure_appsrc(source, player->playbin_raw);
    } else {
        kmplayer_gst_configure_http_element(&player->playbin_headers, source);
    }
}

static void kmplayer_gst_on_deep_element_added(GstBin *bin, GstBin *sub_bin, GstElement *element, gpointer data) {
    (void)bin;
    (void)sub_bin;
    kmplayer_gst_player *player = (kmplayer_gst_player *)data;
    if (!player || player->playbin_raw) return;
    kmplayer_gst_configure_http_element(&player->playbin_headers, element);
}

static void kmplayer_gst_merged_source_setup(GstElement *decodebin, GstElement *source, gpointer data) {
    (void)decodebin;
    kmplayer_gst_source_config *cfg = (kmplayer_gst_source_config *)data;
    if (!cfg || !source) return;
    if (cfg->raw && GST_IS_APP_SRC(source)) {
        kmplayer_gst_configure_appsrc(source, cfg->raw);
    } else if (cfg->headers) {
        kmplayer_gst_configure_http_element(cfg->headers, source);
    }
}

static void kmplayer_gst_merged_deep_element_added(GstBin *bin, GstBin *sub_bin, GstElement *element, gpointer data) {
    (void)bin;
    (void)sub_bin;
    kmplayer_gst_source_config *cfg = (kmplayer_gst_source_config *)data;
    if (!cfg || cfg->raw || !cfg->headers) return;
    kmplayer_gst_configure_http_element(cfg->headers, element);
}

static void kmplayer_gst_link_matching_pad(GstElement *decodebin, GstPad *pad, gpointer data, const char *prefix) {
    (void)decodebin;
    GstElement *target = (GstElement *)data;
    if (!target || !pad) return;
    GstPad *sink_pad = gst_element_get_static_pad(target, "sink");
    if (!sink_pad) return;
    if (gst_pad_is_linked(sink_pad)) {
        gst_object_unref(sink_pad);
        return;
    }
    GstCaps *caps = gst_pad_get_current_caps(pad);
    if (!caps) caps = gst_pad_query_caps(pad, NULL);
    if (caps && gst_caps_get_size(caps) > 0) {
        const GstStructure *st = gst_caps_get_structure(caps, 0);
        const gchar *name = st ? gst_structure_get_name(st) : NULL;
        if (name && g_str_has_prefix(name, prefix)) {
            gst_pad_link(pad, sink_pad);
        }
    }
    if (caps) gst_caps_unref(caps);
    gst_object_unref(sink_pad);
}

static void kmplayer_gst_audio_pad_added(GstElement *decodebin, GstPad *pad, gpointer data) {
    kmplayer_gst_link_matching_pad(decodebin, pad, data, "audio/");
}

static void kmplayer_gst_video_pad_added(GstElement *decodebin, GstPad *pad, gpointer data) {
    kmplayer_gst_link_matching_pad(decodebin, pad, data, "video/");
}

static void kmplayer_gst_parse_pcm_caps(kmplayer_gst_pcm_tap *tap, const GstCaps *caps) {
    if (!tap || !caps || gst_caps_get_size(caps) == 0) return;
    const GstStructure *structure = gst_caps_get_structure(caps, 0);
    int rate = 0;
    int channels = 0;
    if (gst_structure_get_int(structure, "rate", &rate) && rate > 0) {
        tap->sample_rate = rate;
    }
    if (gst_structure_get_int(structure, "channels", &channels) && channels > 0) {
        tap->channels = channels;
    }
}

static GstPadProbeReturn kmplayer_gst_pcm_pad_probe(GstPad *pad, GstPadProbeInfo *info, gpointer user_data) {
    kmplayer_gst_pcm_tap *tap = (kmplayer_gst_pcm_tap *)user_data;
    if (!tap || !tap->player) return GST_PAD_PROBE_OK;

    if (GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM) {
        GstEvent *event = GST_PAD_PROBE_INFO_EVENT(info);
        if (!event) return GST_PAD_PROBE_OK;
        switch (GST_EVENT_TYPE(event)) {
            case GST_EVENT_CAPS: {
                GstCaps *caps = NULL;
                gst_event_parse_caps(event, &caps);
                kmplayer_gst_parse_pcm_caps(tap, caps);
                break;
            }
            case GST_EVENT_SEGMENT: {
                gst_event_copy_segment(event, &tap->segment);
                tap->has_segment = 1;
                break;
            }
            case GST_EVENT_FLUSH_STOP: {
                tap->has_segment = 0;
                break;
            }
            default:
                break;
        }
        return GST_PAD_PROBE_OK;
    }

    if (!(GST_PAD_PROBE_INFO_TYPE(info) & GST_PAD_PROBE_TYPE_BUFFER)) {
        return GST_PAD_PROBE_OK;
    }
    kmplayer_gst_player *player = tap->player;
    if (!g_atomic_int_get(&player->pcm_enabled)) {
        return GST_PAD_PROBE_OK;
    }

    if (tap->sample_rate <= 0 || tap->channels <= 0) {
        GstCaps *caps = gst_pad_get_current_caps(pad);
        kmplayer_gst_parse_pcm_caps(tap, caps);
        if (caps) gst_caps_unref(caps);
        if (tap->sample_rate <= 0 || tap->channels <= 0) return GST_PAD_PROBE_OK;
    }

    GstBuffer *buffer = GST_PAD_PROBE_INFO_BUFFER(info);
    if (!buffer) return GST_PAD_PROBE_OK;
    GstMapInfo map;
    if (!gst_buffer_map(buffer, &map, GST_MAP_READ)) return GST_PAD_PROBE_OK;

    const int channels = tap->channels;
    const size_t bytes_per_frame = (size_t)channels * sizeof(float);
    const size_t frames = bytes_per_frame > 0 ? map.size / bytes_per_frame : 0;
    if (frames > 0) {
        int64_t running_time_us = -1;
        GstClockTime pts = GST_BUFFER_PTS(buffer);
        if (tap->has_segment && GST_CLOCK_TIME_IS_VALID(pts)) {
            GstClockTime rt = gst_segment_to_running_time(&tap->segment, GST_FORMAT_TIME, pts);
            if (GST_CLOCK_TIME_IS_VALID(rt)) {
                running_time_us = (int64_t)(rt / GST_USECOND);
            }
        }

        float stack_mono[KMPLAYER_PCM_STACK_FRAMES];
        float *mono = frames <= KMPLAYER_PCM_STACK_FRAMES
            ? stack_mono
            : (float *)malloc(frames * sizeof(float));
        if (mono) {
            const float *src = (const float *)map.data;
            if (channels == 1) {
                memcpy(mono, src, frames * sizeof(float));
            } else {
                const float inv_channels = 1.0f / (float)channels;
                for (size_t i = 0; i < frames; i++) {
                    float sum = 0.0f;
                    const size_t base = i * (size_t)channels;
                    for (int c = 0; c < channels; c++) {
                        sum += src[base + (size_t)c];
                    }
                    mono[i] = sum * inv_channels;
                }
            }
            g_mutex_lock(&player->pcm_lock);
            if (player->pcm_callback) {
                player->pcm_callback(
                    player->pcm_user_data,
                    mono,
                    (int)frames,
                    tap->sample_rate,
                    running_time_us
                );
            }
            g_mutex_unlock(&player->pcm_lock);
            if (mono != stack_mono) free(mono);
        }
    }

    gst_buffer_unmap(buffer, &map);
    return GST_PAD_PROBE_OK;
}

static GstElement *kmplayer_gst_create_pcm_tap_filter(
    kmplayer_gst_player *player,
    GstElement **out_volume
) {
    if (out_volume) *out_volume = NULL;
    GstElement *convert = gst_element_factory_make("audioconvert", NULL);
    GstElement *capsfilter = gst_element_factory_make("capsfilter", NULL);
    if (!convert || !capsfilter) {
        if (convert) gst_object_unref(convert);
        if (capsfilter) gst_object_unref(capsfilter);
        return NULL;
    }
    GstCaps *caps = gst_caps_from_string("audio/x-raw,format=F32LE,layout=interleaved");
    g_object_set(G_OBJECT(capsfilter), "caps", caps, NULL);
    gst_caps_unref(caps);

    GstElement *volume = out_volume ? gst_element_factory_make("volume", NULL) : NULL;
    if (volume) {
        g_object_set(
            G_OBJECT(volume),
            "volume", player->volume,
            "mute", player->muted ? TRUE : FALSE,
            NULL
        );
    }

    GstElement *bin = gst_bin_new(NULL);
    if (volume) {
        gst_bin_add_many(GST_BIN(bin), convert, capsfilter, volume, NULL);
    } else {
        gst_bin_add_many(GST_BIN(bin), convert, capsfilter, NULL);
    }
    gboolean linked = volume
        ? gst_element_link_many(convert, capsfilter, volume, NULL)
        : gst_element_link(convert, capsfilter);
    if (!linked) {
        gst_object_unref(bin);
        return NULL;
    }

    GstPad *sink = gst_element_get_static_pad(convert, "sink");
    GstPad *probe_pad = gst_element_get_static_pad(capsfilter, "src");
    GstPad *source = volume
        ? gst_element_get_static_pad(volume, "src")
        : (probe_pad ? GST_PAD(gst_object_ref(probe_pad)) : NULL);
    kmplayer_gst_pcm_tap *tap = (kmplayer_gst_pcm_tap *)calloc(1, sizeof(kmplayer_gst_pcm_tap));
    if (!tap || !sink || !probe_pad || !source) {
        if (tap) free(tap);
        if (sink) gst_object_unref(sink);
        if (probe_pad) gst_object_unref(probe_pad);
        if (source) gst_object_unref(source);
        gst_object_unref(bin);
        return NULL;
    }
    tap->player = player;
    gst_pad_add_probe(
        probe_pad,
        GST_PAD_PROBE_TYPE_BUFFER | GST_PAD_PROBE_TYPE_EVENT_DOWNSTREAM,
        kmplayer_gst_pcm_pad_probe,
        tap,
        free
    );

    gst_element_add_pad(bin, gst_ghost_pad_new("sink", sink));
    gst_element_add_pad(bin, gst_ghost_pad_new("src", source));
    gst_object_unref(sink);
    gst_object_unref(probe_pad);
    gst_object_unref(source);
    if (out_volume && volume) {
        *out_volume = GST_ELEMENT(gst_object_ref(volume));
    }
    return gst_object_ref_sink(bin);
}

static void kmplayer_gst_teardown_merged(kmplayer_gst_player *player) {
    if (!player) return;
    kmplayer_raw_source_mark_destroyed(player->merged_audio_raw);
    kmplayer_raw_source_mark_destroyed(player->merged_video_raw);
    if (player->merged_pipeline) {
        gst_element_set_state(player->merged_pipeline, GST_STATE_NULL);
    }
    g_mutex_lock(&player->bus_lock);
    GstBus *old_bus = player->merged_bus;
    player->merged_bus = NULL;
    g_mutex_unlock(&player->bus_lock);
    if (old_bus) {
        gst_object_unref(old_bus);
    }
    if (player->merged_pipeline) {
        gst_object_unref(player->merged_pipeline);
        player->merged_pipeline = NULL;
    }
    player->merged_volume = NULL;
    player->merged_video_sink = NULL;
    if (player->merged_audio_raw) {
        kmplayer_raw_source_free(player->merged_audio_raw, 1);
        player->merged_audio_raw = NULL;
    }
    if (player->merged_video_raw) {
        kmplayer_raw_source_free(player->merged_video_raw, 1);
        player->merged_video_raw = NULL;
    }
    player->merged_audio_cfg.raw = NULL;
    player->merged_video_cfg.raw = NULL;
    kmplayer_header_bag_replace(&player->merged_audio_headers, NULL, NULL, 0);
    kmplayer_header_bag_replace(&player->merged_video_headers, NULL, NULL, 0);
}

static void kmplayer_gst_clear_playbin_raw(kmplayer_gst_player *player) {
    if (!player || !player->playbin_raw) return;
    kmplayer_raw_source_free(player->playbin_raw, 1);
    player->playbin_raw = NULL;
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
    kmplayer_header_bag_init(&player->playbin_headers);
    kmplayer_header_bag_init(&player->merged_audio_headers);
    kmplayer_header_bag_init(&player->merged_video_headers);
    g_mutex_init(&player->bus_lock);
    g_mutex_init(&player->pcm_lock);
    g_mutex_init(&player->audio_info_lock);
    g_mutex_init(&player->missing_plugins_lock);
    player->merged_audio_cfg.headers = &player->merged_audio_headers;
    player->merged_video_cfg.headers = &player->merged_video_headers;
    player->speed = 1.0;
    player->volume = 1.0;
    player->muted = 0;
    player->video_enabled = audio_only ? 0 : 1;

    player->source_setup_handler = g_signal_connect(
        player->playbin, "source-setup", G_CALLBACK(kmplayer_gst_on_source_setup), player);
    player->deep_element_handler = g_signal_connect(
        player->playbin, "deep-element-added", G_CALLBACK(kmplayer_gst_on_deep_element_added), player);
    player->bus = gst_element_get_bus(player->playbin);

    GstElement *analysis = kmplayer_gst_create_pcm_tap_filter(player, &player->playbin_volume);
    if (analysis) {
        g_object_set(player->playbin, "audio-filter", analysis, NULL);
        gst_object_unref(analysis);
    } else {
        GstElement *soft_volume = gst_element_factory_make("volume", NULL);
        if (soft_volume) {
            g_object_set(
                G_OBJECT(soft_volume),
                "volume", player->volume,
                "mute", player->muted ? TRUE : FALSE,
                NULL
            );
            gst_object_ref_sink(soft_volume);
            player->playbin_volume = GST_ELEMENT(gst_object_ref(soft_volume));
            g_object_set(player->playbin, "audio-filter", soft_volume, NULL);
            gst_object_unref(soft_volume);
        }
    }

    if (audio_only) {
        guint flags = 0;
        g_object_get(G_OBJECT(player->playbin), "flags", &flags, NULL);
        flags &= ~1u; /* GstPlayFlags::VIDEO */
        g_object_set(G_OBJECT(player->playbin), "flags", flags, NULL);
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
    return player;
}

void kmplayer_gst_player_wake_poll(kmplayer_gst_player *player) {
    if (!player) return;
    g_mutex_lock(&player->bus_lock);
    GstBus *main_bus = player->bus ? GST_BUS(gst_object_ref(player->bus)) : NULL;
    GstBus *merged_bus = player->merged_bus ? GST_BUS(gst_object_ref(player->merged_bus)) : NULL;
    g_mutex_unlock(&player->bus_lock);
    if (main_bus) {
        gst_bus_set_flushing(main_bus, TRUE);
        gst_object_unref(main_bus);
    }
    if (merged_bus) {
        gst_bus_set_flushing(merged_bus, TRUE);
        gst_object_unref(merged_bus);
    }
}

void kmplayer_gst_player_destroy(kmplayer_gst_player *player) {
    if (!player) return;
    kmplayer_gst_player_wake_poll(player);
    g_atomic_int_set(&player->pcm_enabled, 0);
    g_mutex_lock(&player->pcm_lock);
    player->pcm_callback = NULL;
    player->pcm_user_data = NULL;
    g_mutex_unlock(&player->pcm_lock);
    kmplayer_gst_teardown_merged(player);
    kmplayer_raw_source_mark_destroyed(player->playbin_raw);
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
    kmplayer_gst_clear_playbin_raw(player);
    kmplayer_header_bag_destroy(&player->playbin_headers);
    kmplayer_header_bag_destroy(&player->merged_audio_headers);
    kmplayer_header_bag_destroy(&player->merged_video_headers);
    if (player->last_sample) gst_sample_unref(player->last_sample);
    g_mutex_lock(&player->bus_lock);
    GstBus *main_bus = player->bus;
    player->bus = NULL;
    g_mutex_unlock(&player->bus_lock);
    if (main_bus) gst_object_unref(main_bus);
    g_mutex_clear(&player->bus_lock);
    g_mutex_clear(&player->pcm_lock);
    g_mutex_clear(&player->audio_info_lock);
    g_mutex_clear(&player->missing_plugins_lock);
    if (player->playbin_volume) {
        gst_object_unref(player->playbin_volume);
        player->playbin_volume = NULL;
    }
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
    kmplayer_gst_teardown_merged(player);
    gst_element_set_state(player->playbin, GST_STATE_NULL);
    kmplayer_gst_clear_playbin_raw(player);
    kmplayer_gst_reset_audio_info(player);
    kmplayer_gst_reset_missing_plugins(player);
    kmplayer_gst_set_current_uri(player, uri);
    if (player->last_sample) {
        gst_sample_unref(player->last_sample);
        player->last_sample = NULL;
    }
    kmplayer_header_bag_replace(&player->playbin_headers, header_names, header_values, header_count);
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

int kmplayer_gst_player_load_raw(
    kmplayer_gst_player *player,
    const kmplayer_gst_raw_callbacks *raw,
    int play_when_ready
) {
    if (!player || !raw || !raw->read) return 0;
    kmplayer_gst_raw_source *src = kmplayer_raw_source_create(raw);
    if (!src) return 0;

    kmplayer_gst_teardown_merged(player);
    gst_element_set_state(player->playbin, GST_STATE_NULL);
    kmplayer_gst_clear_playbin_raw(player);
    kmplayer_gst_reset_audio_info(player);
    kmplayer_gst_reset_missing_plugins(player);
    kmplayer_gst_set_current_uri(player, "appsrc://");
    if (player->last_sample) {
        gst_sample_unref(player->last_sample);
        player->last_sample = NULL;
    }
    kmplayer_header_bag_replace(&player->playbin_headers, NULL, NULL, 0);
    player->playbin_raw = src;
    g_object_set(G_OBJECT(player->playbin), "uri", "appsrc://", NULL);
    player->speed = 1.0;
    GstStateChangeReturn result = gst_element_set_state(
        player->playbin,
        play_when_ready ? GST_STATE_PLAYING : GST_STATE_PAUSED
    );
    if (result == GST_STATE_CHANGE_FAILURE) {
        gst_element_set_state(player->playbin, GST_STATE_NULL);
        player->playbin_raw = NULL;
        kmplayer_raw_source_free(src, 0);
        return 0;
    }
    return 1;
}

int kmplayer_gst_player_load_merged(
    kmplayer_gst_player *player,
    const char *audio_uri,
    const char *const *audio_header_names,
    const char *const *audio_header_values,
    int audio_header_count,
    const kmplayer_gst_raw_callbacks *audio_raw,
    const char *video_uri,
    const char *const *video_header_names,
    const char *const *video_header_values,
    int video_header_count,
    const kmplayer_gst_raw_callbacks *video_raw,
    int play_when_ready
) {
    if (!player) return 0;
    if (!audio_raw && !audio_uri) return 0;
    if (!video_raw && !video_uri) return 0;

    kmplayer_gst_raw_source *a_raw = audio_raw ? kmplayer_raw_source_create(audio_raw) : NULL;
    kmplayer_gst_raw_source *v_raw = video_raw ? kmplayer_raw_source_create(video_raw) : NULL;
    if ((audio_raw && !a_raw) || (video_raw && !v_raw)) {
        kmplayer_raw_source_free(a_raw, 0);
        kmplayer_raw_source_free(v_raw, 0);
        return 0;
    }

    kmplayer_gst_teardown_merged(player);
    gst_element_set_state(player->playbin, GST_STATE_NULL);
    kmplayer_gst_clear_playbin_raw(player);
    kmplayer_gst_reset_audio_info(player);
    kmplayer_gst_reset_missing_plugins(player);
    kmplayer_gst_set_current_uri(player, audio_uri ? audio_uri : (video_uri ? video_uri : "appsrc://"));
    if (player->last_sample) {
        gst_sample_unref(player->last_sample);
        player->last_sample = NULL;
    }

    GstElement *pipe = gst_pipeline_new("kmplayer-merged");
    GstElement *audio_decode = gst_element_factory_make("uridecodebin", NULL);
    GstElement *audio_queue = gst_element_factory_make("queue", NULL);
    GstElement *audio_convert = gst_element_factory_make("audioconvert", NULL);
    GstElement *audio_resample = gst_element_factory_make("audioresample", NULL);
    GstElement *volume = gst_element_factory_make("volume", NULL);
    GstElement *audio_sink = gst_element_factory_make("autoaudiosink", NULL);
    GstElement *video_decode = gst_element_factory_make("uridecodebin", NULL);
    GstElement *video_queue = gst_element_factory_make("queue", NULL);
    GstElement *video_convert = gst_element_factory_make("videoconvert", NULL);
    GstElement *video_sink = gst_element_factory_make("appsink", NULL);

    if (!pipe || !audio_decode || !audio_queue || !audio_convert || !audio_resample ||
        !volume || !audio_sink || !video_decode || !video_queue || !video_convert || !video_sink) {
        if (pipe) gst_object_unref(pipe);
        if (audio_decode) gst_object_unref(audio_decode);
        if (audio_queue) gst_object_unref(audio_queue);
        if (audio_convert) gst_object_unref(audio_convert);
        if (audio_resample) gst_object_unref(audio_resample);
        if (volume) gst_object_unref(volume);
        if (audio_sink) gst_object_unref(audio_sink);
        if (video_decode) gst_object_unref(video_decode);
        if (video_queue) gst_object_unref(video_queue);
        if (video_convert) gst_object_unref(video_convert);
        if (video_sink) gst_object_unref(video_sink);
        kmplayer_raw_source_free(a_raw, 0);
        kmplayer_raw_source_free(v_raw, 0);
        return 0;
    }

    GstElement *analysis = kmplayer_gst_create_pcm_tap_filter(player, NULL);

    GstCaps *caps = gst_caps_from_string("video/x-raw,format=BGRA");
    g_object_set(
        G_OBJECT(video_sink),
        "caps", caps,
        "emit-signals", FALSE,
        "sync", TRUE,
        "max-buffers", 2,
        "drop", TRUE,
        NULL
    );
    gst_caps_unref(caps);

    g_object_set(G_OBJECT(volume), "volume", player->volume, "mute", player->muted ? TRUE : FALSE, NULL);

    gst_bin_add_many(
        GST_BIN(pipe),
        audio_decode, audio_queue, audio_convert, audio_resample, volume, audio_sink,
        video_decode, video_queue, video_convert, video_sink,
        NULL
    );
    gboolean linked = gst_element_link_many(audio_queue, audio_convert, audio_resample, NULL);
    if (linked && analysis) {
        gst_bin_add(GST_BIN(pipe), analysis);
        linked = gst_element_link_many(audio_resample, analysis, volume, audio_sink, NULL);
    } else if (linked) {
        linked = gst_element_link_many(audio_resample, volume, audio_sink, NULL);
    } else if (analysis) {
        gst_object_unref(analysis);
    }
    if (linked) {
        linked = gst_element_link_many(video_queue, video_convert, video_sink, NULL);
    }
    if (!linked) {
        gst_object_unref(pipe);
        kmplayer_raw_source_free(a_raw, 0);
        kmplayer_raw_source_free(v_raw, 0);
        return 0;
    }

    kmplayer_header_bag_replace(&player->merged_audio_headers, audio_header_names, audio_header_values, audio_header_count);
    kmplayer_header_bag_replace(&player->merged_video_headers, video_header_names, video_header_values, video_header_count);
    player->merged_audio_raw = a_raw;
    player->merged_video_raw = v_raw;
    player->merged_audio_cfg.raw = a_raw;
    player->merged_video_cfg.raw = v_raw;

    g_signal_connect(audio_decode, "pad-added", G_CALLBACK(kmplayer_gst_audio_pad_added), audio_queue);
    g_signal_connect(audio_decode, "source-setup", G_CALLBACK(kmplayer_gst_merged_source_setup), &player->merged_audio_cfg);
    g_signal_connect(audio_decode, "deep-element-added", G_CALLBACK(kmplayer_gst_merged_deep_element_added), &player->merged_audio_cfg);
    g_object_set(G_OBJECT(audio_decode), "uri", a_raw ? "appsrc://" : audio_uri, NULL);

    g_signal_connect(video_decode, "pad-added", G_CALLBACK(kmplayer_gst_video_pad_added), video_queue);
    g_signal_connect(video_decode, "source-setup", G_CALLBACK(kmplayer_gst_merged_source_setup), &player->merged_video_cfg);
    g_signal_connect(video_decode, "deep-element-added", G_CALLBACK(kmplayer_gst_merged_deep_element_added), &player->merged_video_cfg);
    g_object_set(G_OBJECT(video_decode), "uri", v_raw ? "appsrc://" : video_uri, NULL);

    player->merged_pipeline = pipe;
    g_mutex_lock(&player->bus_lock);
    player->merged_bus = gst_element_get_bus(pipe);
    g_mutex_unlock(&player->bus_lock);
    player->merged_volume = volume;
    player->merged_video_sink = GST_APP_SINK(video_sink);
    player->speed = 1.0;

    GstStateChangeReturn result = gst_element_set_state(
        pipe,
        play_when_ready ? GST_STATE_PLAYING : GST_STATE_PAUSED
    );
    if (result == GST_STATE_CHANGE_FAILURE) {
        gst_element_set_state(pipe, GST_STATE_NULL);
        g_mutex_lock(&player->bus_lock);
        GstBus *failed_bus = player->merged_bus;
        player->merged_bus = NULL;
        g_mutex_unlock(&player->bus_lock);
        if (failed_bus) gst_object_unref(failed_bus);
        gst_object_unref(pipe);
        player->merged_pipeline = NULL;
        player->merged_volume = NULL;
        player->merged_video_sink = NULL;
        player->merged_audio_raw = NULL;
        player->merged_video_raw = NULL;
        player->merged_audio_cfg.raw = NULL;
        player->merged_video_cfg.raw = NULL;
        kmplayer_raw_source_free(a_raw, 0);
        kmplayer_raw_source_free(v_raw, 0);
        return 0;
    }
    return 1;
}

int kmplayer_gst_player_play(kmplayer_gst_player *player) {
    if (!player) return 0;
    return gst_element_set_state(kmplayer_active_pipeline(player), GST_STATE_PLAYING) != GST_STATE_CHANGE_FAILURE;
}

int kmplayer_gst_player_pause(kmplayer_gst_player *player) {
    if (!player) return 0;
    return gst_element_set_state(kmplayer_active_pipeline(player), GST_STATE_PAUSED) != GST_STATE_CHANGE_FAILURE;
}

int kmplayer_gst_player_stop(kmplayer_gst_player *player) {
    if (!player) return 0;
    kmplayer_gst_reset_audio_info(player);
    kmplayer_gst_reset_missing_plugins(player);
    kmplayer_gst_set_current_uri(player, NULL);
    return gst_element_set_state(kmplayer_active_pipeline(player), GST_STATE_READY) != GST_STATE_CHANGE_FAILURE;
}

int kmplayer_gst_player_seek_ms(kmplayer_gst_player *player, int64_t position_ms) {
    if (!player) return 0;
    if (position_ms < 0) position_ms = 0;
    double rate = player->speed > 0.0 ? player->speed : 1.0;
    return gst_element_seek(
        kmplayer_active_pipeline(player),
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
    player->volume = volume_0_to_1;
    if (player->playbin_volume) {
        g_object_set(G_OBJECT(player->playbin_volume), "volume", volume_0_to_1, NULL);
    } else {
        g_object_set(G_OBJECT(player->playbin), "volume", volume_0_to_1, NULL);
    }
    if (player->merged_volume) {
        g_object_set(G_OBJECT(player->merged_volume), "volume", volume_0_to_1, NULL);
    }
    return 1;
}

int kmplayer_gst_player_set_muted(kmplayer_gst_player *player, int muted) {
    if (!player) return 0;
    player->muted = muted ? 1 : 0;
    if (player->playbin_volume) {
        g_object_set(G_OBJECT(player->playbin_volume), "mute", muted ? TRUE : FALSE, NULL);
    } else {
        g_object_set(G_OBJECT(player->playbin), "mute", muted ? TRUE : FALSE, NULL);
    }
    if (player->merged_volume) {
        g_object_set(G_OBJECT(player->merged_volume), "mute", muted ? TRUE : FALSE, NULL);
    }
    return 1;
}

int kmplayer_gst_player_set_pcm_callback(
    kmplayer_gst_player *player,
    kmplayer_gst_pcm_callback callback,
    void *user_data
) {
    if (!player) return 0;
    g_mutex_lock(&player->pcm_lock);
    player->pcm_callback = callback;
    player->pcm_user_data = callback ? user_data : NULL;
    g_atomic_int_set(&player->pcm_enabled, callback ? 1 : 0);
    g_mutex_unlock(&player->pcm_lock);
    return 1;
}

int64_t kmplayer_gst_player_running_time_us(kmplayer_gst_player *player) {
    if (!player) return -1;
    GstClockTime running_time = gst_element_get_current_running_time(kmplayer_active_pipeline(player));
    return GST_CLOCK_TIME_IS_VALID(running_time) ? (int64_t)(running_time / GST_USECOND) : -1;
}

int kmplayer_gst_player_set_speed(kmplayer_gst_player *player, double speed) {
    if (!player || speed <= 0.0) return 0;

    GstElement *pipe = kmplayer_active_pipeline(player);
    gint64 position = GST_CLOCK_TIME_NONE;
    if (!gst_element_query_position(pipe, GST_FORMAT_TIME, &position)) return 0;

    GstEvent *event = gst_event_new_seek(
        speed,
        GST_FORMAT_TIME,
        GST_SEEK_FLAG_FLUSH | GST_SEEK_FLAG_ACCURATE,
        GST_SEEK_TYPE_SET,
        position,
        GST_SEEK_TYPE_NONE,
        GST_CLOCK_TIME_NONE
    );
    if (!gst_element_send_event(pipe, event)) return 0;
    player->speed = speed;
    return 1;
}

int kmplayer_gst_player_set_video_enabled(kmplayer_gst_player *player, int enabled) {
    if (!player) return 0;
    player->video_enabled = enabled ? 1 : 0;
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
    if (!gst_element_query_position(kmplayer_active_pipeline(player), GST_FORMAT_TIME, &position) || position < 0) return -1;
    return (int64_t)(position / GST_MSECOND);
}

int64_t kmplayer_gst_player_duration_ms(kmplayer_gst_player *player) {
    if (!player) return -1;
    gint64 duration = GST_CLOCK_TIME_NONE;
    if (!gst_element_query_duration(kmplayer_active_pipeline(player), GST_FORMAT_TIME, &duration) || duration < 0) return -1;
    return (int64_t)(duration / GST_MSECOND);
}

int64_t kmplayer_gst_player_buffered_end_ms(kmplayer_gst_player *player) {
    if (!player) return -1;
    GstElement *pipe = kmplayer_active_pipeline(player);
    if (!pipe) return -1;
    GstQuery *query = gst_query_new_buffering(GST_FORMAT_TIME);
    if (!gst_element_query(pipe, query)) {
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
    if (!gst_element_query(kmplayer_active_pipeline(player), query)) {
        gst_query_unref(query);
        return 0;
    }
    gboolean seekable = FALSE;
    gst_query_parse_seeking(query, NULL, &seekable, NULL, NULL);
    gst_query_unref(query);
    return seekable ? 1 : 0;
}

int kmplayer_gst_player_audio_info(kmplayer_gst_player *player, kmplayer_gst_audio_info *out_info) {
    if (!player || !out_info) return 0;
    memset(out_info, 0, sizeof(*out_info));

    int pad_rate = 0;
    int pad_channels = 0;
    int pad_bit_depth = 0;
    if (!player->merged_pipeline && player->playbin) {
        GstPad *pad = NULL;
        g_signal_emit_by_name(player->playbin, "get-audio-pad", 0, &pad);
        if (pad) {
            GstCaps *caps = gst_pad_get_current_caps(pad);
            if (caps && gst_caps_get_size(caps) > 0) {
                const GstStructure *st = gst_caps_get_structure(caps, 0);
                gint rate = 0;
                gint channels = 0;
                if (gst_structure_get_int(st, "rate", &rate) && rate > 0) pad_rate = rate;
                if (gst_structure_get_int(st, "channels", &channels) && channels > 0) pad_channels = channels;
                const gchar *fmt = gst_structure_get_string(st, "format");
                pad_bit_depth = kmplayer_gst_format_bit_depth(fmt);
            }
            if (caps) gst_caps_unref(caps);
            gst_object_unref(pad);
        }
    }

    g_mutex_lock(&player->audio_info_lock);
    if (pad_rate > 0) player->audio_sample_rate_hz = pad_rate;
    if (pad_channels > 0) player->audio_channel_count = pad_channels;
    if (pad_bit_depth > 0) player->audio_bit_depth = pad_bit_depth;
    out_info->bitrate_bps = player->audio_bitrate_bps;
    out_info->sample_rate_hz = player->audio_sample_rate_hz;
    out_info->bit_depth = player->audio_bit_depth;
    out_info->channel_count = player->audio_channel_count;
    kmplayer_copy_message(out_info->codec, sizeof(out_info->codec), player->audio_codec);
    g_mutex_unlock(&player->audio_info_lock);

    return (out_info->bitrate_bps > 0 || out_info->sample_rate_hz > 0 ||
            out_info->bit_depth > 0 || out_info->codec[0] != '\0') ? 1 : 0;
}

uintptr_t kmplayer_gst_player_pipeline(kmplayer_gst_player *player) {
    return player ? (uintptr_t)kmplayer_active_pipeline(player) : (uintptr_t)0;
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
    if (!player || !player->video_enabled || !pixels_void || width <= 0 || height <= 0 || stride < width * 4) {
        return 0;
    }
    GstAppSink *sink = kmplayer_active_video_sink(player);
    if (!sink) return 0;

    unsigned char *destination = (unsigned char *)pixels_void;
    kmplayer_clear_bgra(destination, width, height, stride);

    GstSample *sample = NULL;
    for (;;) {
        GstSample *next = gst_app_sink_try_pull_sample(sink, 0);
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
    if (!player) return KMPLAYER_GST_EVENT_NONE;
    GstBus *bus = kmplayer_active_bus_ref(player);
    if (!bus) return KMPLAYER_GST_EVENT_NONE;
    if (value) *value = 0;

    const gint64 deadline_us = timeout_ms > 0 ? (g_get_monotonic_time() + (gint64)timeout_ms * 1000) : 0;
    int result = KMPLAYER_GST_EVENT_NONE;

    for (;;) {
        GstClockTime wait_ns = 0;
        if (timeout_ms > 0) {
            const gint64 remaining_us = deadline_us - g_get_monotonic_time();
            if (remaining_us <= 0) break;
            wait_ns = (GstClockTime)remaining_us * GST_USECOND;
        }

        GstMessage *event = gst_bus_timed_pop_filtered(
            bus,
            wait_ns,
            GST_MESSAGE_ERROR |
            GST_MESSAGE_EOS |
            GST_MESSAGE_ASYNC_DONE |
            GST_MESSAGE_BUFFERING |
            GST_MESSAGE_TAG |
            GST_MESSAGE_DURATION_CHANGED |
            GST_MESSAGE_CLOCK_LOST |
            GST_MESSAGE_STATE_CHANGED |
            GST_MESSAGE_ELEMENT
        );
        if (!event) break;

        switch (GST_MESSAGE_TYPE(event)) {
            case GST_MESSAGE_ELEMENT: {
                kmplayer_gst_record_missing_plugin(player, gst_message_get_structure(event));
                break;
            }
            case GST_MESSAGE_ERROR: {
                GError *error = NULL;
                gchar *debug = NULL;
                gst_message_parse_error(event, &error, &debug);
                kmplayer_gst_format_error_message(
                    player,
                    GST_MESSAGE_SRC_NAME(event),
                    error,
                    debug,
                    message,
                    message_size
                );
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
            case GST_MESSAGE_DURATION_CHANGED:
                result = KMPLAYER_GST_EVENT_DURATION_CHANGED;
                break;
            case GST_MESSAGE_CLOCK_LOST:
                result = KMPLAYER_GST_EVENT_CLOCK_LOST;
                break;
            case GST_MESSAGE_STATE_CHANGED: {
                GstElement *pipe = kmplayer_active_pipeline(player);
                GstState old_state = GST_STATE_VOID_PENDING;
                GstState new_state = GST_STATE_VOID_PENDING;
                GstState pending = GST_STATE_VOID_PENDING;
                gst_message_parse_state_changed(event, &old_state, &new_state, &pending);
                if (pipe && GST_MESSAGE_SRC(event) == GST_OBJECT(pipe) &&
                    old_state != new_state && pending == GST_STATE_VOID_PENDING &&
                    (new_state == GST_STATE_PLAYING || new_state == GST_STATE_PAUSED)) {
                    if (value) *value = (new_state == GST_STATE_PLAYING) ? 1 : 0;
                    result = KMPLAYER_GST_EVENT_STATE_CHANGED;
                }
                break;
            }
            case GST_MESSAGE_TAG: {
                GstTagList *tags = NULL;
                gst_message_parse_tag(event, &tags);
                int audio_updated = 0;
                if (tags) {
                    guint bitrate = 0;
                    guint nominal_bitrate = 0;
                    gchar *audio_codec = NULL;
                    const gboolean has_bitrate = gst_tag_list_get_uint(tags, GST_TAG_BITRATE, &bitrate);
                    const gboolean has_nominal = gst_tag_list_get_uint(tags, GST_TAG_NOMINAL_BITRATE, &nominal_bitrate);
                    const gboolean has_codec = gst_tag_list_get_string(tags, GST_TAG_AUDIO_CODEC, &audio_codec);
                    if (has_bitrate || has_nominal || has_codec) {
                        g_mutex_lock(&player->audio_info_lock);
                        if (has_bitrate && bitrate > 0) {
                            player->audio_bitrate_bps = (int)bitrate;
                            audio_updated = 1;
                        } else if (has_nominal && nominal_bitrate > 0 && player->audio_bitrate_bps <= 0) {
                            player->audio_bitrate_bps = (int)nominal_bitrate;
                            audio_updated = 1;
                        }
                        if (has_codec && audio_codec && audio_codec[0]) {
                            kmplayer_copy_message(player->audio_codec, sizeof(player->audio_codec), audio_codec);
                            audio_updated = 1;
                        }
                        g_mutex_unlock(&player->audio_info_lock);
                    }
                    g_free(audio_codec);
                }
                gchar *title = NULL;
                if (tags && gst_tag_list_get_string(tags, GST_TAG_TITLE, &title)) {
                    kmplayer_copy_message(message, message_size, title);
                    result = KMPLAYER_GST_EVENT_TITLE;
                } else if (audio_updated) {
                    result = KMPLAYER_GST_EVENT_AUDIO_INFO;
                }
                g_free(title);
                if (tags) gst_tag_list_unref(tags);
                break;
            }
            default:
                break;
        }

        gst_message_unref(event);
        if (result != KMPLAYER_GST_EVENT_NONE) break;
    }

    gst_object_unref(bus);
    return result;
}
