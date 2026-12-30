/*
 * Local HTTP assembly proxy for unencrypted VOD HLS streams (fMP4 / AAC / MP3 / TS)
 * that Windows IMFMediaEngine rejects with MF_E_UNSUPPORTED_BYTESTREAM_TYPE (0xC00D36C4).
 *
 * Triggered strictly as a fallback when IMFMediaEngine fails to open an HLS URL with
 * 0xC00D36C4. Encrypted HLS (#EXT-X-KEY with METHOD != NONE, or fMP4 enca/encv/sinf)
 * and live playlists (without #EXT-X-ENDLIST) are rejected cleanly so callers can
 * fall back to another stream quality.
 *
 * Included by kmplayer_mf_bridge.cpp after KMHeaderProxy helpers.
 */

struct KMHlsSegment {
    std::string url;
    double duration_sec = 0.0;
    bool has_range = false;
    int64_t range_start = 0;
    int64_t range_len = -1;
};

struct KMHlsPlaylist {
    bool has_init = false;
    KMHlsSegment init_segment;
    std::vector<KMHlsSegment> segments;
    double total_duration_sec = 0.0;
    bool is_vod = false;
};

static uint32_t km_read_be32(const uint8_t *p) {
    return (static_cast<uint32_t>(p[0]) << 24) |
        (static_cast<uint32_t>(p[1]) << 16) |
        (static_cast<uint32_t>(p[2]) << 8) |
        static_cast<uint32_t>(p[3]);
}

static uint64_t km_read_be64(const uint8_t *p) {
    return (static_cast<uint64_t>(km_read_be32(p)) << 32) | km_read_be32(p + 4);
}

static void km_write_be32(uint8_t *p, uint32_t v) {
    p[0] = static_cast<uint8_t>((v >> 24) & 0xFFu);
    p[1] = static_cast<uint8_t>((v >> 16) & 0xFFu);
    p[2] = static_cast<uint8_t>((v >> 8) & 0xFFu);
    p[3] = static_cast<uint8_t>(v & 0xFFu);
}

static void km_write_be64(uint8_t *p, uint64_t v) {
    km_write_be32(p, static_cast<uint32_t>(v >> 32));
    km_write_be32(p + 4, static_cast<uint32_t>(v & 0xFFFFFFFFu));
}

static bool km_fourcc_eq(const uint8_t *p, const char *fourcc) {
    return p[0] == static_cast<uint8_t>(fourcc[0]) &&
        p[1] == static_cast<uint8_t>(fourcc[1]) &&
        p[2] == static_cast<uint8_t>(fourcc[2]) &&
        p[3] == static_cast<uint8_t>(fourcc[3]);
}

static bool km_is_hls_candidate_url(const std::string &uri) {
    if (!km_starts_with_http(uri.c_str())) return false;
    const std::string lower_ext = km_ascii_lower(km_url_extension(uri));
    if (lower_ext == ".m3u8" || lower_ext == ".m3u") return true;
    const std::string lower = km_ascii_lower(uri);
    return lower.find(".m3u8") != std::string::npos || lower.find("/hls") != std::string::npos;
}

static bool km_open_winhttp_get(
    const std::string &url,
    const std::vector<std::pair<std::string, std::string>> &headers,
    bool has_range,
    int64_t range_start,
    int64_t range_len,
    HINTERNET &out_session,
    HINTERNET &out_connect,
    HINTERNET &out_request,
    DWORD &out_status
) {
    out_session = nullptr;
    out_connect = nullptr;
    out_request = nullptr;
    out_status = 0;

    const std::wstring wide_url = km_utf8_to_wide(url.c_str());
    URL_COMPONENTS uc{};
    uc.dwStructSize = sizeof(uc);
    uc.dwSchemeLength = static_cast<DWORD>(-1);
    uc.dwHostNameLength = static_cast<DWORD>(-1);
    uc.dwUrlPathLength = static_cast<DWORD>(-1);
    uc.dwExtraInfoLength = static_cast<DWORD>(-1);
    if (wide_url.empty() || !WinHttpCrackUrl(wide_url.c_str(), static_cast<DWORD>(wide_url.size()), 0, &uc) ||
        (uc.nScheme != INTERNET_SCHEME_HTTP && uc.nScheme != INTERNET_SCHEME_HTTPS) ||
        uc.dwHostNameLength == 0) {
        return false;
    }

    std::wstring ua = L"KMPlayer";
    std::string extra_headers;
    for (const auto &h : headers) {
        if (km_equals_ignore_case(h.first, "User-Agent")) {
            const std::wstring wua = km_utf8_to_wide(h.second.c_str());
            if (!wua.empty()) ua = wua;
            continue;
        }
        if (km_equals_ignore_case(h.first, "Host")) continue;
        if (has_range && km_equals_ignore_case(h.first, "Range")) continue;
        extra_headers += h.first + ": " + h.second + "\r\n";
    }
    if (has_range && range_start >= 0 && range_len > 0) {
        extra_headers += "Range: bytes=" + std::to_string(range_start) + "-" +
            std::to_string(range_start + range_len - 1) + "\r\n";
    }

    const std::wstring host(uc.lpszHostName, uc.dwHostNameLength);
    std::wstring path_and_query = uc.dwUrlPathLength > 0
        ? std::wstring(uc.lpszUrlPath, uc.dwUrlPathLength)
        : std::wstring(L"/");
    if (uc.lpszExtraInfo && uc.dwExtraInfoLength > 0) {
        path_and_query.append(uc.lpszExtraInfo, uc.dwExtraInfoLength);
    }

    HINTERNET session = WinHttpOpen(
        ua.c_str(),
        WINHTTP_ACCESS_TYPE_DEFAULT_PROXY,
        WINHTTP_NO_PROXY_NAME,
        WINHTTP_NO_PROXY_BYPASS,
        0
    );
    if (!session) return false;
    WinHttpSetTimeouts(session, 15000, 15000, 30000, 30000);

    HINTERNET connect = WinHttpConnect(session, host.c_str(), uc.nPort, 0);
    if (!connect) {
        WinHttpCloseHandle(session);
        return false;
    }

    const DWORD flags = uc.nScheme == INTERNET_SCHEME_HTTPS ? WINHTTP_FLAG_SECURE : 0;
    HINTERNET request = WinHttpOpenRequest(
        connect,
        L"GET",
        path_and_query.c_str(),
        nullptr,
        WINHTTP_NO_REFERER,
        WINHTTP_DEFAULT_ACCEPT_TYPES,
        flags
    );
    if (!request) {
        WinHttpCloseHandle(connect);
        WinHttpCloseHandle(session);
        return false;
    }

    DWORD redirect = WINHTTP_OPTION_REDIRECT_POLICY_ALWAYS;
    WinHttpSetOption(request, WINHTTP_OPTION_REDIRECT_POLICY, &redirect, sizeof(redirect));
    if (!extra_headers.empty()) {
        const std::wstring wide_hdrs = km_utf8_to_wide(extra_headers.c_str());
        if (!wide_hdrs.empty()) {
            WinHttpAddRequestHeaders(
                request,
                wide_hdrs.c_str(),
                static_cast<DWORD>(wide_hdrs.size()),
                WINHTTP_ADDREQ_FLAG_ADD | WINHTTP_ADDREQ_FLAG_REPLACE
            );
        }
    }

    if (!WinHttpSendRequest(request, WINHTTP_NO_ADDITIONAL_HEADERS, 0, WINHTTP_NO_REQUEST_DATA, 0, 0, 0) ||
        !WinHttpReceiveResponse(request, nullptr)) {
        WinHttpCloseHandle(request);
        WinHttpCloseHandle(connect);
        WinHttpCloseHandle(session);
        return false;
    }

    DWORD status = 0;
    DWORD status_size = sizeof(status);
    WinHttpQueryHeaders(
        request,
        WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
        WINHTTP_HEADER_NAME_BY_INDEX,
        &status,
        &status_size,
        WINHTTP_NO_HEADER_INDEX
    );
    out_session = session;
    out_connect = connect;
    out_request = request;
    out_status = status;
    return true;
}

static bool km_hls_fetch_memory(
    const std::string &url,
    const std::vector<std::pair<std::string, std::string>> &headers,
    bool has_range,
    int64_t range_start,
    int64_t range_len,
    size_t max_bytes,
    const std::atomic<bool> &cancel,
    std::vector<uint8_t> &out_bytes,
    std::string &out_effective_url
) {
    out_bytes.clear();
    out_effective_url = url;
    if (cancel.load()) return false;

    HINTERNET session = nullptr, connect = nullptr, request = nullptr;
    DWORD status = 0;
    if (!km_open_winhttp_get(url, headers, has_range, range_start, range_len, session, connect, request, status)) {
        return false;
    }
    const bool ok_status = (status == 200 || status == 206);
    if (ok_status) {
        out_effective_url = winhttp_query_url(request, url);
    }

    bool ok = ok_status;
    int64_t to_skip = (has_range && status == 200 && range_start > 0) ? range_start : 0;
    int64_t remaining = (has_range && range_len > 0) ? range_len : -1;
    DWORD avail = 0;
    uint8_t buf[65536];
    while (ok && !cancel.load() && WinHttpQueryDataAvailable(request, &avail) && avail > 0) {
        const DWORD want = std::min<DWORD>(avail, static_cast<DWORD>(sizeof(buf)));
        DWORD got = 0;
        if (!WinHttpReadData(request, buf, want, &got) || got == 0) break;
        size_t off = 0;
        if (to_skip > 0) {
            const size_t skip_now = static_cast<size_t>(std::min<int64_t>(to_skip, got));
            to_skip -= static_cast<int64_t>(skip_now);
            off = skip_now;
        }
        size_t take = got - off;
        if (remaining >= 0) {
            take = static_cast<size_t>(std::min<int64_t>(remaining, static_cast<int64_t>(take)));
        }
        if (out_bytes.size() + take > max_bytes) {
            ok = false;
            break;
        }
        if (take > 0) {
            out_bytes.insert(out_bytes.end(), buf + off, buf + off + take);
            if (remaining >= 0) remaining -= static_cast<int64_t>(take);
        }
        if (remaining == 0) break;
    }
    if (cancel.load()) ok = false;

    WinHttpCloseHandle(request);
    WinHttpCloseHandle(connect);
    WinHttpCloseHandle(session);
    return ok && !out_bytes.empty();
}

static bool km_hls_stream_to_socket(
    const std::string &url,
    const std::vector<std::pair<std::string, std::string>> &headers,
    bool has_range,
    int64_t range_start,
    int64_t range_len,
    const std::atomic<bool> &cancel,
    SOCKET sock
) {
    if (cancel.load()) return false;
    HINTERNET session = nullptr, connect = nullptr, request = nullptr;
    DWORD status = 0;
    if (!km_open_winhttp_get(url, headers, has_range, range_start, range_len, session, connect, request, status)) {
        return false;
    }
    bool ok = (status == 200 || status == 206);
    int64_t to_skip = (has_range && status == 200 && range_start > 0) ? range_start : 0;
    int64_t remaining = (has_range && range_len > 0) ? range_len : -1;
    DWORD avail = 0;
    char buf[65536];
    while (ok && !cancel.load() && WinHttpQueryDataAvailable(request, &avail) && avail > 0) {
        const DWORD want = std::min<DWORD>(avail, static_cast<DWORD>(sizeof(buf)));
        DWORD got = 0;
        if (!WinHttpReadData(request, buf, want, &got) || got == 0) break;
        size_t off = 0;
        if (to_skip > 0) {
            const size_t skip_now = static_cast<size_t>(std::min<int64_t>(to_skip, got));
            to_skip -= static_cast<int64_t>(skip_now);
            off = skip_now;
        }
        size_t take = got - off;
        if (remaining >= 0) {
            take = static_cast<size_t>(std::min<int64_t>(remaining, static_cast<int64_t>(take)));
        }
        if (take > 0) {
            if (!send_all(sock, buf + off, take)) {
                ok = false;
                break;
            }
            if (remaining >= 0) remaining -= static_cast<int64_t>(take);
        }
        if (remaining == 0) break;
    }
    if (cancel.load()) ok = false;

    WinHttpCloseHandle(request);
    WinHttpCloseHandle(connect);
    WinHttpCloseHandle(session);
    return ok;
}

static std::string km_hls_attr_value(const std::string &attrs, const char *key) {
    const std::string needle = std::string(key) + "=";
    size_t pos = 0;
    while (pos < attrs.size()) {
        const size_t found = attrs.find(needle, pos);
        if (found == std::string::npos) return std::string();
        if (found > 0 && (std::isalnum(static_cast<unsigned char>(attrs[found - 1])) || attrs[found - 1] == '-')) {
            pos = found + needle.size();
            continue;
        }
        const size_t val_start = found + needle.size();
        if (val_start >= attrs.size()) return std::string();
        if (attrs[val_start] == '"') {
            const size_t end = attrs.find('"', val_start + 1);
            if (end == std::string::npos) return std::string();
            return attrs.substr(val_start + 1, end - val_start - 1);
        }
        const size_t end = attrs.find(',', val_start);
        return km_trim_ascii(attrs.substr(val_start, (end == std::string::npos ? attrs.size() : end) - val_start));
    }
    return std::string();
}

static bool km_parse_hls_byterange(
    const std::string &spec,
    int64_t default_start,
    int64_t &out_start,
    int64_t &out_len,
    bool &out_explicit_offset
) {
    out_explicit_offset = false;
    const std::string trimmed = km_trim_ascii(spec);
    if (trimmed.empty()) return false;
    const size_t at = trimmed.find('@');
    const std::string len_str = at == std::string::npos ? trimmed : trimmed.substr(0, at);
    char *ep = nullptr;
    const long long len = std::strtoll(len_str.c_str(), &ep, 10);
    if (!ep || *ep != '\0' || len <= 0) return false;

    if (at == std::string::npos) {
        out_start = default_start;
        out_len = len;
        return true;
    }
    const std::string off_str = trimmed.substr(at + 1);
    char *op = nullptr;
    const long long off = std::strtoll(off_str.c_str(), &op, 10);
    if (!op || *op != '\0' || off < 0) return false;
    out_start = off;
    out_len = len;
    out_explicit_offset = true;
    return true;
}

static std::string km_pick_hls_master_variant(const std::string &text, const std::string &base_url) {
    std::string best_audio_url;
    long long best_audio_bw = -1;
    std::string best_any_url;
    long long best_any_bw = -1;

    bool expect_uri = false;
    long long pending_bw = 0;
    bool pending_audio_only = false;

    size_t pos = 0;
    while (pos < text.size()) {
        const size_t eol = text.find('\n', pos);
        const size_t end = (eol == std::string::npos) ? text.size() : eol;
        const std::string line = km_trim_ascii(text.substr(pos, end - pos));
        pos = (eol == std::string::npos) ? text.size() : eol + 1;
        if (line.empty()) continue;

        if (line.rfind("#EXT-X-STREAM-INF:", 0) == 0) {
            const std::string attrs = line.substr(18);
            const std::string bw_str = km_hls_attr_value(attrs, "BANDWIDTH");
            pending_bw = bw_str.empty() ? 0 : std::strtoll(bw_str.c_str(), nullptr, 10);
            const std::string codecs = km_ascii_lower(km_hls_attr_value(attrs, "CODECS"));
            const bool has_video = codecs.find("avc") != std::string::npos ||
                codecs.find("hvc") != std::string::npos ||
                codecs.find("hev") != std::string::npos ||
                codecs.find("vp0") != std::string::npos ||
                codecs.find("av01") != std::string::npos;
            pending_audio_only = !codecs.empty() && !has_video;
            expect_uri = true;
            continue;
        }
        if (line[0] == '#') continue;
        if (!expect_uri) continue;

        const std::string resolved = km_resolve_http_url(base_url, line);
        if (pending_bw > best_any_bw) {
            best_any_bw = pending_bw;
            best_any_url = resolved;
        }
        if (pending_audio_only && pending_bw > best_audio_bw) {
            best_audio_bw = pending_bw;
            best_audio_url = resolved;
        }
        expect_uri = false;
    }
    return !best_audio_url.empty() ? best_audio_url : best_any_url;
}

static bool km_parse_hls_media_playlist(
    const std::string &text,
    const std::string &base_url,
    KMHlsPlaylist &out,
    std::string &out_error
) {
    out = KMHlsPlaylist{};
    double pending_dur = 0.0;
    bool pending_has_range = false;
    bool pending_explicit_offset = false;
    int64_t pending_range_start = 0;
    int64_t pending_range_len = -1;
    std::string prev_seg_url;
    int64_t prev_range_end = 0;

    size_t pos = 0;
    while (pos < text.size()) {
        const size_t eol = text.find('\n', pos);
        const size_t end = (eol == std::string::npos) ? text.size() : eol;
        const std::string line = km_trim_ascii(text.substr(pos, end - pos));
        pos = (eol == std::string::npos) ? text.size() : eol + 1;
        if (line.empty()) continue;

        if (line.rfind("#EXT-X-KEY:", 0) == 0) {
            const std::string method = km_hls_attr_value(line.substr(11), "METHOD");
            if (!method.empty() && !km_equals_ignore_case(method, "NONE")) {
                out_error = "Encrypted HLS stream (" + method + ") is unsupported by Media Foundation";
                return false;
            }
            continue;
        }
        if (line.rfind("#EXT-X-MAP:", 0) == 0) {
            const std::string attrs = line.substr(11);
            const std::string uri = km_hls_attr_value(attrs, "URI");
            if (uri.empty()) continue;
            const std::string resolved_init = km_resolve_http_url(base_url, uri);
            if (out.has_init && out.init_segment.url != resolved_init) {
                out_error = "Multi-init HLS stream is unsupported by Media Foundation";
                return false;
            }
            out.has_init = true;
            out.init_segment = KMHlsSegment{};
            out.init_segment.url = resolved_init;
            const std::string br = km_hls_attr_value(attrs, "BYTERANGE");
            if (!br.empty()) {
                int64_t rs = 0, rl = -1;
                bool explicit_off = false;
                if (km_parse_hls_byterange(br, 0, rs, rl, explicit_off)) {
                    out.init_segment.has_range = true;
                    out.init_segment.range_start = rs;
                    out.init_segment.range_len = rl;
                }
            }
            continue;
        }
        if (line.rfind("#EXTINF:", 0) == 0) {
            const double dur = std::strtod(line.c_str() + 8, nullptr);
            pending_dur = (std::isfinite(dur) && dur > 0.0) ? dur : 0.0;
            continue;
        }
        if (line.rfind("#EXT-X-BYTERANGE:", 0) == 0) {
            int64_t rs = 0, rl = -1;
            bool explicit_off = false;
            if (km_parse_hls_byterange(line.substr(17), prev_range_end, rs, rl, explicit_off)) {
                pending_has_range = true;
                pending_explicit_offset = explicit_off;
                pending_range_start = rs;
                pending_range_len = rl;
            }
            continue;
        }
        if (line == "#EXT-X-ENDLIST") {
            out.is_vod = true;
            continue;
        }
        if (line[0] == '#') continue;

        KMHlsSegment seg;
        seg.url = km_resolve_http_url(base_url, line);
        seg.duration_sec = pending_dur;
        if (pending_has_range) {
            seg.has_range = true;
            seg.range_start = pending_explicit_offset
                ? pending_range_start
                : (seg.url == prev_seg_url ? prev_range_end : 0);
            seg.range_len = pending_range_len;
            prev_range_end = seg.range_start + seg.range_len;
        } else {
            prev_range_end = 0;
        }
        prev_seg_url = seg.url;
        out.total_duration_sec += seg.duration_sec;
        out.segments.push_back(std::move(seg));
        pending_dur = 0.0;
        pending_has_range = false;
        pending_explicit_offset = false;
        if (out.segments.size() > 4096) {
            out_error = "HLS playlist exceeds supported segment limit";
            return false;
        }
    }
    return out.is_vod && !out.segments.empty();
}

struct KMFmp4InitInfo {
    bool encrypted = false;
    bool has_video = false;
    size_t moov_offset = std::string::npos;
    size_t mvhd_offset = std::string::npos;
    size_t mvex_offset = std::string::npos;
    size_t mehd_offset = std::string::npos;
};

static void km_scan_fmp4_boxes(
    const std::vector<uint8_t> &buf,
    size_t start,
    size_t end,
    int depth,
    KMFmp4InitInfo &info
) {
    if (depth > 8 || end > buf.size()) return;
    size_t off = start;
    while (off + 8 <= end) {
        uint64_t size = km_read_be32(buf.data() + off);
        size_t hdr = 8;
        if (size == 1) {
            if (off + 16 > end) break;
            size = km_read_be64(buf.data() + off + 8);
            hdr = 16;
        } else if (size == 0) {
            size = end - off;
        }
        if (size < hdr || off + size > end) break;

        const uint8_t *type = buf.data() + off + 4;
        const size_t body = off + hdr;
        const size_t next = static_cast<size_t>(off + size);

        if (km_fourcc_eq(type, "enca") || km_fourcc_eq(type, "encv") ||
            km_fourcc_eq(type, "sinf") || km_fourcc_eq(type, "schi") ||
            km_fourcc_eq(type, "tenc")) {
            info.encrypted = true;
            return;
        }
        if (km_fourcc_eq(type, "moov") && info.moov_offset == std::string::npos) {
            info.moov_offset = off;
            km_scan_fmp4_boxes(buf, body, next, depth + 1, info);
        } else if (km_fourcc_eq(type, "mvhd") && info.mvhd_offset == std::string::npos) {
            info.mvhd_offset = off;
        } else if (km_fourcc_eq(type, "mvex") && info.mvex_offset == std::string::npos) {
            info.mvex_offset = off;
            km_scan_fmp4_boxes(buf, body, next, depth + 1, info);
        } else if (km_fourcc_eq(type, "mehd") && info.mehd_offset == std::string::npos) {
            info.mehd_offset = off;
        } else if (km_fourcc_eq(type, "hdlr")) {
            if (body + 12 <= next && km_fourcc_eq(buf.data() + body + 8, "vide")) {
                info.has_video = true;
            }
        } else if (km_fourcc_eq(type, "trak") || km_fourcc_eq(type, "mdia") ||
            km_fourcc_eq(type, "minf") || km_fourcc_eq(type, "stbl")) {
            km_scan_fmp4_boxes(buf, body, next, depth + 1, info);
        } else if (km_fourcc_eq(type, "stsd") && body + 8 <= next) {
            km_scan_fmp4_boxes(buf, body + 8, next, depth + 1, info);
        } else if (km_fourcc_eq(type, "mp4a") && body + 28 <= next) {
            km_scan_fmp4_boxes(buf, body + 28, next, depth + 1, info);
        }
        if (info.encrypted) return;
        off = next;
    }
}

static bool km_inspect_and_patch_fmp4_init(
    std::vector<uint8_t> &init_bytes,
    double total_duration_sec,
    bool &out_has_video,
    std::string &out_error
) {
    KMFmp4InitInfo info;
    km_scan_fmp4_boxes(init_bytes, 0, init_bytes.size(), 0, info);
    if (info.encrypted) {
        out_error = "Encrypted fMP4 HLS stream is unsupported by Media Foundation";
        return false;
    }
    out_has_video = info.has_video;
    if (info.moov_offset == std::string::npos || info.mvhd_offset == std::string::npos ||
        total_duration_sec <= 0.0) {
        return true;
    }

    const size_t mvhd = info.mvhd_offset;
    if (mvhd + 28 > init_bytes.size()) return true;
    const uint8_t mvhd_ver = init_bytes[mvhd + 8];
    uint32_t timescale = 0;
    if (mvhd_ver == 0) {
        timescale = km_read_be32(init_bytes.data() + mvhd + 20);
        if (timescale > 0 && km_read_be32(init_bytes.data() + mvhd + 24) == 0) {
            const uint64_t ticks = static_cast<uint64_t>(total_duration_sec * timescale + 0.5);
            km_write_be32(
                init_bytes.data() + mvhd + 24,
                static_cast<uint32_t>(std::min<uint64_t>(ticks, 0xFFFFFFFEu))
            );
        }
    } else if (mvhd_ver == 1 && mvhd + 40 <= init_bytes.size()) {
        timescale = km_read_be32(init_bytes.data() + mvhd + 28);
        if (timescale > 0 && km_read_be64(init_bytes.data() + mvhd + 32) == 0) {
            const uint64_t ticks = static_cast<uint64_t>(total_duration_sec * timescale + 0.5);
            km_write_be64(init_bytes.data() + mvhd + 32, ticks);
        }
    }
    if (timescale == 0) return true;

    const uint64_t total_ticks = static_cast<uint64_t>(total_duration_sec * timescale + 0.5);
    if (info.mehd_offset != std::string::npos && info.mehd_offset + 16 <= init_bytes.size()) {
        const size_t mehd = info.mehd_offset;
        const uint8_t ver = init_bytes[mehd + 8];
        if (ver == 0 && km_read_be32(init_bytes.data() + mehd + 12) == 0) {
            km_write_be32(
                init_bytes.data() + mehd + 12,
                static_cast<uint32_t>(std::min<uint64_t>(total_ticks, 0xFFFFFFFEu))
            );
        } else if (ver == 1 && mehd + 20 <= init_bytes.size() &&
            km_read_be64(init_bytes.data() + mehd + 12) == 0) {
            km_write_be64(init_bytes.data() + mehd + 12, total_ticks);
        }
        return true;
    }

    if (info.mvex_offset != std::string::npos &&
        info.moov_offset + 8 <= init_bytes.size() &&
        info.mvex_offset + 8 <= init_bytes.size() &&
        km_read_be32(init_bytes.data() + info.moov_offset) >= 8 &&
        km_read_be32(init_bytes.data() + info.mvex_offset) >= 8) {
        uint8_t mehd_box[20]{};
        km_write_be32(mehd_box, 20u);
        mehd_box[4] = 'm'; mehd_box[5] = 'e'; mehd_box[6] = 'h'; mehd_box[7] = 'd';
        mehd_box[8] = 1; // version 1 (64-bit fragment_duration)
        km_write_be64(mehd_box + 12, total_ticks);
        const uint32_t old_moov = km_read_be32(init_bytes.data() + info.moov_offset);
        const uint32_t old_mvex = km_read_be32(init_bytes.data() + info.mvex_offset);
        km_write_be32(init_bytes.data() + info.moov_offset, old_moov + 20u);
        km_write_be32(init_bytes.data() + info.mvex_offset, old_mvex + 20u);
        init_bytes.insert(init_bytes.begin() + static_cast<ptrdiff_t>(info.mvex_offset + 8), mehd_box, mehd_box + 20);
    }
    return true;
}

struct KMHlsProxy {
    bool start(
        const std::string &playlist_url,
        const std::vector<std::pair<std::string, std::string>> &headers,
        const std::atomic<bool> &cancel,
        std::string &out_local_url,
        std::string &out_error
    ) {
        stop();
        std::string current_url = playlist_url;
        std::string playlist_text;
        for (int hop = 0; hop < 3; ++hop) {
            std::vector<uint8_t> raw;
            std::string eff_url;
            if (!km_hls_fetch_memory(current_url, headers, false, 0, -1, 4u * 1024u * 1024u, cancel, raw, eff_url)) {
                return false;
            }
            size_t start_off = (raw.size() >= 3 && raw[0] == 0xEF && raw[1] == 0xBB && raw[2] == 0xBF) ? 3u : 0u;
            playlist_text.assign(reinterpret_cast<const char *>(raw.data() + start_off), raw.size() - start_off);
            const std::string head = km_trim_ascii(playlist_text.substr(0, std::min<size_t>(playlist_text.size(), 32)));
            if (head.rfind("#EXTM3U", 0) != 0) return false;
            current_url = eff_url;
            if (playlist_text.find("#EXT-X-STREAM-INF:") == std::string::npos) break;
            const std::string variant = km_pick_hls_master_variant(playlist_text, current_url);
            if (variant.empty()) return false;
            current_url = variant;
        }

        KMHlsPlaylist parsed;
        if (!km_parse_hls_media_playlist(playlist_text, current_url, parsed, out_error)) {
            return false;
        }

        std::vector<uint8_t> init_bytes;
        std::string ext = ".mp4";
        std::string content_type = "audio/mp4";
        if (parsed.has_init) {
            std::string init_eff;
            if (!km_hls_fetch_memory(
                parsed.init_segment.url,
                headers,
                parsed.init_segment.has_range,
                parsed.init_segment.range_start,
                parsed.init_segment.range_len,
                4u * 1024u * 1024u,
                cancel,
                init_bytes,
                init_eff
            )) {
                return false;
            }
            bool has_video = false;
            if (!km_inspect_and_patch_fmp4_init(init_bytes, parsed.total_duration_sec, has_video, out_error)) {
                return false;
            }
            ext = ".mp4";
            content_type = has_video ? "video/mp4" : "audio/mp4";
        } else {
            const std::string seg_ext = km_ascii_lower(km_url_extension(parsed.segments.front().url));
            if (seg_ext == ".aac") {
                ext = ".aac";
                content_type = "audio/aac";
            } else if (seg_ext == ".mp3") {
                ext = ".mp3";
                content_type = "audio/mpeg";
            } else if (seg_ext == ".ts") {
                ext = ".ts";
                content_type = "video/mp2t";
            } else if (seg_ext == ".m4s" || seg_ext == ".mp4" || seg_ext == ".m4a") {
                ext = ".mp4";
                content_type = "audio/mp4";
            } else {
                return false;
            }
        }

        bool all_sized = true;
        int64_t total_len = static_cast<int64_t>(init_bytes.size());
        for (const auto &seg : parsed.segments) {
            if (!seg.has_range || seg.range_len <= 0) {
                all_sized = false;
                break;
            }
            total_len += seg.range_len;
        }
        if (cancel.load()) return false;

        WSADATA wsa{};
        if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) return false;
        wsa_initialized_ = true;

        GUID guid{};
        if (FAILED(CoCreateGuid(&guid))) {
            stop();
            return false;
        }
        char token_buf[40]{};
        std::snprintf(
            token_buf,
            sizeof(token_buf),
            "%08lx%04x%04x%02x%02x%02x%02x%02x%02x%02x%02x",
            static_cast<unsigned long>(guid.Data1),
            static_cast<unsigned int>(guid.Data2),
            static_cast<unsigned int>(guid.Data3),
            static_cast<unsigned int>(guid.Data4[0]),
            static_cast<unsigned int>(guid.Data4[1]),
            static_cast<unsigned int>(guid.Data4[2]),
            static_cast<unsigned int>(guid.Data4[3]),
            static_cast<unsigned int>(guid.Data4[4]),
            static_cast<unsigned int>(guid.Data4[5]),
            static_cast<unsigned int>(guid.Data4[6]),
            static_cast<unsigned int>(guid.Data4[7])
        );
        token_ = token_buf;
        headers_ = headers;
        content_type_ = content_type;
        init_bytes_ = std::move(init_bytes);
        segments_ = std::move(parsed.segments);
        total_length_ = all_sized ? total_len : -1;

        SOCKET listener = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (listener == INVALID_SOCKET) {
            stop();
            return false;
        }
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        addr.sin_port = 0;
        if (bind(listener, reinterpret_cast<const sockaddr *>(&addr), sizeof(addr)) == SOCKET_ERROR ||
            listen(listener, SOMAXCONN) == SOCKET_ERROR) {
            closesocket(listener);
            stop();
            return false;
        }
        int addr_len = sizeof(addr);
        if (getsockname(listener, reinterpret_cast<sockaddr *>(&addr), &addr_len) == SOCKET_ERROR) {
            closesocket(listener);
            stop();
            return false;
        }
        port_ = ntohs(addr.sin_port);
        {
            std::lock_guard<std::mutex> lock(mu_);
            listen_socket_ = listener;
        }
        stopping_.store(false);
        accept_thread_ = std::thread([this]() { accept_loop(); });
        out_local_url = "http://127.0.0.1:" + std::to_string(port_) + "/" + token_ + "/media" + ext;
        return true;
    }

    void stop() {
        stopping_.store(true);
        {
            std::lock_guard<std::mutex> lock(mu_);
            if (listen_socket_ != INVALID_SOCKET) {
                closesocket(listen_socket_);
                listen_socket_ = INVALID_SOCKET;
            }
            for (SOCKET s : active_clients_) {
                if (s != INVALID_SOCKET) closesocket(s);
            }
            active_clients_.clear();
        }
        if (accept_thread_.joinable()) accept_thread_.join();
        std::vector<std::thread> to_join;
        {
            std::lock_guard<std::mutex> lock(mu_);
            to_join.swap(workers_);
        }
        for (auto &worker : to_join) {
            if (worker.joinable()) worker.join();
        }
        if (wsa_initialized_) {
            WSACleanup();
            wsa_initialized_ = false;
        }
    }

    ~KMHlsProxy() { stop(); }

private:
    void accept_loop() {
        for (;;) {
            SOCKET listener = INVALID_SOCKET;
            {
                std::lock_guard<std::mutex> lock(mu_);
                listener = listen_socket_;
            }
            if (listener == INVALID_SOCKET || stopping_.load()) break;
            SOCKET client = accept(listener, nullptr, nullptr);
            if (client == INVALID_SOCKET) break;
            std::lock_guard<std::mutex> lock(mu_);
            if (stopping_.load()) {
                closesocket(client);
                break;
            }
            active_clients_.push_back(client);
            workers_.emplace_back([this, client]() { handle_client(client); });
        }
    }

    void finish_client(SOCKET sock) {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = std::find(active_clients_.begin(), active_clients_.end(), sock);
        if (it != active_clients_.end()) {
            closesocket(*it);
            active_clients_.erase(it);
        }
    }

    void stream_sized_range(SOCKET sock, int64_t start, int64_t end) {
        int64_t cursor = 0;
        const int64_t init_len = static_cast<int64_t>(init_bytes_.size());
        if (init_len > 0 && start < init_len) {
            const int64_t slice_end = std::min<int64_t>(end, init_len - 1);
            const size_t count = static_cast<size_t>(slice_end - start + 1);
            if (!send_all(sock, reinterpret_cast<const char *>(init_bytes_.data() + start), count)) {
                return;
            }
        }
        cursor = init_len;

        for (const auto &seg : segments_) {
            if (stopping_.load() || cursor > end) break;
            const int64_t seg_end = cursor + seg.range_len - 1;
            if (seg_end >= start) {
                const int64_t slice_start = std::max<int64_t>(start, cursor) - cursor;
                const int64_t slice_end = std::min<int64_t>(end, seg_end) - cursor;
                const int64_t slice_len = slice_end - slice_start + 1;
                if (!km_hls_stream_to_socket(
                    seg.url,
                    headers_,
                    true,
                    seg.range_start + slice_start,
                    slice_len,
                    stopping_,
                    sock
                )) {
                    return;
                }
            }
            cursor += seg.range_len;
        }
    }

    void stream_sequential(SOCKET sock) {
        if (!init_bytes_.empty() &&
            !send_all(sock, reinterpret_cast<const char *>(init_bytes_.data()), init_bytes_.size())) {
            return;
        }
        for (const auto &seg : segments_) {
            if (stopping_.load()) break;
            if (!km_hls_stream_to_socket(
                seg.url,
                headers_,
                seg.has_range,
                seg.range_start,
                seg.range_len,
                stopping_,
                sock
            )) {
                return;
            }
        }
    }

    void handle_client(SOCKET sock) {
        std::string raw_request;
        raw_request.reserve(4096);
        char recv_buf[4096];
        size_t header_end = std::string::npos;
        while (raw_request.size() < 65536) {
            const int n = recv(sock, recv_buf, sizeof(recv_buf), 0);
            if (n <= 0) break;
            raw_request.append(recv_buf, static_cast<size_t>(n));
            header_end = raw_request.find("\r\n\r\n");
            if (header_end != std::string::npos) break;
        }
        if (header_end == std::string::npos) {
            send_simple_http_error(sock, 400, "Bad Request");
            finish_client(sock);
            return;
        }

        const size_t first_crlf = raw_request.find("\r\n");
        const std::string req_line = raw_request.substr(0, first_crlf);
        const size_t sp1 = req_line.find(' ');
        const size_t sp2 = sp1 == std::string::npos ? std::string::npos : req_line.find(' ', sp1 + 1);
        if (sp1 == std::string::npos || sp2 == std::string::npos) {
            send_simple_http_error(sock, 400, "Bad Request");
            finish_client(sock);
            return;
        }
        const std::string method = req_line.substr(0, sp1);
        const std::string target = req_line.substr(sp1 + 1, sp2 - sp1 - 1);
        if (method != "GET" && method != "HEAD") {
            send_simple_http_error(sock, 405, "Method Not Allowed");
            finish_client(sock);
            return;
        }
        if (target.rfind("/" + token_ + "/", 0) != 0) {
            send_simple_http_error(sock, 403, "Forbidden");
            finish_client(sock);
            return;
        }

        std::string range_header;
        size_t pos = first_crlf + 2;
        while (pos < header_end) {
            const size_t next = raw_request.find("\r\n", pos);
            const size_t end = (next == std::string::npos || next > header_end) ? header_end : next;
            const std::string line = raw_request.substr(pos, end - pos);
            const size_t colon = line.find(':');
            if (colon != std::string::npos &&
                km_equals_ignore_case(km_trim_ascii(line.substr(0, colon)), "Range")) {
                range_header = km_trim_ascii(line.substr(colon + 1));
            }
            if (next == std::string::npos || next >= header_end) break;
            pos = next + 2;
        }

        if (total_length_ >= 0) {
            int64_t start = 0;
            int64_t end = total_length_ > 0 ? total_length_ - 1 : -1;
            bool partial = false;
            if (!range_header.empty()) {
                if (!km_parse_byte_range(range_header, total_length_, start, end)) {
                    const std::string r416 = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" +
                        std::to_string(total_length_) + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                    send_all(sock, r416.data(), r416.size());
                    finish_client(sock);
                    return;
                }
                partial = true;
            }
            const int64_t len = end >= start ? (end - start + 1) : 0;
            std::string resp = partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n";
            resp += "Content-Type: " + content_type_ + "\r\nAccept-Ranges: bytes\r\n";
            if (partial && end >= start) {
                resp += "Content-Range: bytes " + std::to_string(start) + "-" +
                    std::to_string(end) + "/" + std::to_string(total_length_) + "\r\n";
            }
            resp += "Content-Length: " + std::to_string(len) + "\r\nConnection: close\r\n\r\n";
            if (send_all(sock, resp.data(), resp.size()) && method == "GET" && len > 0) {
                stream_sized_range(sock, start, end);
            }
            finish_client(sock);
            return;
        }

        const std::string resp = "HTTP/1.1 200 OK\r\nContent-Type: " + content_type_ +
            "\r\nAccept-Ranges: none\r\nConnection: close\r\n\r\n";
        if (send_all(sock, resp.data(), resp.size()) && method == "GET") {
            stream_sequential(sock);
        }
        finish_client(sock);
    }

    std::mutex mu_;
    std::atomic<bool> stopping_{false};
    bool wsa_initialized_ = false;
    SOCKET listen_socket_ = INVALID_SOCKET;
    unsigned short port_ = 0;
    std::string token_;
    std::string content_type_;
    std::vector<std::pair<std::string, std::string>> headers_;
    std::vector<uint8_t> init_bytes_;
    std::vector<KMHlsSegment> segments_;
    int64_t total_length_ = -1;
    std::thread accept_thread_;
    std::vector<std::thread> workers_;
    std::vector<SOCKET> active_clients_;
};
