#include "kmplayer_mf_bridge.h"
#include <winsock2.h>
#include <ws2tcpip.h>
#include "kmplayer_mfmediaengine_abi.h"

#include <d3d11.h>
#include <mfapi.h>
#include <mferror.h>
#include <mftransform.h>
#include <objbase.h>
#include <oleauto.h>
#include <winhttp.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <new>
#include <string>
#include <thread>
#include <utility>
#include <vector>

static const GUID KM_CLSID_MFMediaEngineClassFactory =
    {0xb44392da, 0x499b, 0x446b, {0xa4, 0xcb, 0x00, 0x5f, 0xea, 0xd0, 0xe6, 0xd5}};
static const GUID KM_IID_IMFMediaEngineClassFactory =
    {0x4d645ace, 0x26aa, 0x4688, {0x9b, 0xe1, 0xdf, 0x35, 0x16, 0x99, 0x0b, 0x93}};
static const GUID KM_IID_IMFMediaEngineNotify =
    {0xfee7c112, 0xe776, 0x42b5, {0x9b, 0xbf, 0x00, 0x48, 0x52, 0x4e, 0x2b, 0xd5}};
static const GUID KM_MF_MEDIA_ENGINE_CALLBACK =
    {0xc60381b8, 0x83a4, 0x41f8, {0xa3, 0xd0, 0xde, 0x05, 0x07, 0x68, 0x49, 0xa9}};
static const GUID KM_MF_MEDIA_ENGINE_DXGI_MANAGER =
    {0x065702da, 0x1094, 0x486d, {0x86, 0x17, 0xee, 0x7c, 0xc4, 0xee, 0x46, 0x48}};
static const DWORD KM_MF_MEDIA_ENGINE_AUDIOONLY = 0x1;

int kmplayer_mf_player_bridge_version(void) { return 1; }
static const GUID KM_IID_IMFMediaEngineEx =
    {0x83015ead, 0xb1e6, 0x40d0, {0xa9, 0x8a, 0x37, 0x14, 0x5f, 0xfe, 0x1a, 0xd1}};
static const GUID KM_IID_IMFTransform =
    {0xbf94c121, 0x5b05, 0x4e6f, {0x80, 0x00, 0xba, 0x59, 0x89, 0x61, 0x41, 0x4d}};

#include "kmplayer_mf_audio_tap_impl.h"
#include "kmplayer_mf_flac_stream_impl.h"

struct KMEventQueue {
    static constexpr size_t kCapacity = 64;
    SRWLOCK lock = SRWLOCK_INIT;
    int items[kCapacity]{};
    size_t head = 0;
    size_t count = 0;

    void clear() {
        AcquireSRWLockExclusive(&lock);
        head = 0;
        count = 0;
        ReleaseSRWLockExclusive(&lock);
    }

    void push(int event) {
        AcquireSRWLockExclusive(&lock);
        if (count > 0) {
            const int last = items[(head + count - 1) % kCapacity];
            if (last == event && event != KMPLAYER_MF_EVENT_ERROR && event != KMPLAYER_MF_EVENT_ENDED) {
                ReleaseSRWLockExclusive(&lock);
                return;
            }
        }
        if (count == kCapacity) {
            if (items[head] == KMPLAYER_MF_EVENT_ERROR || items[head] == KMPLAYER_MF_EVENT_ENDED) {
                ReleaseSRWLockExclusive(&lock);
                return;
            }
            head = (head + 1) % kCapacity;
            --count;
        }
        items[(head + count) % kCapacity] = event;
        ++count;
        ReleaseSRWLockExclusive(&lock);
    }

    int pop() {
        AcquireSRWLockExclusive(&lock);
        if (count == 0) {
            ReleaseSRWLockExclusive(&lock);
            return KMPLAYER_MF_EVENT_NONE;
        }
        const int event = items[head];
        head = (head + 1) % kCapacity;
        --count;
        ReleaseSRWLockExclusive(&lock);
        return event;
    }
};

struct kmplayer_mf_player;

class KMMediaEngineNotify final : public KMIMFMediaEngineNotify {
public:
    explicit KMMediaEngineNotify(kmplayer_mf_player *owner) : owner_(owner) {}

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void **result) override;
    ULONG STDMETHODCALLTYPE AddRef() override { return static_cast<ULONG>(InterlockedIncrement(&ref_count_)); }
    ULONG STDMETHODCALLTYPE Release() override {
        const LONG remaining = InterlockedDecrement(&ref_count_);
        if (remaining == 0) delete this;
        return static_cast<ULONG>(remaining);
    }
    HRESULT STDMETHODCALLTYPE EventNotify(DWORD event, DWORD_PTR param1, DWORD param2) override;

    void detach() {
        AcquireSRWLockExclusive(&owner_lock_);
        owner_ = nullptr;
        ReleaseSRWLockExclusive(&owner_lock_);
    }

private:
    volatile LONG ref_count_ = 1;
    kmplayer_mf_player *owner_;
    SRWLOCK owner_lock_ = SRWLOCK_INIT;
};

struct KMHeaderProxy;
struct KMRawStreamProxy;
struct KMHlsProxy;

struct KMHlsFallbackState {
    std::mutex mu;
    bool done = false;
    bool ok = false;
    std::string local_url;
    std::string error_message;
    KMHlsProxy *proxy = nullptr;
};

struct kmplayer_mf_player {
    KMIMFMediaEngine *engine = nullptr;
    KMAudioTap *audio_tap = nullptr;
    bool audio_tap_installed = false;
    KMMediaEngineNotify *notify = nullptr;
    ID3D11Device *d3d_device = nullptr;
    ID3D11DeviceContext *d3d_context = nullptr;
    IMFDXGIDeviceManager *dxgi_manager = nullptr;
    UINT dxgi_reset_token = 0;
    ID3D11Texture2D *render_texture = nullptr;
    ID3D11Texture2D *staging_texture = nullptr;
    int texture_width = 0;
    int texture_height = 0;
    KMEventQueue events;
    volatile LONG last_error = 0;
    std::atomic<bool> metadata_seen{false};
    std::atomic<bool> source_loaded{false};
    std::atomic<bool> is_buffering{false};
    bool ready_emitted = false;
    bool ended_emitted = false;
    ULONGLONG load_tick_ms = 0;
    double last_eof_time = -1.0;
    ULONGLONG eof_stall_since_ms = 0;
    int requested_play_when_ready = 0;
    std::string original_uri;
    std::vector<std::pair<std::string, std::string>> original_headers;
    std::string error_detail;
    bool mf_started = false;
    CO_MTA_USAGE_COOKIE mta_cookie = nullptr;
    double volume = 1.0;
    bool muted = false;
    KMHeaderProxy *header_proxy = nullptr;
    KMRawStreamProxy *raw_proxy = nullptr;
    KMHlsProxy *hls_proxy = nullptr;
    bool hls_fallback_attempted = false;
    bool hls_fallback_in_progress = false;
    std::atomic<bool> hls_fallback_cancel{false};
    std::thread hls_fallback_thread;
    KMHlsFallbackState hls_fallback_state;
};

static void km_copy_message(char *destination, size_t size, const char *source) {
    if (!destination || size == 0) return;
    if (!source) source = "";
    std::snprintf(destination, size, "%s", source);
}

static void km_copy_hresult(char *destination, size_t size, const char *prefix, HRESULT hr) {
    if (!destination || size == 0) return;
    std::snprintf(destination, size, "%s (HRESULT 0x%08lx)", prefix, static_cast<unsigned long>(hr));
}

static std::wstring km_utf8_to_wide(const char *value) {
    if (!value || !*value) return std::wstring();
    const int count = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, value, -1, nullptr, 0);
    if (count <= 0) return std::wstring();
    std::wstring result(static_cast<size_t>(count), L'\0');
    if (MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, value, -1, result.data(), count) <= 0) {
        return std::wstring();
    }
    result.resize(static_cast<size_t>(count - 1));
    return result;
}

static std::string km_wide_to_utf8(const wchar_t *value) {
    if (!value || !*value) return std::string();
    const int count = WideCharToMultiByte(CP_UTF8, 0, value, -1, nullptr, 0, nullptr, nullptr);
    if (count <= 1) return std::string();
    std::string result(static_cast<size_t>(count), '\0');
    if (WideCharToMultiByte(CP_UTF8, 0, value, -1, result.data(), count, nullptr, nullptr) <= 0) {
        return std::string();
    }
    result.resize(static_cast<size_t>(count - 1));
    return result;
}

static std::string km_ascii_lower(std::string value) {
    for (char &ch : value) {
        ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
    }
    return value;
}

static bool km_equals_ignore_case(const std::string &a, const char *b) {
    if (!b) return false;
    const size_t len = std::strlen(b);
    if (a.size() != len) return false;
    for (size_t i = 0; i < len; ++i) {
        if (std::tolower(static_cast<unsigned char>(a[i])) !=
            std::tolower(static_cast<unsigned char>(b[i]))) {
            return false;
        }
    }
    return true;
}

static bool km_starts_with_http(const char *uri) {
    if (!uri) return false;
    const std::string lower = km_ascii_lower(std::string(uri, std::min<size_t>(std::strlen(uri), 8)));
    return lower.rfind("http://", 0) == 0 || lower.rfind("https://", 0) == 0;
}

static std::string km_trim_ascii(const std::string &value) {
    size_t start = 0;
    while (start < value.size() && std::isspace(static_cast<unsigned char>(value[start]))) ++start;
    size_t end = value.size();
    while (end > start && std::isspace(static_cast<unsigned char>(value[end - 1]))) --end;
    return value.substr(start, end - start);
}

static std::string km_url_extension(const std::string &url) {
    const size_t query_or_frag = url.find_first_of("?#");
    const std::string clean = query_or_frag == std::string::npos ? url : url.substr(0, query_or_frag);
    const size_t slash = clean.rfind('/');
    const std::string file = slash == std::string::npos ? clean : clean.substr(slash + 1);
    const size_t dot = file.rfind('.');
    if (dot == std::string::npos || dot == 0 || file.size() - dot > 10) return std::string();
    const std::string ext = file.substr(dot);
    for (size_t i = 1; i < ext.size(); ++i) {
        if (!std::isalnum(static_cast<unsigned char>(ext[i]))) return std::string();
    }
    return ext;
}

static std::string km_percent_encode(const std::string &value) {
    static const char hex[] = "0123456789ABCDEF";
    std::string out;
    out.reserve(value.size() * 2);
    for (const unsigned char c : value) {
        const bool unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
            (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~';
        if (unreserved) {
            out.push_back(static_cast<char>(c));
        } else {
            out.push_back('%');
            out.push_back(hex[(c >> 4) & 0xF]);
            out.push_back(hex[c & 0xF]);
        }
    }
    return out;
}

static int km_hex_digit(char ch) {
    if (ch >= '0' && ch <= '9') return ch - '0';
    if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
    if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
    return -1;
}

static std::string km_percent_decode(const std::string &value) {
    std::string out;
    out.reserve(value.size());
    for (size_t i = 0; i < value.size(); ++i) {
        if (value[i] == '%' && i + 2 < value.size()) {
            const int hi = km_hex_digit(value[i + 1]);
            const int lo = km_hex_digit(value[i + 2]);
            if (hi >= 0 && lo >= 0) {
                out.push_back(static_cast<char>((hi << 4) | lo));
                i += 2;
                continue;
            }
        }
        out.push_back(value[i]);
    }
    return out;
}

static bool km_is_ascii_alpha(char ch) {
    return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
}

static bool km_is_wide_ascii_alpha(wchar_t ch) {
    return (ch >= L'A' && ch <= L'Z') || (ch >= L'a' && ch <= L'z');
}

static bool km_starts_with_file_scheme(const std::string &uri) {
    return uri.size() >= 7 && km_equals_ignore_case(uri.substr(0, 7), "file://");
}

static bool km_is_windows_local_path(const std::string &uri) {
    if (uri.size() >= 3 && km_is_ascii_alpha(uri[0]) && uri[1] == ':' && (uri[2] == '\\' || uri[2] == '/')) {
        return true;
    }
    return uri.size() >= 2 && uri[0] == '\\' && uri[1] == '\\';
}

static std::wstring km_extract_wide_ascii_extension(const std::wstring &path) {
    const size_t slash = path.find_last_of(L"\\/");
    const size_t name_start = slash == std::wstring::npos ? 0 : slash + 1;
    const size_t dot = path.rfind(L'.');
    if (dot == std::wstring::npos || dot <= name_start) return std::wstring();
    const size_t ext_len = path.size() - dot;
    if (ext_len < 2 || ext_len > 10) return std::wstring();
    std::wstring ext;
    ext.reserve(ext_len);
    ext.push_back(L'.');
    for (size_t i = dot + 1; i < path.size(); ++i) {
        const wchar_t ch = path[i];
        if (ch >= L'A' && ch <= L'Z') {
            ext.push_back(static_cast<wchar_t>(ch - L'A' + L'a'));
        } else if ((ch >= L'a' && ch <= L'z') || (ch >= L'0' && ch <= L'9')) {
            ext.push_back(ch);
        } else {
            return std::wstring();
        }
    }
    return ext;
}

static std::wstring km_to_win32_open_path(const std::wstring &path) {
    if (path.rfind(L"\\\\?\\", 0) == 0 || path.rfind(L"\\\\.\\", 0) == 0) {
        return path;
    }
    if (path.size() < 248) {
        return path;
    }
    if (path.size() >= 2 && path[0] == L'\\' && path[1] == L'\\') {
        return L"\\\\?\\UNC\\" + path.substr(2);
    }
    if (path.size() >= 3 && km_is_wide_ascii_alpha(path[0]) && path[1] == L':' && path[2] == L'\\') {
        return L"\\\\?\\" + path;
    }
    return path;
}

static std::wstring km_decode_file_uri_body_to_wide(const std::string &body) {
    if (body.empty()) return std::wstring();
    bool is_unc = false;
    std::string raw_path = body;
    if (raw_path[0] == '/') {
        is_unc = false;
    } else if (raw_path.size() >= 10 && km_equals_ignore_case(raw_path.substr(0, 10), "localhost/")) {
        raw_path = raw_path.substr(9);
    } else {
        is_unc = true;
    }

    std::string decoded = km_percent_decode(raw_path);
    if (decoded.empty()) return std::wstring();
    if (is_unc) {
        decoded = "//" + decoded;
    } else if (decoded.size() >= 3 && decoded[0] == '/' && km_is_ascii_alpha(decoded[1]) && decoded[2] == ':') {
        decoded.erase(0, 1);
    }
    for (char &ch : decoded) {
        if (ch == '/') ch = '\\';
    }
    return km_utf8_to_wide(decoded.c_str());
}

static bool km_try_local_file_path_from_uri(
    const std::string &uri_utf8,
    std::wstring &out_open_path,
    std::wstring &out_url_hint
) {
    std::wstring wide_path;
    if (km_starts_with_file_scheme(uri_utf8)) {
        const std::string body = uri_utf8.substr(7);
        const size_t qf = body.find_first_of("?#");
        if (qf == std::string::npos) {
            wide_path = km_decode_file_uri_body_to_wide(body);
        } else {
            const std::wstring full_candidate = km_decode_file_uri_body_to_wide(body);
            const std::wstring full_open = km_to_win32_open_path(full_candidate);
            if (!full_open.empty() && GetFileAttributesW(full_open.c_str()) != INVALID_FILE_ATTRIBUTES) {
                wide_path = full_candidate;
            } else {
                wide_path = km_decode_file_uri_body_to_wide(body.substr(0, qf));
            }
        }
    } else if (km_is_windows_local_path(uri_utf8)) {
        wide_path = km_utf8_to_wide(uri_utf8.c_str());
        for (wchar_t &ch : wide_path) {
            if (ch == L'/') ch = L'\\';
        }
    } else {
        return false;
    }

    if (wide_path.empty()) return false;
    out_open_path = km_to_win32_open_path(wide_path);
    out_url_hint = L"file:///media" + km_extract_wide_ascii_extension(wide_path);
    return true;
}

static int km_load_local_file(
    kmplayer_mf_player *player,
    const std::wstring &open_path,
    const std::wstring &url_hint,
    int play_when_ready
) {
    // IMFMediaEngine::SetSource parses file:/// URIs via legacy Win32 URL unescaping that
    // corrupts UTF-8 percent-encoded non-ASCII characters (e.g. %E2%80%A6 -> ERROR_FILE_NOT_FOUND).
    // Opening the decoded UTF-16 path directly via MFCreateFile + SetSourceFromByteStream
    // supports full Unicode filenames, reserved characters (#, %, ?), UNC shares, and long paths.
    KMIMFMediaEngineEx *engine_ex = nullptr;
    HRESULT hr = player->engine->QueryInterface(
        KM_IID_IMFMediaEngineEx,
        reinterpret_cast<void **>(&engine_ex)
    );
    if (FAILED(hr) || !engine_ex) {
        player->engine->SetPreload(KM_MF_MEDIA_ENGINE_PRELOAD_AUTOMATIC);
        player->engine->SetAutoPlay(play_when_ready ? TRUE : FALSE);
        BSTR source = SysAllocStringLen(open_path.data(), static_cast<UINT>(open_path.size()));
        if (!source) return 0;
        if (player->audio_tap) player->audio_tap->reset();
        hr = player->engine->SetSource(source);
        SysFreeString(source);
        return SUCCEEDED(hr) ? 1 : 0;
    }

    IMFByteStream *byte_stream = nullptr;
    hr = MFCreateFile(
        MF_ACCESSMODE_READ,
        MF_OPENMODE_FAIL_IF_NOT_EXIST,
        MF_FILEFLAGS_NONE,
        open_path.c_str(),
        &byte_stream
    );
    if (hr == HRESULT_FROM_WIN32(ERROR_SHARING_VIOLATION)) {
        // MF_FILEFLAGS_ALLOW_WRITE_SHARING (0x2, Windows 8+) allows reading files opened for write.
        hr = MFCreateFile(
            MF_ACCESSMODE_READ,
            MF_OPENMODE_FAIL_IF_NOT_EXIST,
            static_cast<MF_FILE_FLAGS>(0x2),
            open_path.c_str(),
            &byte_stream
        );
    }
    if (FAILED(hr) || !byte_stream) {
        engine_ex->Release();
        InterlockedExchange(&player->last_error, static_cast<LONG>(hr));
        return 0;
    }

    byte_stream = km_maybe_wrap_oversized_flac_stream(byte_stream, url_hint);

    player->engine->SetPreload(KM_MF_MEDIA_ENGINE_PRELOAD_AUTOMATIC);
    player->engine->SetAutoPlay(play_when_ready ? TRUE : FALSE);
    BSTR hint = SysAllocStringLen(url_hint.data(), static_cast<UINT>(url_hint.size()));
    if (!hint) {
        byte_stream->Release();
        engine_ex->Release();
        return 0;
    }
    if (player->audio_tap) player->audio_tap->reset();
    hr = engine_ex->SetSourceFromByteStream(byte_stream, hint);
    SysFreeString(hint);
    byte_stream->Release();
    engine_ex->Release();
    return SUCCEEDED(hr) ? 1 : 0;
}

static std::string km_resolve_http_url(const std::string &base_url, const std::string &raw_ref) {
    const std::string ref = km_trim_ascii(raw_ref);
    if (ref.empty()) return base_url;
    if (km_starts_with_http(ref.c_str())) return ref;

    const size_t scheme_pos = base_url.find("://");
    if (scheme_pos == std::string::npos) return ref;
    const std::string scheme = base_url.substr(0, scheme_pos);
    if (ref.size() >= 2 && ref[0] == '/' && ref[1] == '/') {
        return scheme + ":" + ref;
    }

    const size_t auth_start = scheme_pos + 3;
    const size_t auth_end = base_url.find_first_of("/?#", auth_start);
    const std::string origin = auth_end == std::string::npos ? base_url : base_url.substr(0, auth_end);
    if (ref[0] == '/') return origin + ref;

    const size_t base_q_pos = base_url.find_first_of("?#");
    const std::string base_path_url = base_q_pos == std::string::npos ? base_url : base_url.substr(0, base_q_pos);
    if (ref[0] == '?') return base_path_url + ref;
    if (ref[0] == '#') {
        const size_t frag = base_url.find('#');
        return (frag == std::string::npos ? base_url : base_url.substr(0, frag)) + ref;
    }

    const size_t last_slash = base_path_url.rfind('/');
    const std::string dir = (last_slash == std::string::npos || last_slash < auth_start)
        ? origin + "/"
        : base_path_url.substr(0, last_slash + 1);
    return dir + ref;
}

static std::string km_proxy_url(unsigned short port, const std::string &token, const std::string &target_url) {
    return "http://127.0.0.1:" + std::to_string(port) + "/" + token + "/res" +
        km_url_extension(target_url) + "?u=" + km_percent_encode(target_url);
}

static std::string km_rewrite_m3u8(
    const std::string &playlist,
    const std::string &base_url,
    unsigned short port,
    const std::string &token
) {
    std::string out;
    out.reserve(playlist.size() * 2);
    size_t pos = 0;
    while (pos < playlist.size()) {
        const size_t eol = playlist.find('\n', pos);
        const bool has_nl = (eol != std::string::npos);
        const size_t line_end = has_nl ? eol : playlist.size();
        const bool has_cr = (line_end > pos && playlist[line_end - 1] == '\r');
        const std::string line = playlist.substr(pos, (has_cr ? line_end - 1 : line_end) - pos);
        const std::string trimmed = km_trim_ascii(line);

        if (trimmed.empty()) {
            out += line;
        } else if (trimmed[0] == '#') {
            std::string rewritten;
            size_t cur = 0;
            while (cur < line.size()) {
                const size_t tag = line.find("URI=\"", cur);
                if (tag == std::string::npos) {
                    rewritten.append(line, cur, line.size() - cur);
                    break;
                }
                if (tag > 0 && std::isalnum(static_cast<unsigned char>(line[tag - 1]))) {
                    rewritten.append(line, cur, tag - cur + 5);
                    cur = tag + 5;
                    continue;
                }
                const size_t val_start = tag + 5;
                const size_t val_end = line.find('"', val_start);
                if (val_end == std::string::npos) {
                    rewritten.append(line, cur, line.size() - cur);
                    break;
                }
                rewritten.append(line, cur, val_start - cur);
                const std::string raw_uri = line.substr(val_start, val_end - val_start);
                const std::string resolved = km_resolve_http_url(base_url, raw_uri);
                rewritten += km_proxy_url(port, token, resolved);
                rewritten.push_back('"');
                cur = val_end + 1;
            }
            out += rewritten;
        } else {
            const std::string resolved = km_resolve_http_url(base_url, trimmed);
            out += km_proxy_url(port, token, resolved);
        }

        if (has_cr) out.push_back('\r');
        if (has_nl) out.push_back('\n');
        pos = has_nl ? eol + 1 : playlist.size();
    }
    return out;
}

static std::string winhttp_query_header(HINTERNET request, DWORD info_level) {
    DWORD size = 0;
    WinHttpQueryHeaders(request, info_level, WINHTTP_HEADER_NAME_BY_INDEX, nullptr, &size, WINHTTP_NO_HEADER_INDEX);
    if (GetLastError() != ERROR_INSUFFICIENT_BUFFER || size < sizeof(wchar_t)) return std::string();
    std::wstring buf(size / sizeof(wchar_t), L'\0');
    if (!WinHttpQueryHeaders(request, info_level, WINHTTP_HEADER_NAME_BY_INDEX, buf.data(), &size, WINHTTP_NO_HEADER_INDEX)) {
        return std::string();
    }
    size_t chars = size / sizeof(wchar_t);
    while (chars > 0 && buf[chars - 1] == L'\0') --chars;
    buf.resize(chars);
    return km_wide_to_utf8(buf.c_str());
}

static std::string winhttp_query_url(HINTERNET request, const std::string &fallback) {
    DWORD size = 0;
    WinHttpQueryOption(request, WINHTTP_OPTION_URL, nullptr, &size);
    if (GetLastError() != ERROR_INSUFFICIENT_BUFFER || size < sizeof(wchar_t)) return fallback;
    std::wstring buf(size / sizeof(wchar_t), L'\0');
    if (!WinHttpQueryOption(request, WINHTTP_OPTION_URL, buf.data(), &size)) return fallback;
    size_t chars = size / sizeof(wchar_t);
    while (chars > 0 && buf[chars - 1] == L'\0') --chars;
    buf.resize(chars);
    const std::string resolved = km_wide_to_utf8(buf.c_str());
    return resolved.empty() ? fallback : resolved;
}

static bool send_all(SOCKET sock, const char *data, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        const int chunk = static_cast<int>(std::min<size_t>(len - sent, 65536));
        const int n = send(sock, data + sent, chunk, 0);
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

static void send_simple_http_error(SOCKET sock, int code, const char *reason) {
    char header[256]{};
    std::snprintf(
        header,
        sizeof(header),
        "HTTP/1.1 %d %s\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
        code,
        reason
    );
    send_all(sock, header, std::strlen(header));
}

struct KMHeaderProxy {
    bool start(
        const std::string &target_url,
        std::vector<std::pair<std::string, std::string>> headers,
        std::string &out_local_url
    ) {
        stop();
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
            static_cast<unsigned>(guid.Data2),
            static_cast<unsigned>(guid.Data3),
            static_cast<unsigned>(guid.Data4[0]),
            static_cast<unsigned>(guid.Data4[1]),
            static_cast<unsigned>(guid.Data4[2]),
            static_cast<unsigned>(guid.Data4[3]),
            static_cast<unsigned>(guid.Data4[4]),
            static_cast<unsigned>(guid.Data4[5]),
            static_cast<unsigned>(guid.Data4[6]),
            static_cast<unsigned>(guid.Data4[7])
        );
        token_ = token_buf;
        target_url_ = target_url;
        headers_ = std::move(headers);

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
        out_local_url = "http://127.0.0.1:" + std::to_string(port_) + "/" + token_ +
            "/media" + km_url_extension(target_url_);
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

    ~KMHeaderProxy() {
        stop();
    }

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
            if (stopping_.load()) {
                closesocket(client);
                break;
            }
            {
                std::lock_guard<std::mutex> lock(mu_);
                if (stopping_.load()) {
                    closesocket(client);
                    break;
                }
                active_clients_.push_back(client);
                workers_.emplace_back([this, client]() { handle_client(client); });
            }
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

        const std::string expected_prefix = "/" + token_ + "/";
        if (target.rfind(expected_prefix, 0) != 0) {
            send_simple_http_error(sock, 403, "Forbidden");
            finish_client(sock);
            return;
        }

        std::string upstream_url = target_url_;
        const size_t q_pos = target.find('?');
        if (q_pos != std::string::npos) {
            const std::string query = target.substr(q_pos + 1);
            size_t p = 0;
            while (p < query.size()) {
                const size_t amp = query.find('&', p);
                const std::string part = query.substr(p, (amp == std::string::npos ? query.size() : amp) - p);
                if (part.rfind("u=", 0) == 0) {
                    upstream_url = km_percent_decode(part.substr(2));
                    break;
                }
                p = amp == std::string::npos ? query.size() : amp + 1;
            }
        }
        if (!km_starts_with_http(upstream_url.c_str())) {
            send_simple_http_error(sock, 400, "Invalid Upstream URL");
            finish_client(sock);
            return;
        }

        std::vector<std::pair<std::string, std::string>> client_headers;
        bool client_has_range = false;
        size_t hdr_pos = first_crlf + 2;
        while (hdr_pos < header_end) {
            const size_t next = raw_request.find("\r\n", hdr_pos);
            const size_t end = (next == std::string::npos || next > header_end) ? header_end : next;
            const std::string line = raw_request.substr(hdr_pos, end - hdr_pos);
            const size_t colon = line.find(':');
            if (colon != std::string::npos) {
                const std::string hname = km_trim_ascii(line.substr(0, colon));
                const std::string hval = km_trim_ascii(line.substr(colon + 1));
                if (km_equals_ignore_case(hname, "Range") ||
                    km_equals_ignore_case(hname, "If-Range") ||
                    km_equals_ignore_case(hname, "If-Match") ||
                    km_equals_ignore_case(hname, "If-Modified-Since")) {
                    if (km_equals_ignore_case(hname, "Range")) client_has_range = true;
                    client_headers.emplace_back(hname, hval);
                }
            }
            hdr_pos = end + 2;
        }

        const std::wstring wide_url = km_utf8_to_wide(upstream_url.c_str());
        URL_COMPONENTS uc{};
        uc.dwStructSize = sizeof(uc);
        uc.dwSchemeLength = static_cast<DWORD>(-1);
        uc.dwHostNameLength = static_cast<DWORD>(-1);
        uc.dwUrlPathLength = static_cast<DWORD>(-1);
        uc.dwExtraInfoLength = static_cast<DWORD>(-1);
        if (wide_url.empty() || !WinHttpCrackUrl(wide_url.c_str(), static_cast<DWORD>(wide_url.size()), 0, &uc) ||
            (uc.nScheme != INTERNET_SCHEME_HTTP && uc.nScheme != INTERNET_SCHEME_HTTPS) ||
            uc.dwHostNameLength == 0) {
            send_simple_http_error(sock, 400, "Bad URL");
            finish_client(sock);
            return;
        }

        std::wstring custom_ua = L"KMPlayer";
        std::string extra_block;
        for (const auto &h : headers_) {
            if (km_equals_ignore_case(h.first, "User-Agent")) {
                const std::wstring wua = km_utf8_to_wide(h.second.c_str());
                if (!wua.empty()) custom_ua = wua;
                continue;
            }
            if (km_equals_ignore_case(h.first, "Host")) continue;
            if (client_has_range && km_equals_ignore_case(h.first, "Range")) continue;
            extra_block += h.first + ": " + h.second + "\r\n";
        }
        for (const auto &h : client_headers) {
            extra_block += h.first + ": " + h.second + "\r\n";
        }

        const std::wstring host(uc.lpszHostName, uc.dwHostNameLength);
        std::wstring path_and_query = uc.dwUrlPathLength > 0
            ? std::wstring(uc.lpszUrlPath, uc.dwUrlPathLength)
            : std::wstring(L"/");
        if (uc.lpszExtraInfo && uc.dwExtraInfoLength > 0) {
            path_and_query.append(uc.lpszExtraInfo, uc.dwExtraInfoLength);
        }

        HINTERNET session = WinHttpOpen(
            custom_ua.c_str(),
            WINHTTP_ACCESS_TYPE_DEFAULT_PROXY,
            WINHTTP_NO_PROXY_NAME,
            WINHTTP_NO_PROXY_BYPASS,
            0
        );
        HINTERNET connect = nullptr;
        HINTERNET request = nullptr;
        if (session) {
            WinHttpSetTimeouts(session, 15000, 15000, 30000, 30000);
            connect = WinHttpConnect(session, host.c_str(), uc.nPort, 0);
        }
        if (connect) {
            const std::wstring wmethod = km_utf8_to_wide(method.c_str());
            const DWORD flags = uc.nScheme == INTERNET_SCHEME_HTTPS ? WINHTTP_FLAG_SECURE : 0;
            request = WinHttpOpenRequest(
                connect,
                wmethod.c_str(),
                path_and_query.c_str(),
                nullptr,
                WINHTTP_NO_REFERER,
                WINHTTP_DEFAULT_ACCEPT_TYPES,
                flags
            );
        }
        if (request) {
            DWORD redirect = WINHTTP_OPTION_REDIRECT_POLICY_ALWAYS;
            WinHttpSetOption(request, WINHTTP_OPTION_REDIRECT_POLICY, &redirect, sizeof(redirect));
            if (!extra_block.empty()) {
                const std::wstring wide_hdrs = km_utf8_to_wide(extra_block.c_str());
                if (!wide_hdrs.empty()) {
                    WinHttpAddRequestHeaders(
                        request,
                        wide_hdrs.c_str(),
                        static_cast<DWORD>(wide_hdrs.size()),
                        WINHTTP_ADDREQ_FLAG_ADD | WINHTTP_ADDREQ_FLAG_REPLACE
                    );
                }
            }
        }

        if (!request ||
            !WinHttpSendRequest(request, WINHTTP_NO_ADDITIONAL_HEADERS, 0, WINHTTP_NO_REQUEST_DATA, 0, 0, 0) ||
            !WinHttpReceiveResponse(request, nullptr)) {
            if (request) WinHttpCloseHandle(request);
            if (connect) WinHttpCloseHandle(connect);
            if (session) WinHttpCloseHandle(session);
            send_simple_http_error(sock, 502, "Bad Gateway");
            finish_client(sock);
            return;
        }

        DWORD status_code = 502;
        DWORD status_size = sizeof(status_code);
        WinHttpQueryHeaders(
            request,
            WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
            WINHTTP_HEADER_NAME_BY_INDEX,
            &status_code,
            &status_size,
            WINHTTP_NO_HEADER_INDEX
        );
        std::string status_text = winhttp_query_header(request, WINHTTP_QUERY_STATUS_TEXT);
        if (status_text.empty()) status_text = "OK";
        const std::string content_type = winhttp_query_header(request, WINHTTP_QUERY_CONTENT_TYPE);
        const std::string content_length = winhttp_query_header(request, WINHTTP_QUERY_CONTENT_LENGTH);
        const std::string content_range = winhttp_query_header(request, WINHTTP_QUERY_CONTENT_RANGE);
        const std::string accept_ranges = winhttp_query_header(request, WINHTTP_QUERY_ACCEPT_RANGES);
        const std::string effective_url = winhttp_query_url(request, upstream_url);

        const std::string lower_ct = km_ascii_lower(content_type);
        const std::string lower_ext = km_ascii_lower(km_url_extension(effective_url));
        const bool hls_candidate = status_code == 200 && method == "GET" &&
            (lower_ct.find("mpegurl") != std::string::npos || lower_ext == ".m3u8" || lower_ext == ".m3u");

        std::string initial_chunk;
        bool treat_as_playlist = false;
        if (hls_candidate && !stopping_.load()) {
            DWORD avail = 0;
            char buf[65536];
            while (!stopping_.load() && WinHttpQueryDataAvailable(request, &avail) && avail > 0) {
                const DWORD to_read = std::min<DWORD>(avail, static_cast<DWORD>(sizeof(buf)));
                DWORD read = 0;
                if (!WinHttpReadData(request, buf, to_read, &read) || read == 0) break;
                initial_chunk.append(buf, read);
                if (initial_chunk.size() >= 7) {
                    const std::string head = km_trim_ascii(initial_chunk.substr(0, std::min<size_t>(initial_chunk.size(), 64)));
                    if (head.rfind("#EXTM3U", 0) == 0) treat_as_playlist = true;
                    break;
                }
            }
        }

        if (treat_as_playlist) {
            constexpr size_t max_playlist = 8u * 1024u * 1024u;
            DWORD avail = 0;
            char buf[65536];
            bool overflow = false;
            while (!stopping_.load() && WinHttpQueryDataAvailable(request, &avail) && avail > 0) {
                const DWORD to_read = std::min<DWORD>(avail, static_cast<DWORD>(sizeof(buf)));
                DWORD read = 0;
                if (!WinHttpReadData(request, buf, to_read, &read) || read == 0) break;
                if (initial_chunk.size() + read > max_playlist) {
                    overflow = true;
                    break;
                }
                initial_chunk.append(buf, read);
            }
            if (!overflow && !stopping_.load()) {
                const std::string rewritten = km_rewrite_m3u8(initial_chunk, effective_url, port_, token_);
                const std::string resp_hdr =
                    "HTTP/1.1 200 OK\r\n"
                    "Content-Type: application/vnd.apple.mpegurl\r\n"
                    "Content-Length: " + std::to_string(rewritten.size()) + "\r\n"
                    "Connection: close\r\n\r\n";
                if (send_all(sock, resp_hdr.data(), resp_hdr.size())) {
                    send_all(sock, rewritten.data(), rewritten.size());
                }
                WinHttpCloseHandle(request);
                WinHttpCloseHandle(connect);
                WinHttpCloseHandle(session);
                finish_client(sock);
                return;
            }
        }

        std::string resp_hdr = "HTTP/1.1 " + std::to_string(status_code) + " " + status_text + "\r\n";
        if (!content_type.empty()) resp_hdr += "Content-Type: " + content_type + "\r\n";
        if (!content_length.empty()) resp_hdr += "Content-Length: " + content_length + "\r\n";
        if (!content_range.empty()) resp_hdr += "Content-Range: " + content_range + "\r\n";
        if (!accept_ranges.empty()) resp_hdr += "Accept-Ranges: " + accept_ranges + "\r\n";
        resp_hdr += "Connection: close\r\n\r\n";

        bool ok = send_all(sock, resp_hdr.data(), resp_hdr.size());
        if (ok && !initial_chunk.empty()) {
            ok = send_all(sock, initial_chunk.data(), initial_chunk.size());
        }
        if (ok && method == "GET") {
            DWORD avail = 0;
            char buf[65536];
            while (!stopping_.load() && WinHttpQueryDataAvailable(request, &avail) && avail > 0) {
                const DWORD to_read = std::min<DWORD>(avail, static_cast<DWORD>(sizeof(buf)));
                DWORD read = 0;
                if (!WinHttpReadData(request, buf, to_read, &read) || read == 0) break;
                if (!send_all(sock, buf, read)) break;
            }
        }

        WinHttpCloseHandle(request);
        WinHttpCloseHandle(connect);
        WinHttpCloseHandle(session);
        finish_client(sock);
    }

    std::mutex mu_;
    std::atomic<bool> stopping_{false};
    bool wsa_initialized_ = false;
    SOCKET listen_socket_ = INVALID_SOCKET;
    unsigned short port_ = 0;
    std::string token_;
    std::string target_url_;
    std::vector<std::pair<std::string, std::string>> headers_;
    std::thread accept_thread_;
    std::vector<std::thread> workers_;
    std::vector<SOCKET> active_clients_;
};

static std::string km_mime_extension(const std::string &mime) {
    const size_t semi = mime.find(';');
    const std::string base = km_ascii_lower(km_trim_ascii(semi == std::string::npos ? mime : mime.substr(0, semi)));
    if (base == "audio/mpeg" || base == "audio/mp3") return ".mp3";
    if (base == "audio/mp4" || base == "audio/aac" || base == "audio/x-m4a" || base == "audio/m4a") return ".m4a";
    if (base == "audio/ogg" || base == "audio/opus" || base == "application/ogg") return ".ogg";
    if (base == "audio/flac" || base == "audio/x-flac") return ".flac";
    if (base == "audio/wav" || base == "audio/x-wav" || base == "audio/wave") return ".wav";
    if (base == "audio/webm") return ".webm";
    if (base == "video/mp4") return ".mp4";
    if (base == "video/webm") return ".webm";
    if (base == "video/x-matroska") return ".mkv";
    if (base == "video/quicktime") return ".mov";
    if (base == "video/mp2t") return ".ts";
    if (base == "application/vnd.apple.mpegurl" || base == "application/x-mpegurl") return ".m3u8";
    return std::string();
}

static bool km_parse_byte_range(
    const std::string &header,
    int64_t total_length,
    int64_t &out_start,
    int64_t &out_end
) {
    if (header.size() < 6 || !km_equals_ignore_case(header.substr(0, 6), "bytes=")) return false;
    std::string spec = header.substr(6);
    const size_t comma = spec.find(',');
    if (comma != std::string::npos) spec = spec.substr(0, comma);
    spec = km_trim_ascii(spec);
    const size_t dash = spec.find('-');
    if (dash == std::string::npos) return false;
    const std::string start_str = km_trim_ascii(spec.substr(0, dash));
    const std::string end_str = km_trim_ascii(spec.substr(dash + 1));

    if (start_str.empty()) {
        if (end_str.empty() || total_length <= 0) return false;
        char *ep = nullptr;
        const long long suffix = std::strtoll(end_str.c_str(), &ep, 10);
        if (!ep || *ep != '\0' || suffix <= 0) return false;
        out_start = suffix >= total_length ? 0 : total_length - suffix;
        out_end = total_length - 1;
        return true;
    }

    char *sp = nullptr;
    const long long start = std::strtoll(start_str.c_str(), &sp, 10);
    if (!sp || *sp != '\0' || start < 0) return false;
    if (total_length >= 0 && start >= total_length) return false;

    if (end_str.empty()) {
        out_start = start;
        out_end = total_length >= 0 ? (total_length - 1) : -1;
        return true;
    }

    char *ep = nullptr;
    const long long end = std::strtoll(end_str.c_str(), &ep, 10);
    if (!ep || *ep != '\0' || end < start) return false;
    out_start = start;
    out_end = (total_length >= 0 && end >= total_length) ? (total_length - 1) : end;
    return true;
}

#include "kmplayer_mf_hls_proxy_impl.h"

struct KMRawStreamProxy {
    bool start(
        const std::string &mime_type,
        const kmplayer_mf_raw_callbacks &callbacks,
        std::string &out_local_url
    ) {
        stop(false);
        if (!callbacks.open || !callbacks.read || !callbacks.close_reader) return false;

        WSADATA wsa{};
        if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) return false;
        wsa_initialized_ = true;

        GUID guid{};
        if (FAILED(CoCreateGuid(&guid))) {
            stop(false);
            return false;
        }
        char token_buf[40]{};
        std::snprintf(
            token_buf,
            sizeof(token_buf),
            "%08lx%04x%04x%02x%02x%02x%02x%02x%02x%02x%02x",
            static_cast<unsigned long>(guid.Data1),
            static_cast<unsigned long>(guid.Data2),
            static_cast<unsigned long>(guid.Data3),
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
        content_type_ = mime_type.empty() ? "application/octet-stream" : mime_type;
        cb_ = callbacks;

        SOCKET listener = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
        if (listener == INVALID_SOCKET) {
            stop(false);
            return false;
        }
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        addr.sin_port = 0;
        if (bind(listener, reinterpret_cast<const sockaddr *>(&addr), sizeof(addr)) == SOCKET_ERROR ||
            listen(listener, SOMAXCONN) == SOCKET_ERROR) {
            closesocket(listener);
            stop(false);
            return false;
        }
        int addr_len = sizeof(addr);
        if (getsockname(listener, reinterpret_cast<sockaddr *>(&addr), &addr_len) == SOCKET_ERROR) {
            closesocket(listener);
            stop(false);
            return false;
        }
        port_ = ntohs(addr.sin_port);
        {
            std::lock_guard<std::mutex> lock(mu_);
            listen_socket_ = listener;
        }
        stopping_.store(false);
        owns_callback_ = true;
        accept_thread_ = std::thread([this]() { accept_loop(); });
        out_local_url = "http://127.0.0.1:" + std::to_string(port_) + "/" + token_ +
            "/media" + km_mime_extension(content_type_);
        return true;
    }

    void release_ownership() {
        owns_callback_ = false;
    }

    void stop(bool invoke_destroy = true) {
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
        if (invoke_destroy && owns_callback_ && cb_.destroy) {
            owns_callback_ = false;
            cb_.destroy(cb_.user_data);
            cb_.destroy = nullptr;
            cb_.user_data = nullptr;
        }
        if (wsa_initialized_) {
            WSACleanup();
            wsa_initialized_ = false;
        }
    }

    ~KMRawStreamProxy() {
        stop(true);
    }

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
            if (stopping_.load()) {
                closesocket(client);
                break;
            }
            {
                std::lock_guard<std::mutex> lock(mu_);
                if (stopping_.load()) {
                    closesocket(client);
                    break;
                }
                active_clients_.push_back(client);
                workers_.emplace_back([this, client]() { handle_client(client); });
            }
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
        const std::string expected_prefix = "/" + token_ + "/";
        if (target.rfind(expected_prefix, 0) != 0) {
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
            if (colon != std::string::npos) {
                const std::string name = km_trim_ascii(line.substr(0, colon));
                if (km_equals_ignore_case(name, "Range")) {
                    range_header = km_trim_ascii(line.substr(colon + 1));
                }
            }
            if (next == std::string::npos || next >= header_end) break;
            pos = next + 2;
        }

        const int64_t total_len = cb_.content_length;
        int64_t start = 0;
        int64_t end = total_len > 0 ? (total_len - 1) : -1;
        bool partial = false;

        if (!range_header.empty() && cb_.seekable) {
            if (!km_parse_byte_range(range_header, total_len, start, end)) {
                std::string resp = "HTTP/1.1 416 Range Not Satisfiable\r\n";
                if (total_len >= 0) resp += "Content-Range: bytes */" + std::to_string(total_len) + "\r\n";
                resp += "Content-Length: 0\r\nConnection: close\r\n\r\n";
                send_all(sock, resp.data(), resp.size());
                finish_client(sock);
                return;
            }
            partial = true;
        }

        int64_t length_to_send = -1;
        if (partial && end >= start) {
            length_to_send = end - start + 1;
        } else if (!partial && total_len >= 0) {
            length_to_send = total_len;
        }

        std::string resp = partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n";
        resp += "Content-Type: " + content_type_ + "\r\n";
        resp += std::string("Accept-Ranges: ") + (cb_.seekable ? "bytes" : "none") + "\r\n";
        if (partial && end >= start) {
            resp += "Content-Range: bytes " + std::to_string(start) + "-" + std::to_string(end) + "/" +
                (total_len >= 0 ? std::to_string(total_len) : "*") + "\r\n";
        }
        if (length_to_send >= 0) {
            resp += "Content-Length: " + std::to_string(length_to_send) + "\r\n";
        }
        resp += "Connection: close\r\n\r\n";
        if (!send_all(sock, resp.data(), resp.size()) || method == "HEAD" || length_to_send == 0) {
            finish_client(sock);
            return;
        }

        void *reader = cb_.open(cb_.user_data, start, length_to_send);
        if (!reader) {
            finish_client(sock);
            return;
        }
        uint8_t buf[65536];
        int64_t remaining = length_to_send;
        while (!stopping_.load()) {
            int to_read = static_cast<int>(sizeof(buf));
            if (remaining >= 0) {
                if (remaining == 0) break;
                if (remaining < to_read) to_read = static_cast<int>(remaining);
            }
            const int n = cb_.read(reader, buf, to_read);
            if (n <= 0) break;
            if (!send_all(sock, reinterpret_cast<const char *>(buf), static_cast<size_t>(n))) break;
            if (remaining >= 0) remaining -= n;
        }
        cb_.close_reader(reader);
        finish_client(sock);
    }

    std::mutex mu_;
    std::atomic<bool> stopping_{false};
    bool wsa_initialized_ = false;
    bool owns_callback_ = false;
    SOCKET listen_socket_ = INVALID_SOCKET;
    unsigned short port_ = 0;
    std::string token_;
    std::string content_type_;
    kmplayer_mf_raw_callbacks cb_{};
    std::thread accept_thread_;
    std::vector<std::thread> workers_;
    std::vector<SOCKET> active_clients_;
};

static void km_stop_hls_fallback(kmplayer_mf_player *player) {
    if (!player) return;
    player->hls_fallback_cancel.store(true);
    if (player->hls_fallback_thread.joinable()) {
        player->hls_fallback_thread.join();
    }
    KMHlsProxy *unattached = nullptr;
    {
        std::lock_guard<std::mutex> lock(player->hls_fallback_state.mu);
        unattached = player->hls_fallback_state.proxy;
        player->hls_fallback_state.proxy = nullptr;
        player->hls_fallback_state.done = false;
        player->hls_fallback_state.ok = false;
        player->hls_fallback_state.local_url.clear();
        player->hls_fallback_state.error_message.clear();
    }
    if (unattached) {
        unattached->stop();
        delete unattached;
    }
    player->hls_fallback_in_progress = false;
    if (player->hls_proxy) {
        player->hls_proxy->stop();
        delete player->hls_proxy;
        player->hls_proxy = nullptr;
    }
}

static void km_reset_playback_tracking(kmplayer_mf_player *player, int play_when_ready) {
    player->events.clear();
    InterlockedExchange(&player->last_error, 0);
    player->metadata_seen.store(false, std::memory_order_release);
    player->source_loaded.store(false, std::memory_order_release);
    player->is_buffering.store(true, std::memory_order_release);
    player->ready_emitted = false;
    player->ended_emitted = false;
    player->load_tick_ms = GetTickCount64();
    player->last_eof_time = -1.0;
    player->eof_stall_since_ms = 0;
    player->requested_play_when_ready = play_when_ready ? 1 : 0;
    player->error_detail.clear();
}

static void km_release_video_textures(kmplayer_mf_player *player) {
    if (!player) return;
    if (player->staging_texture) {
        player->staging_texture->Release();
        player->staging_texture = nullptr;
    }
    if (player->render_texture) {
        player->render_texture->Release();
        player->render_texture = nullptr;
    }
    player->texture_width = 0;
    player->texture_height = 0;
}

static HRESULT km_create_video_textures(kmplayer_mf_player *player, int width, int height) {
    if (!player || !player->d3d_device || width <= 0 || height <= 0) return E_INVALIDARG;
    if (player->render_texture && player->staging_texture &&
        player->texture_width == width && player->texture_height == height) {
        return S_OK;
    }

    km_release_video_textures(player);

    D3D11_TEXTURE2D_DESC render_desc = {};
    render_desc.Width = static_cast<UINT>(width);
    render_desc.Height = static_cast<UINT>(height);
    render_desc.MipLevels = 1;
    render_desc.ArraySize = 1;
    render_desc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    render_desc.SampleDesc.Count = 1;
    render_desc.Usage = D3D11_USAGE_DEFAULT;
    render_desc.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;

    HRESULT hr = player->d3d_device->CreateTexture2D(&render_desc, nullptr, &player->render_texture);
    if (FAILED(hr)) return hr;

    D3D11_TEXTURE2D_DESC staging_desc = render_desc;
    staging_desc.Usage = D3D11_USAGE_STAGING;
    staging_desc.BindFlags = 0;
    staging_desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
    hr = player->d3d_device->CreateTexture2D(&staging_desc, nullptr, &player->staging_texture);
    if (FAILED(hr)) {
        km_release_video_textures(player);
        return hr;
    }

    player->texture_width = width;
    player->texture_height = height;
    return S_OK;
}

HRESULT STDMETHODCALLTYPE KMMediaEngineNotify::QueryInterface(REFIID iid, void **result) {
    if (!result) return E_POINTER;
    if (IsEqualIID(iid, IID_IUnknown) || IsEqualIID(iid, KM_IID_IMFMediaEngineNotify)) {
        *result = static_cast<KMIMFMediaEngineNotify *>(this);
        AddRef();
        return S_OK;
    }
    *result = nullptr;
    return E_NOINTERFACE;
}

HRESULT STDMETHODCALLTYPE KMMediaEngineNotify::EventNotify(DWORD event, DWORD_PTR param1, DWORD param2) {
    AcquireSRWLockShared(&owner_lock_);
    kmplayer_mf_player *player = owner_;
    KMIMFMediaEngine *engine = player ? player->engine : nullptr;
    if (!player || !engine) {
        ReleaseSRWLockShared(&owner_lock_);
        return S_OK;
    }

    switch (event) {
        case KM_MF_MEDIA_ENGINE_EVENT_LOADEDMETADATA:
            player->metadata_seen.store(true, std::memory_order_release);
            break;
        case KM_MF_MEDIA_ENGINE_EVENT_LOADEDDATA:
        case KM_MF_MEDIA_ENGINE_EVENT_CANPLAY:
        case KM_MF_MEDIA_ENGINE_EVENT_CANPLAYTHROUGH:
        case KM_MF_MEDIA_ENGINE_EVENT_PLAYING:
            if (!engine->IsEnded()) {
                player->events.push(KMPLAYER_MF_EVENT_READY);
                player->events.push(KMPLAYER_MF_EVENT_BUFFERING_ENDED);
            }
            break;
        case KM_MF_MEDIA_ENGINE_EVENT_SEEKING:
        case KM_MF_MEDIA_ENGINE_EVENT_BUFFERINGSTARTED:
            player->events.push(KMPLAYER_MF_EVENT_BUFFERING_STARTED);
            break;
        case KM_MF_MEDIA_ENGINE_EVENT_WAITING:
            if (!(engine->IsPaused() && engine->GetReadyState() >= 2)) {
                player->events.push(KMPLAYER_MF_EVENT_BUFFERING_STARTED);
            }
            break;
        case KM_MF_MEDIA_ENGINE_EVENT_STALLED:
            // STALLED has no paired BUFFERINGENDED in Media Foundation; ignore when paused or
            // when sufficient future data is already buffered.
            if (!engine->IsPaused() && engine->GetReadyState() < 3) {
                player->events.push(KMPLAYER_MF_EVENT_BUFFERING_STARTED);
            }
            break;
        case KM_MF_MEDIA_ENGINE_EVENT_PROGRESS:
        case KM_MF_MEDIA_ENGINE_EVENT_SUSPEND:
            if (player->is_buffering.load(std::memory_order_acquire)) {
                const USHORT rs = engine->GetReadyState();
                if (rs >= 3 || (engine->IsPaused() && rs >= 2)) {
                    player->events.push(KMPLAYER_MF_EVENT_BUFFERING_ENDED);
                }
            }
            break;
        case KM_MF_MEDIA_ENGINE_EVENT_SEEKED:
        case KM_MF_MEDIA_ENGINE_EVENT_BUFFERINGENDED:
            player->events.push(KMPLAYER_MF_EVENT_BUFFERING_ENDED);
            break;
        case KM_MF_MEDIA_ENGINE_EVENT_ENDED:
            player->events.push(KMPLAYER_MF_EVENT_ENDED);
            break;
        case KM_MF_MEDIA_ENGINE_EVENT_ERROR:
            InterlockedExchange(&player->last_error, static_cast<LONG>(param2 ? param2 : param1));
            player->events.push(KMPLAYER_MF_EVENT_ERROR);
            break;
        default:
            break;
    }
    ReleaseSRWLockShared(&owner_lock_);
    return S_OK;
}

kmplayer_mf_player *kmplayer_mf_player_create(int audio_only, char *error_message, size_t error_message_size) {
    kmplayer_mf_player *player = new (std::nothrow) kmplayer_mf_player();
    if (!player) {
        km_copy_message(error_message, error_message_size, "out of memory");
        return nullptr;
    }

    HRESULT hr = CoIncrementMTAUsage(&player->mta_cookie);
    if (FAILED(hr)) {
        km_copy_hresult(error_message, error_message_size, "CoIncrementMTAUsage failed", hr);
        delete player;
        return nullptr;
    }

    hr = MFStartup(MF_VERSION, MFSTARTUP_FULL);
    if (FAILED(hr)) {
        km_copy_hresult(error_message, error_message_size, "MFStartup failed", hr);
        CoDecrementMTAUsage(player->mta_cookie);
        player->mta_cookie = nullptr;
        delete player;
        return nullptr;
    }
    player->mf_started = true;

    player->notify = new (std::nothrow) KMMediaEngineNotify(player);
    if (!player->notify) {
        km_copy_message(error_message, error_message_size, "out of memory");
        kmplayer_mf_player_destroy(player);
        return nullptr;
    }

    KMIMFMediaEngineClassFactory *factory = nullptr;
    hr = CoCreateInstance(
        KM_CLSID_MFMediaEngineClassFactory,
        nullptr,
        CLSCTX_INPROC_SERVER,
        KM_IID_IMFMediaEngineClassFactory,
        reinterpret_cast<void **>(&factory)
    );
    if (FAILED(hr) || !factory) {
        km_copy_hresult(error_message, error_message_size, "Media Foundation Media Engine is unavailable", hr);
        kmplayer_mf_player_destroy(player);
        return nullptr;
    }

    IMFAttributes *attributes = nullptr;
    hr = MFCreateAttributes(&attributes, audio_only ? 1 : 2);
    if (SUCCEEDED(hr)) {
        hr = attributes->SetUnknown(KM_MF_MEDIA_ENGINE_CALLBACK, player->notify);
    }
    if (SUCCEEDED(hr) && !audio_only) {
        D3D_FEATURE_LEVEL feature_level = D3D_FEATURE_LEVEL_11_0;
        hr = D3D11CreateDevice(
            nullptr,
            D3D_DRIVER_TYPE_HARDWARE,
            nullptr,
            D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            nullptr,
            0,
            D3D11_SDK_VERSION,
            &player->d3d_device,
            &feature_level,
            &player->d3d_context
        );
        if (FAILED(hr)) {
            hr = D3D11CreateDevice(
                nullptr,
                D3D_DRIVER_TYPE_WARP,
                nullptr,
                D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                nullptr,
                0,
                D3D11_SDK_VERSION,
                &player->d3d_device,
                &feature_level,
                &player->d3d_context
            );
        }
    }
    if (SUCCEEDED(hr) && !audio_only) {
        hr = MFCreateDXGIDeviceManager(&player->dxgi_reset_token, &player->dxgi_manager);
    }
    if (SUCCEEDED(hr) && !audio_only) {
        hr = player->dxgi_manager->ResetDevice(player->d3d_device, player->dxgi_reset_token);
    }
    if (SUCCEEDED(hr) && !audio_only) {
        hr = attributes->SetUnknown(KM_MF_MEDIA_ENGINE_DXGI_MANAGER, player->dxgi_manager);
    }
    if (SUCCEEDED(hr)) {
        hr = factory->CreateInstance(audio_only ? KM_MF_MEDIA_ENGINE_AUDIOONLY : 0u, attributes, &player->engine);
    }

    if (attributes) attributes->Release();
    factory->Release();

    if (FAILED(hr) || !player->engine) {
        km_copy_hresult(error_message, error_message_size, "Unable to create IMFMediaEngine", hr);
        kmplayer_mf_player_destroy(player);
        return nullptr;
    }

    // IMFMediaEngineEx::InsertAudioEffect is vtable slot 61 (Windows ABI).
    // Insert an optional pass-through transform before loading media, so
    // consumers can enable PCM analysis later without restarting playback.
    IUnknown *engine_ex = nullptr;
    if (SUCCEEDED(player->engine->QueryInterface(KM_IID_IMFMediaEngineEx,
        reinterpret_cast<void **>(&engine_ex))) && engine_ex) {
        KMAudioTap *tap = new (std::nothrow) KMAudioTap();
        if (tap) {
            using InsertAudioEffect = HRESULT (STDMETHODCALLTYPE *)(void *, IUnknown *, BOOL);
            void **methods = *reinterpret_cast<void ***>(engine_ex);
            auto insert = reinterpret_cast<InsertAudioEffect>(methods[61]);
            if (SUCCEEDED(insert(engine_ex, static_cast<IMFTransform *>(tap), TRUE))) {
                player->audio_tap = tap;
                player->audio_tap_installed = true;
            } else {
                tap->Release();
            }
        }
        engine_ex->Release();
    }
    return player;
}

void kmplayer_mf_player_destroy(kmplayer_mf_player *player) {
    if (!player) return;
    if (player->notify) player->notify->detach();
    km_stop_hls_fallback(player);
    if (player->engine) {
        player->engine->Pause();
        player->engine->Shutdown();
        player->engine->Release();
        player->engine = nullptr;
    }
    if (player->header_proxy) {
        player->header_proxy->stop();
        delete player->header_proxy;
        player->header_proxy = nullptr;
    }
    if (player->raw_proxy) {
        player->raw_proxy->stop(true);
        delete player->raw_proxy;
        player->raw_proxy = nullptr;
    }
    if (player->audio_tap) {
        player->audio_tap->enable(false);
        player->audio_tap->Release();
        player->audio_tap = nullptr;
    }
    if (player->notify) {
        player->notify->Release();
        player->notify = nullptr;
    }
    km_release_video_textures(player);
    if (player->dxgi_manager) {
        player->dxgi_manager->Release();
        player->dxgi_manager = nullptr;
    }
    if (player->d3d_context) {
        player->d3d_context->Release();
        player->d3d_context = nullptr;
    }
    if (player->d3d_device) {
        player->d3d_device->Release();
        player->d3d_device = nullptr;
    }
    if (player->mf_started) {
        MFShutdown();
        player->mf_started = false;
    }
    if (player->mta_cookie) {
        CoDecrementMTAUsage(player->mta_cookie);
        player->mta_cookie = nullptr;
    }
    delete player;
}

int kmplayer_mf_player_load_with_headers(
    kmplayer_mf_player *player,
    const char *uri_utf8,
    const char *const *header_names,
    const char *const *header_values,
    int header_count,
    int play_when_ready
) {
    if (!player || !player->engine || !uri_utf8) return 0;

    km_stop_hls_fallback(player);
    km_reset_playback_tracking(player, play_when_ready);
    player->hls_fallback_attempted = false;
    player->original_uri = uri_utf8;
    player->original_headers.clear();
    player->engine->Pause();
    if (player->header_proxy) {
        player->header_proxy->stop();
        delete player->header_proxy;
        player->header_proxy = nullptr;
    }
    if (player->raw_proxy) {
        player->raw_proxy->stop(true);
        delete player->raw_proxy;
        player->raw_proxy = nullptr;
    }

    std::string effective_uri = uri_utf8;
    if (header_count > 0 && header_names && header_values && km_starts_with_http(uri_utf8)) {
        std::vector<std::pair<std::string, std::string>> headers;
        headers.reserve(static_cast<size_t>(header_count));
        for (int index = 0; index < header_count; ++index) {
            const char *name = header_names[index];
            const char *value = header_values[index];
            if (name && name[0] && value) headers.emplace_back(name, value);
        }
        player->original_headers = headers;
        if (!headers.empty()) {
            auto *proxy = new (std::nothrow) KMHeaderProxy();
            std::string local_url;
            if (!proxy || !proxy->start(effective_uri, std::move(headers), local_url)) {
                delete proxy;
                return 0;
            }
            player->header_proxy = proxy;
            effective_uri = std::move(local_url);
        }
    }

    std::wstring local_open_path;
    std::wstring local_url_hint;
    if (km_try_local_file_path_from_uri(effective_uri, local_open_path, local_url_hint)) {
        const int ok = km_load_local_file(player, local_open_path, local_url_hint, play_when_ready);
        if (ok) player->source_loaded.store(true, std::memory_order_release);
        return ok;
    }

    const std::wstring uri = km_utf8_to_wide(effective_uri.c_str());
    if (uri.empty()) return 0;

    player->engine->SetPreload(KM_MF_MEDIA_ENGINE_PRELOAD_AUTOMATIC);
    player->engine->SetAutoPlay(play_when_ready ? TRUE : FALSE);
    BSTR source = SysAllocStringLen(uri.data(), static_cast<UINT>(uri.size()));
    if (!source) return 0;
    if (player->audio_tap) player->audio_tap->reset();
    // SetSource starts loading asynchronously and reports completion through the engine callback.
    const HRESULT hr = player->engine->SetSource(source);
    SysFreeString(source);
    if (SUCCEEDED(hr)) {
        player->source_loaded.store(true, std::memory_order_release);
        return 1;
    }
    return 0;
}

int kmplayer_mf_player_load(kmplayer_mf_player *player, const char *uri_utf8, int play_when_ready) {
    return kmplayer_mf_player_load_with_headers(player, uri_utf8, nullptr, nullptr, 0, play_when_ready);
}

int kmplayer_mf_player_load_raw(
    kmplayer_mf_player *player,
    const char *mime_type_utf8,
    const kmplayer_mf_raw_callbacks *raw,
    int play_when_ready
) {
    if (!player || !player->engine || !raw || !raw->open || !raw->read || !raw->close_reader) return 0;

    km_stop_hls_fallback(player);
    km_reset_playback_tracking(player, play_when_ready);
    player->hls_fallback_attempted = true;
    player->original_uri.clear();
    player->original_headers.clear();
    player->engine->Pause();
    if (player->header_proxy) {
        player->header_proxy->stop();
        delete player->header_proxy;
        player->header_proxy = nullptr;
    }
    if (player->raw_proxy) {
        player->raw_proxy->stop(true);
        delete player->raw_proxy;
        player->raw_proxy = nullptr;
    }

    auto *proxy = new (std::nothrow) KMRawStreamProxy();
    std::string local_url;
    const std::string mime = mime_type_utf8 ? mime_type_utf8 : "";
    if (!proxy || !proxy->start(mime, *raw, local_url)) {
        if (proxy) {
            proxy->release_ownership();
            delete proxy;
        }
        return 0;
    }

    const std::wstring uri = km_utf8_to_wide(local_url.c_str());
    if (uri.empty()) {
        proxy->release_ownership();
        delete proxy;
        return 0;
    }

    player->engine->SetPreload(KM_MF_MEDIA_ENGINE_PRELOAD_AUTOMATIC);
    player->engine->SetAutoPlay(play_when_ready ? TRUE : FALSE);
    BSTR source = SysAllocStringLen(uri.data(), static_cast<UINT>(uri.size()));
    if (!source) {
        proxy->release_ownership();
        delete proxy;
        return 0;
    }
    if (player->audio_tap) player->audio_tap->reset();
    const HRESULT hr = player->engine->SetSource(source);
    SysFreeString(source);
    if (FAILED(hr)) {
        proxy->release_ownership();
        delete proxy;
        return 0;
    }
    player->raw_proxy = proxy;
    player->source_loaded.store(true, std::memory_order_release);
    return 1;
}

int kmplayer_mf_player_play(kmplayer_mf_player *player) {
    if (!player || !player->engine) return 0;
    player->requested_play_when_ready = 1;
    player->ended_emitted = false;
    player->eof_stall_since_ms = 0;
    if (player->hls_fallback_in_progress) return 1;
    return SUCCEEDED(player->engine->Play()) ? 1 : 0;
}

int kmplayer_mf_player_pause(kmplayer_mf_player *player) {
    if (!player || !player->engine) return 0;
    player->requested_play_when_ready = 0;
    player->eof_stall_since_ms = 0;
    if (player->hls_fallback_in_progress) return 1;
    return SUCCEEDED(player->engine->Pause()) ? 1 : 0;
}

int kmplayer_mf_player_stop(kmplayer_mf_player *player) {
    if (!player || !player->engine) return 0;
    player->requested_play_when_ready = 0;
    player->ended_emitted = false;
    player->is_buffering.store(false, std::memory_order_release);
    player->eof_stall_since_ms = 0;
    if (player->hls_fallback_in_progress) {
        km_stop_hls_fallback(player);
        return 1;
    }
    HRESULT hr = player->engine->Pause();
    if (FAILED(hr)) return 0;
    hr = player->engine->SetCurrentTime(0.0);
    return SUCCEEDED(hr) ? 1 : 0;
}

int kmplayer_mf_player_seek_ms(kmplayer_mf_player *player, int64_t position_ms) {
    if (!player || !player->engine) return 0;
    player->ended_emitted = false;
    player->eof_stall_since_ms = 0;
    player->last_eof_time = -1.0;
    if (player->audio_tap) player->audio_tap->reset();
    if (position_ms < 0) position_ms = 0;
    return SUCCEEDED(player->engine->SetCurrentTime(static_cast<double>(position_ms) / 1000.0)) ? 1 : 0;
}

static void km_apply_volume(kmplayer_mf_player *player) {
    if (!player || !player->audio_tap) return;
    const float gain = (player->muted || player->volume <= 1.0) ? 1.0f : static_cast<float>(player->volume);
    player->audio_tap->set_gain(gain);
}

int kmplayer_mf_player_set_volume(kmplayer_mf_player *player, double volume) {
    if (!player || !player->engine || !std::isfinite(volume) || volume < 0.0 || volume > 10.0) return 0;
    player->volume = volume;
    km_apply_volume(player);
    return SUCCEEDED(player->engine->SetVolume(std::min(1.0, volume))) ? 1 : 0;
}

int kmplayer_mf_player_set_muted(kmplayer_mf_player *player, int muted) {
    if (!player || !player->engine) return 0;
    player->muted = muted != 0;
    km_apply_volume(player);
    return SUCCEEDED(player->engine->SetMuted(player->muted ? TRUE : FALSE)) ? 1 : 0;
}

int kmplayer_mf_player_set_speed(kmplayer_mf_player *player, double speed) {
    if (!player || !player->engine || !std::isfinite(speed) || speed <= 0.0) return 0;
    return SUCCEEDED(player->engine->SetPlaybackRate(speed)) ? 1 : 0;
}

int kmplayer_mf_player_set_audio_analysis(kmplayer_mf_player *player, int enabled) {
    if (!player || !player->audio_tap_installed || !player->audio_tap) return 0;
    player->audio_tap->enable(enabled != 0);
    return 1;
}

int kmplayer_mf_player_copy_audio_samples(kmplayer_mf_player *player,
    float *samples, int capacity, int *sample_rate_hz) {
    if (!player || !player->engine || !player->audio_tap) return 0;
    return player->audio_tap->copy(samples, capacity, sample_rate_hz, player->engine->GetCurrentTime());
}

int64_t kmplayer_mf_player_position_ms(kmplayer_mf_player *player) {
    if (!player || !player->engine) return -1;
    const double value = player->engine->GetCurrentTime();
    if (!std::isfinite(value) || value < 0.0) return -1;
    return static_cast<int64_t>(value * 1000.0);
}

int64_t kmplayer_mf_player_duration_ms(kmplayer_mf_player *player) {
    if (!player || !player->engine) return -1;
    const double value = player->engine->GetDuration();
    if (!std::isfinite(value) || value <= 0.0) return -1;
    return static_cast<int64_t>(value * 1000.0);
}

int kmplayer_mf_player_has_hls(kmplayer_mf_player *player) {
    if (!player || !player->engine) return 0;
    const wchar_t *types[] = {
        L"application/vnd.apple.mpegurl",
        L"application/x-mpegURL",
    };
    for (const wchar_t *type : types) {
        BSTR mime = SysAllocString(type);
        if (!mime) continue;
        KM_MF_MEDIA_ENGINE_CANPLAY answer = KM_MF_MEDIA_ENGINE_CANPLAY_NOT_SUPPORTED;
        const HRESULT hr = player->engine->CanPlayType(mime, &answer);
        SysFreeString(mime);
        if (SUCCEEDED(hr) && answer != KM_MF_MEDIA_ENGINE_CANPLAY_NOT_SUPPORTED) return 1;
    }
    return 0;
}

int64_t kmplayer_mf_player_buffered_end_ms(kmplayer_mf_player *player) {
    if (!player || !player->engine) return -1;
    KMIMFMediaTimeRange *range = nullptr;
    if (FAILED(player->engine->GetBuffered(&range)) || !range) return -1;
    const double position = player->engine->GetCurrentTime();
    int64_t end_ms = -1;
    for (DWORD i = 0; i < range->GetLength(); ++i) {
        double start = 0.0, end = 0.0;
        if (SUCCEEDED(range->GetStart(i, &start)) && SUCCEEDED(range->GetEnd(i, &end)) &&
            start <= position + 0.1 && end >= position) {
            end_ms = (int64_t)(end * 1000.0);
            break;
        }
    }
    range->Release();
    return end_ms;
}

int kmplayer_mf_player_is_seekable(kmplayer_mf_player *player) {
    if (!player || !player->engine) return 0;
    KMIMFMediaTimeRange *range = nullptr;
    const HRESULT hr = player->engine->GetSeekable(&range);
    if (FAILED(hr) || !range) return 0;
    const int result = range->GetLength() > 0 ? 1 : 0;
    range->Release();
    return result;
}

int kmplayer_mf_player_is_live(kmplayer_mf_player *player) {
    return kmplayer_mf_player_duration_ms(player) < 0 ? 1 : 0;
}

int kmplayer_mf_player_video_width(kmplayer_mf_player *player) {
    if (!player || !player->engine) return 0;
    DWORD width = 0, height = 0;
    if (FAILED(player->engine->GetNativeVideoSize(&width, &height))) return 0;
    return static_cast<int>(width);
}

int kmplayer_mf_player_video_height(kmplayer_mf_player *player) {
    if (!player || !player->engine) return 0;
    DWORD width = 0, height = 0;
    if (FAILED(player->engine->GetNativeVideoSize(&width, &height))) return 0;
    return static_cast<int>(height);
}

uintptr_t kmplayer_mf_player_engine(kmplayer_mf_player *player) {
    return player && player->engine ? reinterpret_cast<uintptr_t>(player->engine) : 0;
}

int kmplayer_mf_player_copy_video_frame(kmplayer_mf_player *player, void *pixels,
    int width, int height, int stride) {
    if (!player || !player->engine) return 0;
    LONGLONG timestamp = 0;
    if (player->engine->OnVideoStreamTick(&timestamp) != S_OK) return 0;
    return kmplayer_mf_player_render_bgra(player, pixels, width, height, stride, 2);
}

int kmplayer_mf_player_render_bgra(
    kmplayer_mf_player *player,
    void *pixels_void,
    int width,
    int height,
    int stride,
    int scale_mode
) {
    if (!player || !player->engine || !player->d3d_device || !player->d3d_context ||
        !pixels_void || width <= 0 || height <= 0 || stride < width * 4) {
        return 0;
    }

    unsigned char *pixels = static_cast<unsigned char *>(pixels_void);
    for (int y = 0; y < height; ++y) {
        unsigned char *row = pixels + static_cast<size_t>(y) * static_cast<size_t>(stride);
        for (int x = 0; x < width; ++x) {
            row[static_cast<size_t>(x) * 4u + 0u] = 0;
            row[static_cast<size_t>(x) * 4u + 1u] = 0;
            row[static_cast<size_t>(x) * 4u + 2u] = 0;
            row[static_cast<size_t>(x) * 4u + 3u] = 255;
        }
    }

    if (FAILED(km_create_video_textures(player, width, height))) return 0;

    DWORD video_width = 0;
    DWORD video_height = 0;
    if (FAILED(player->engine->GetNativeVideoSize(&video_width, &video_height)) ||
        video_width == 0 || video_height == 0) {
        return 1;
    }

    MFVideoNormalizedRect source = {0.0f, 0.0f, 1.0f, 1.0f};
    RECT destination = {0, 0, width, height};
    const double source_aspect = static_cast<double>(video_width) / static_cast<double>(video_height);
    const double target_aspect = static_cast<double>(width) / static_cast<double>(height);

    if (scale_mode == 0) {
        if (target_aspect > source_aspect) {
            const int fitted_width = static_cast<int>(height * source_aspect + 0.5);
            destination.left = (width - fitted_width) / 2;
            destination.right = destination.left + fitted_width;
        } else {
            const int fitted_height = static_cast<int>(width / source_aspect + 0.5);
            destination.top = (height - fitted_height) / 2;
            destination.bottom = destination.top + fitted_height;
        }
    } else if (scale_mode == 1) {
        if (target_aspect > source_aspect) {
            const double visible = source_aspect / target_aspect;
            source.top = static_cast<float>((1.0 - visible) * 0.5);
            source.bottom = static_cast<float>(1.0 - source.top);
        } else {
            const double visible = target_aspect / source_aspect;
            source.left = static_cast<float>((1.0 - visible) * 0.5);
            source.right = static_cast<float>(1.0 - source.left);
        }
    }

    MFARGB background = {0, 0, 0, 255};
    const HRESULT transfer = player->engine->TransferVideoFrame(
        player->render_texture,
        &source,
        &destination,
        &background
    );
    if (FAILED(transfer)) return 1;

    player->d3d_context->CopyResource(player->staging_texture, player->render_texture);
    D3D11_MAPPED_SUBRESOURCE mapped = {};
    const HRESULT mapped_result = player->d3d_context->Map(
        player->staging_texture,
        0,
        D3D11_MAP_READ,
        0,
        &mapped
    );
    if (FAILED(mapped_result)) return 0;

    const size_t bytes_per_row = static_cast<size_t>(width) * 4u;
    for (int y = 0; y < height; ++y) {
        std::memcpy(
            pixels + static_cast<size_t>(y) * static_cast<size_t>(stride),
            static_cast<const unsigned char *>(mapped.pData) + static_cast<size_t>(y) * mapped.RowPitch,
            bytes_per_row
        );
    }
    player->d3d_context->Unmap(player->staging_texture, 0);
    return 1;
}

static bool km_mf_buffered_reaches_end(KMIMFMediaEngine *engine, double dur) {
    KMIMFMediaTimeRange *range = nullptr;
    if (FAILED(engine->GetBuffered(&range)) || !range) return true;
    const DWORD count = range->GetLength();
    if (count == 0) {
        range->Release();
        return true;
    }
    bool reaches_end = false;
    for (DWORD i = 0; i < count; ++i) {
        double end = 0.0;
        if (SUCCEEDED(range->GetEnd(i, &end)) && end >= dur - 0.25) {
            reaches_end = true;
            break;
        }
    }
    range->Release();
    return reaches_end;
}

static void km_format_mf_error(kmplayer_mf_player *player, LONG error, char *message, size_t message_size) {
    if (!message || message_size == 0) return;
    if (!player->error_detail.empty()) {
        std::snprintf(message, message_size, "%s (%ld)", player->error_detail.c_str(), error);
    } else {
        std::snprintf(message, message_size, "Media Foundation playback error (%ld)", error);
    }
}

static void km_launch_hls_fallback(kmplayer_mf_player *player) {
    player->hls_fallback_attempted = true;
    player->hls_fallback_in_progress = true;
    player->hls_fallback_cancel.store(false);
    player->events.clear();
    if (player->header_proxy) {
        player->header_proxy->stop();
        delete player->header_proxy;
        player->header_proxy = nullptr;
    }
    {
        std::lock_guard<std::mutex> lock(player->hls_fallback_state.mu);
        player->hls_fallback_state.done = false;
        player->hls_fallback_state.ok = false;
        player->hls_fallback_state.local_url.clear();
        player->hls_fallback_state.error_message.clear();
        player->hls_fallback_state.proxy = nullptr;
    }
    const std::string uri = player->original_uri;
    const auto headers = player->original_headers;
    player->hls_fallback_thread = std::thread([player, uri, headers]() {
        auto *proxy = new (std::nothrow) KMHlsProxy();
        std::string local_url;
        std::string err_msg;
        const bool ok = proxy && proxy->start(uri, headers, player->hls_fallback_cancel, local_url, err_msg);
        if (!ok && proxy) {
            proxy->stop();
            delete proxy;
            proxy = nullptr;
        }
        std::lock_guard<std::mutex> lock(player->hls_fallback_state.mu);
        player->hls_fallback_state.ok = ok;
        player->hls_fallback_state.local_url = std::move(local_url);
        player->hls_fallback_state.error_message = std::move(err_msg);
        player->hls_fallback_state.proxy = proxy;
        player->hls_fallback_state.done = true;
    });
}

static int km_poll_hls_fallback(kmplayer_mf_player *player, char *message, size_t message_size) {
    bool done = false;
    bool ok = false;
    std::string local_url;
    std::string err_msg;
    KMHlsProxy *proxy = nullptr;
    {
        std::lock_guard<std::mutex> lock(player->hls_fallback_state.mu);
        done = player->hls_fallback_state.done;
        if (done) {
            ok = player->hls_fallback_state.ok;
            local_url = std::move(player->hls_fallback_state.local_url);
            err_msg = std::move(player->hls_fallback_state.error_message);
            proxy = player->hls_fallback_state.proxy;
            player->hls_fallback_state.proxy = nullptr;
        }
    }
    if (!done) return KMPLAYER_MF_EVENT_NONE;

    if (player->hls_fallback_thread.joinable()) player->hls_fallback_thread.join();
    player->hls_fallback_in_progress = false;

    if (ok && proxy && player->engine) {
        const std::wstring wide_url = km_utf8_to_wide(local_url.c_str());
        BSTR source = wide_url.empty() ? nullptr
            : SysAllocStringLen(wide_url.data(), static_cast<UINT>(wide_url.size()));
        if (source) {
            player->hls_proxy = proxy;
            km_reset_playback_tracking(player, player->requested_play_when_ready);
            player->engine->SetPreload(KM_MF_MEDIA_ENGINE_PRELOAD_AUTOMATIC);
            player->engine->SetAutoPlay(player->requested_play_when_ready ? TRUE : FALSE);
            if (player->audio_tap) player->audio_tap->reset();
            const HRESULT hr = player->engine->SetSource(source);
            SysFreeString(source);
            if (SUCCEEDED(hr)) {
                player->source_loaded.store(true, std::memory_order_release);
                return KMPLAYER_MF_EVENT_NONE;
            }
            InterlockedExchange(&player->last_error, static_cast<LONG>(hr));
        } else {
            proxy->stop();
            delete proxy;
        }
    } else if (proxy) {
        proxy->stop();
        delete proxy;
    }

    player->is_buffering.store(false, std::memory_order_release);
    player->error_detail = std::move(err_msg);
    const LONG error = InterlockedCompareExchange(&player->last_error, 0, 0);
    km_format_mf_error(player, error, message, message_size);
    return KMPLAYER_MF_EVENT_ERROR;
}

static int km_reconcile_mf_state(kmplayer_mf_player *player) {
    if (!player->source_loaded.load(std::memory_order_acquire) || !player->engine) {
        return KMPLAYER_MF_EVENT_NONE;
    }
    KMIMFMediaEngine *engine = player->engine;
    if (!player->ended_emitted && engine->IsEnded()) {
        player->ended_emitted = true;
        player->is_buffering.store(false, std::memory_order_release);
        player->eof_stall_since_ms = 0;
        return KMPLAYER_MF_EVENT_ENDED;
    }

    const bool paused = engine->IsPaused() != FALSE;
    const bool seeking = engine->IsSeeking() != FALSE;
    if (!player->ended_emitted && player->ready_emitted && !paused && !seeking) {
        const double dur = engine->GetDuration();
        const double pos = engine->GetCurrentTime();
        if (std::isfinite(dur) && dur > 0.5 && std::isfinite(pos) && pos >= dur - 0.05 &&
            km_mf_buffered_reaches_end(engine, dur)) {
            const ULONGLONG now = GetTickCount64();
            if (player->eof_stall_since_ms == 0 || std::fabs(pos - player->last_eof_time) > 0.005) {
                player->last_eof_time = pos;
                player->eof_stall_since_ms = now;
            } else if (now - player->eof_stall_since_ms >= 1500ULL) {
                player->ended_emitted = true;
                player->is_buffering.store(false, std::memory_order_release);
                player->eof_stall_since_ms = 0;
                engine->Pause();
                return KMPLAYER_MF_EVENT_ENDED;
            }
        } else {
            player->eof_stall_since_ms = 0;
        }
    } else {
        player->eof_stall_since_ms = 0;
    }

    const USHORT rs = engine->GetReadyState();
    if (!player->ready_emitted && !player->ended_emitted) {
        const bool paused_metadata_ready = rs >= 1 &&
            player->metadata_seen.load(std::memory_order_acquire) &&
            paused && !seeking &&
            (GetTickCount64() - player->load_tick_ms >= 1500ULL);
        if (rs >= 2 || paused_metadata_ready) {
            player->ready_emitted = true;
            player->is_buffering.store(false, std::memory_order_release);
            return KMPLAYER_MF_EVENT_READY;
        }
    }
    if (player->ready_emitted && player->is_buffering.load(std::memory_order_acquire) &&
        !seeking && (rs >= 3 || (paused && rs >= 2))) {
        player->is_buffering.store(false, std::memory_order_release);
        return KMPLAYER_MF_EVENT_BUFFERING_ENDED;
    }
    return KMPLAYER_MF_EVENT_NONE;
}

int kmplayer_mf_player_poll_event(
    kmplayer_mf_player *player,
    char *message,
    size_t message_size
) {
    if (!player) return KMPLAYER_MF_EVENT_NONE;
    if (player->hls_fallback_in_progress) {
        return km_poll_hls_fallback(player, message, message_size);
    }

    constexpr LONG kMfEUnsupportedBytestreamType = static_cast<LONG>(0xC00D36C4UL);
    for (;;) {
        const int event = player->events.pop();
        if (event == KMPLAYER_MF_EVENT_NONE) break;

        if (event == KMPLAYER_MF_EVENT_ERROR) {
            const LONG error = InterlockedCompareExchange(&player->last_error, 0, 0);
            if (error == kMfEUnsupportedBytestreamType &&
                !player->ready_emitted &&
                !player->hls_fallback_attempted &&
                km_is_hls_candidate_url(player->original_uri)) {
                km_launch_hls_fallback(player);
                return KMPLAYER_MF_EVENT_NONE;
            }
            player->is_buffering.store(false, std::memory_order_release);
            player->eof_stall_since_ms = 0;
            km_format_mf_error(player, error, message, message_size);
            return KMPLAYER_MF_EVENT_ERROR;
        }
        if (event == KMPLAYER_MF_EVENT_ENDED) {
            if (player->ended_emitted) continue;
            player->ended_emitted = true;
            player->is_buffering.store(false, std::memory_order_release);
            player->eof_stall_since_ms = 0;
            return KMPLAYER_MF_EVENT_ENDED;
        }
        if (event == KMPLAYER_MF_EVENT_READY) {
            if (player->ended_emitted || (player->engine && player->engine->IsEnded())) {
                if (!player->ended_emitted) {
                    player->ended_emitted = true;
                    player->is_buffering.store(false, std::memory_order_release);
                    return KMPLAYER_MF_EVENT_ENDED;
                }
                continue;
            }
            player->ready_emitted = true;
            player->is_buffering.store(false, std::memory_order_release);
            return KMPLAYER_MF_EVENT_READY;
        }
        if (event == KMPLAYER_MF_EVENT_BUFFERING_STARTED) {
            if (player->ended_emitted) continue;
            player->is_buffering.store(true, std::memory_order_release);
            return KMPLAYER_MF_EVENT_BUFFERING_STARTED;
        }
        if (event == KMPLAYER_MF_EVENT_BUFFERING_ENDED) {
            if (!player->is_buffering.load(std::memory_order_acquire)) continue;
            player->is_buffering.store(false, std::memory_order_release);
            return KMPLAYER_MF_EVENT_BUFFERING_ENDED;
        }
    }

    return km_reconcile_mf_state(player);
}
