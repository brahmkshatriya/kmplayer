/*
 * Zero-copy virtual IMFByteStream for FLAC files with oversized metadata/padding.
 *
 * Windows Media Foundation's built-in FLAC byte-stream handler rejects files whose
 * pre-audio metadata exceeds ~4 MiB (e.g. bloated PADDING or PICTURE blocks) with
 * MF_E_UNSUPPORTED_BYTESTREAM_TYPE (0xC00D36C4). Because FLAC SEEKTABLE offsets
 * are relative to the first audio frame (RFC 9639), exposing a compact metadata
 * prefix followed directly by the original audio frames keeps seeking, frame CRCs,
 * and PCM output bit-for-bit identical without copying or re-encoding the file.
 *
 * Included by kmplayer_mf_bridge.cpp after Media Foundation headers.
 */

static const GUID KM_IID_IMFByteStream =
    {0xad4c1b00, 0x4bf7, 0x422f, {0x91, 0x75, 0x75, 0x66, 0x93, 0xd9, 0x13, 0x0d}};
static const GUID KM_IID_IMFAttributes =
    {0x2cd2d921, 0xc447, 0x44a7, {0xa1, 0x3c, 0x4a, 0xda, 0xbf, 0xc2, 0x47, 0xe3}};
static const GUID KM_MF_BYTESTREAM_ORIGIN_NAME =
    {0xfc358288, 0x3cb6, 0x460c, {0xa4, 0x24, 0xb6, 0x68, 0x12, 0x60, 0x37, 0x5a}};
static const GUID KM_MF_BYTESTREAM_CONTENT_TYPE =
    {0xfc358289, 0x3cb6, 0x460c, {0xa4, 0x24, 0xb6, 0x68, 0x12, 0x60, 0x37, 0x5a}};

struct KMFlacMetadataBlock {
    uint8_t type = 0;
    QWORD payload_offset = 0;
    uint32_t payload_length = 0;
};

static bool km_mf_read_exact(IMFByteStream *stream, uint8_t *dst, ULONG length) {
    ULONG done = 0;
    while (done < length) {
        ULONG chunk = 0;
        if (FAILED(stream->Read(dst + done, length - done, &chunk)) || chunk == 0) {
            return false;
        }
        done += chunk;
    }
    return true;
}

static bool km_ends_with_flac_hint(const std::wstring &url_hint) {
    if (url_hint.size() < 5) return false;
    const std::wstring tail = url_hint.substr(url_hint.size() - 5);
    return (tail[0] == L'.') &&
        (tail[1] == L'f' || tail[1] == L'F') &&
        (tail[2] == L'l' || tail[2] == L'L') &&
        (tail[3] == L'a' || tail[3] == L'A') &&
        (tail[4] == L'c' || tail[4] == L'C');
}

class KMFlacReadResult final : public IUnknown {
public:
    explicit KMFlacReadResult(ULONG bytes_read) : bytes_read_(bytes_read) {}

    ULONG bytes_read() const { return bytes_read_; }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void **out) override {
        if (!out) return E_POINTER;
        if (IsEqualIID(iid, IID_IUnknown)) {
            *out = static_cast<IUnknown *>(this);
            AddRef();
            return S_OK;
        }
        *out = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override {
        return static_cast<ULONG>(InterlockedIncrement(&refs_));
    }
    ULONG STDMETHODCALLTYPE Release() override {
        const LONG remaining = InterlockedDecrement(&refs_);
        if (remaining == 0) delete this;
        return static_cast<ULONG>(remaining);
    }

private:
    volatile LONG refs_ = 1;
    ULONG bytes_read_ = 0;
};

class KMFlacStrippedByteStream final : public IMFByteStream, public IMFAttributes {
public:
    KMFlacStrippedByteStream(
        IMFByteStream *inner,
        IMFAttributes *attrs,
        std::vector<uint8_t> header_prefix,
        QWORD first_frame_offset,
        QWORD inner_length
    ) : inner_(inner),
        attrs_(attrs),
        header_prefix_(std::move(header_prefix)),
        first_frame_offset_(first_frame_offset),
        inner_length_(inner_length),
        virtual_length_(header_prefix_.size() + (inner_length - first_frame_offset)) {
        inner_->AddRef();
        if (attrs_) attrs_->AddRef();
        InitializeCriticalSection(&lock_);
    }

    ~KMFlacStrippedByteStream() {
        if (attrs_) attrs_->Release();
        if (inner_) inner_->Release();
        DeleteCriticalSection(&lock_);
    }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void **out) override {
        if (!out) return E_POINTER;
        if (IsEqualIID(iid, IID_IUnknown) || IsEqualIID(iid, KM_IID_IMFByteStream)) {
            *out = static_cast<IMFByteStream *>(this);
            AddRef();
            return S_OK;
        }
        if (attrs_ && IsEqualIID(iid, KM_IID_IMFAttributes)) {
            *out = static_cast<IMFAttributes *>(this);
            AddRef();
            return S_OK;
        }
        *out = nullptr;
        return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override {
        return static_cast<ULONG>(InterlockedIncrement(&refs_));
    }
    ULONG STDMETHODCALLTYPE Release() override {
        const LONG remaining = InterlockedDecrement(&refs_);
        if (remaining == 0) delete this;
        return static_cast<ULONG>(remaining);
    }

    HRESULT STDMETHODCALLTYPE GetCapabilities(DWORD *caps) override {
        if (!caps) return E_POINTER;
        *caps = MFBYTESTREAM_IS_READABLE | MFBYTESTREAM_IS_SEEKABLE | MFBYTESTREAM_DOES_NOT_USE_NETWORK;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetLength(QWORD *length) override {
        if (!length) return E_POINTER;
        *length = virtual_length_;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetLength(QWORD) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE GetCurrentPosition(QWORD *position) override {
        if (!position) return E_POINTER;
        EnterCriticalSection(&lock_);
        *position = pos_;
        LeaveCriticalSection(&lock_);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetCurrentPosition(QWORD position) override {
        EnterCriticalSection(&lock_);
        pos_ = position > virtual_length_ ? virtual_length_ : position;
        LeaveCriticalSection(&lock_);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE IsEndOfStream(WINBOOL *eof) override {
        if (!eof) return E_POINTER;
        EnterCriticalSection(&lock_);
        *eof = pos_ >= virtual_length_ ? TRUE : FALSE;
        LeaveCriticalSection(&lock_);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Read(BYTE *pb, ULONG cb, ULONG *pcbRead) override {
        if (!pb || !pcbRead) return E_POINTER;
        EnterCriticalSection(&lock_);
        const HRESULT hr = read_locked(pb, cb, pcbRead);
        LeaveCriticalSection(&lock_);
        return hr;
    }
    HRESULT STDMETHODCALLTYPE BeginRead(
        BYTE *pb,
        ULONG cb,
        IMFAsyncCallback *pCallback,
        IUnknown *punkState
    ) override {
        if (!pb || !pCallback) return E_POINTER;
        ULONG bytes_read = 0;
        EnterCriticalSection(&lock_);
        const HRESULT read_hr = read_locked(pb, cb, &bytes_read);
        LeaveCriticalSection(&lock_);

        auto *state = new (std::nothrow) KMFlacReadResult(bytes_read);
        if (!state) return E_OUTOFMEMORY;
        IMFAsyncResult *result = nullptr;
        const HRESULT hr = MFCreateAsyncResult(state, pCallback, punkState, &result);
        state->Release();
        if (FAILED(hr) || !result) return FAILED(hr) ? hr : E_FAIL;
        result->SetStatus(read_hr);
        const HRESULT invoke_hr = MFInvokeCallback(result);
        result->Release();
        return invoke_hr;
    }
    HRESULT STDMETHODCALLTYPE EndRead(IMFAsyncResult *pResult, ULONG *pcbRead) override {
        if (!pResult || !pcbRead) return E_POINTER;
        *pcbRead = 0;
        IUnknown *obj = nullptr;
        if (SUCCEEDED(pResult->GetObject(&obj)) && obj) {
            *pcbRead = static_cast<KMFlacReadResult *>(obj)->bytes_read();
            obj->Release();
        }
        return pResult->GetStatus();
    }
    HRESULT STDMETHODCALLTYPE Write(const BYTE *, ULONG, ULONG *) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE BeginWrite(const BYTE *, ULONG, IMFAsyncCallback *, IUnknown *) override {
        return E_NOTIMPL;
    }
    HRESULT STDMETHODCALLTYPE EndWrite(IMFAsyncResult *, ULONG *) override { return E_NOTIMPL; }
    HRESULT STDMETHODCALLTYPE Seek(
        MFBYTESTREAM_SEEK_ORIGIN origin,
        LONGLONG offset,
        DWORD,
        QWORD *current_pos
    ) override {
        EnterCriticalSection(&lock_);
        const LONGLONG base = (origin == msoCurrent) ? static_cast<LONGLONG>(pos_) : 0LL;
        const LONGLONG target = base + offset;
        if (target < 0) {
            LeaveCriticalSection(&lock_);
            return E_INVALIDARG;
        }
        pos_ = static_cast<QWORD>(target) > virtual_length_
            ? virtual_length_
            : static_cast<QWORD>(target);
        if (current_pos) *current_pos = pos_;
        LeaveCriticalSection(&lock_);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Flush() override { return S_OK; }
    HRESULT STDMETHODCALLTYPE Close() override {
        EnterCriticalSection(&lock_);
        const HRESULT hr = inner_ ? inner_->Close() : S_OK;
        LeaveCriticalSection(&lock_);
        return hr;
    }

    // IMFAttributes delegation
    HRESULT STDMETHODCALLTYPE GetItem(REFGUID k, PROPVARIANT *v) override { return attrs_->GetItem(k, v); }
    HRESULT STDMETHODCALLTYPE GetItemType(REFGUID k, MF_ATTRIBUTE_TYPE *t) override { return attrs_->GetItemType(k, t); }
    HRESULT STDMETHODCALLTYPE CompareItem(REFGUID k, REFPROPVARIANT v, WINBOOL *r) override { return attrs_->CompareItem(k, v, r); }
    HRESULT STDMETHODCALLTYPE Compare(IMFAttributes *o, MF_ATTRIBUTES_MATCH_TYPE t, WINBOOL *r) override { return attrs_->Compare(o, t, r); }
    HRESULT STDMETHODCALLTYPE GetUINT32(REFGUID k, UINT32 *v) override { return attrs_->GetUINT32(k, v); }
    HRESULT STDMETHODCALLTYPE GetUINT64(REFGUID k, UINT64 *v) override { return attrs_->GetUINT64(k, v); }
    HRESULT STDMETHODCALLTYPE GetDouble(REFGUID k, double *v) override { return attrs_->GetDouble(k, v); }
    HRESULT STDMETHODCALLTYPE GetGUID(REFGUID k, GUID *v) override { return attrs_->GetGUID(k, v); }
    HRESULT STDMETHODCALLTYPE GetStringLength(REFGUID k, UINT32 *v) override { return attrs_->GetStringLength(k, v); }
    HRESULT STDMETHODCALLTYPE GetString(REFGUID k, LPWSTR b, UINT32 s, UINT32 *l) override { return attrs_->GetString(k, b, s, l); }
    HRESULT STDMETHODCALLTYPE GetAllocatedString(REFGUID k, LPWSTR *b, UINT32 *l) override { return attrs_->GetAllocatedString(k, b, l); }
    HRESULT STDMETHODCALLTYPE GetBlobSize(REFGUID k, UINT32 *s) override { return attrs_->GetBlobSize(k, s); }
    HRESULT STDMETHODCALLTYPE GetBlob(REFGUID k, UINT8 *b, UINT32 s, UINT32 *l) override { return attrs_->GetBlob(k, b, s, l); }
    HRESULT STDMETHODCALLTYPE GetAllocatedBlob(REFGUID k, UINT8 **b, UINT32 *s) override { return attrs_->GetAllocatedBlob(k, b, s); }
    HRESULT STDMETHODCALLTYPE GetUnknown(REFGUID k, REFIID i, LPVOID *v) override { return attrs_->GetUnknown(k, i, v); }
    HRESULT STDMETHODCALLTYPE SetItem(REFGUID k, REFPROPVARIANT v) override { return attrs_->SetItem(k, v); }
    HRESULT STDMETHODCALLTYPE DeleteItem(REFGUID k) override { return attrs_->DeleteItem(k); }
    HRESULT STDMETHODCALLTYPE DeleteAllItems() override { return attrs_->DeleteAllItems(); }
    HRESULT STDMETHODCALLTYPE SetUINT32(REFGUID k, UINT32 v) override { return attrs_->SetUINT32(k, v); }
    HRESULT STDMETHODCALLTYPE SetUINT64(REFGUID k, UINT64 v) override { return attrs_->SetUINT64(k, v); }
    HRESULT STDMETHODCALLTYPE SetDouble(REFGUID k, double v) override { return attrs_->SetDouble(k, v); }
    HRESULT STDMETHODCALLTYPE SetGUID(REFGUID k, REFGUID v) override { return attrs_->SetGUID(k, v); }
    HRESULT STDMETHODCALLTYPE SetString(REFGUID k, LPCWSTR v) override { return attrs_->SetString(k, v); }
    HRESULT STDMETHODCALLTYPE SetBlob(REFGUID k, const UINT8 *b, UINT32 s) override { return attrs_->SetBlob(k, b, s); }
    HRESULT STDMETHODCALLTYPE SetUnknown(REFGUID k, IUnknown *v) override { return attrs_->SetUnknown(k, v); }
    HRESULT STDMETHODCALLTYPE LockStore() override { return attrs_->LockStore(); }
    HRESULT STDMETHODCALLTYPE UnlockStore() override { return attrs_->UnlockStore(); }
    HRESULT STDMETHODCALLTYPE GetCount(UINT32 *c) override { return attrs_->GetCount(c); }
    HRESULT STDMETHODCALLTYPE GetItemByIndex(UINT32 i, GUID *k, PROPVARIANT *v) override { return attrs_->GetItemByIndex(i, k, v); }
    HRESULT STDMETHODCALLTYPE CopyAllItems(IMFAttributes *d) override { return attrs_->CopyAllItems(d); }

private:
    HRESULT read_locked(BYTE *pb, ULONG cb, ULONG *pcbRead) {
        *pcbRead = 0;
        if (cb == 0 || pos_ >= virtual_length_) return S_OK;

        ULONG total = 0;
        const QWORD prefix_len = header_prefix_.size();
        if (pos_ < prefix_len) {
            const ULONG avail = static_cast<ULONG>(std::min<QWORD>(cb, prefix_len - pos_));
            std::memcpy(pb, header_prefix_.data() + pos_, avail);
            pos_ += avail;
            total += avail;
        }
        if (total < cb && pos_ < virtual_length_) {
            const QWORD phys_offset = first_frame_offset_ + (pos_ - prefix_len);
            const ULONG want = static_cast<ULONG>(std::min<QWORD>(cb - total, virtual_length_ - pos_));
            HRESULT hr = inner_->SetCurrentPosition(phys_offset);
            if (FAILED(hr)) {
                *pcbRead = total;
                return total > 0 ? S_OK : hr;
            }
            ULONG got = 0;
            hr = inner_->Read(pb + total, want, &got);
            if (FAILED(hr)) {
                *pcbRead = total;
                return total > 0 ? S_OK : hr;
            }
            pos_ += got;
            total += got;
        }
        *pcbRead = total;
        return S_OK;
    }

    volatile LONG refs_ = 1;
    IMFByteStream *inner_ = nullptr;
    IMFAttributes *attrs_ = nullptr;
    std::vector<uint8_t> header_prefix_;
    QWORD first_frame_offset_ = 0;
    QWORD inner_length_ = 0;
    QWORD virtual_length_ = 0;
    QWORD pos_ = 0;
    CRITICAL_SECTION lock_;
};

static bool km_build_compact_flac_prefix(
    IMFByteStream *stream,
    const std::vector<KMFlacMetadataBlock> &blocks,
    std::vector<uint8_t> &out_prefix
) {
    constexpr size_t kMaxCompactHeaderBytes = 256u * 1024u;
    out_prefix.clear();
    out_prefix.insert(out_prefix.end(), {'f', 'L', 'a', 'C'});

    size_t last_header_offset = 0;
    bool has_streaminfo = false;
    for (const auto &block : blocks) {
        // Keep STREAMINFO (0), SEEKTABLE (3), and small VORBIS_COMMENT (4); skip PADDING (1),
        // APPLICATION (2), and PICTURE (6) which trigger Windows mfflac's ~4 MiB header limit.
        const bool keep = (block.type == 0) ||
            ((block.type == 3 || block.type == 4) &&
                out_prefix.size() + 4u + block.payload_length <= kMaxCompactHeaderBytes);
        if (!keep) continue;
        if (block.type == 0) {
            if (block.payload_length != 34u) return false;
            has_streaminfo = true;
        }
        if (FAILED(stream->SetCurrentPosition(block.payload_offset))) return false;
        last_header_offset = out_prefix.size();
        out_prefix.push_back(static_cast<uint8_t>(block.type & 0x7Fu));
        out_prefix.push_back(static_cast<uint8_t>((block.payload_length >> 16) & 0xFFu));
        out_prefix.push_back(static_cast<uint8_t>((block.payload_length >> 8) & 0xFFu));
        out_prefix.push_back(static_cast<uint8_t>(block.payload_length & 0xFFu));
        const size_t body_pos = out_prefix.size();
        out_prefix.resize(body_pos + block.payload_length);
        if (block.payload_length > 0 &&
            !km_mf_read_exact(stream, out_prefix.data() + body_pos, block.payload_length)) {
            return false;
        }
    }
    if (!has_streaminfo || last_header_offset < 4u) return false;
    out_prefix[last_header_offset] |= 0x80u;
    return true;
}

static IMFByteStream *km_maybe_wrap_oversized_flac_stream(
    IMFByteStream *raw_stream,
    const std::wstring &url_hint
) {
    if (!raw_stream || !km_ends_with_flac_hint(url_hint)) return raw_stream;

    QWORD file_len = 0;
    if (FAILED(raw_stream->GetLength(&file_len)) || file_len < 44u) return raw_stream;

    uint8_t magic[4]{};
    QWORD flac_start = 0;
    if (FAILED(raw_stream->SetCurrentPosition(0)) || !km_mf_read_exact(raw_stream, magic, 4)) {
        raw_stream->SetCurrentPosition(0);
        return raw_stream;
    }
    if (magic[0] == 'I' && magic[1] == 'D' && magic[2] == '3' && file_len > 14u) {
        uint8_t id3_rest[6]{};
        if (!km_mf_read_exact(raw_stream, id3_rest, 6)) {
            raw_stream->SetCurrentPosition(0);
            return raw_stream;
        }
        const uint32_t tag_size = (static_cast<uint32_t>(id3_rest[2] & 0x7Fu) << 21) |
            (static_cast<uint32_t>(id3_rest[3] & 0x7Fu) << 14) |
            (static_cast<uint32_t>(id3_rest[4] & 0x7Fu) << 7) |
            static_cast<uint32_t>(id3_rest[5] & 0x7Fu);
        const uint32_t footer = (id3_rest[1] & 0x10u) ? 10u : 0u;
        flac_start = 10u + static_cast<QWORD>(tag_size) + footer;
        if (flac_start + 44u > file_len ||
            FAILED(raw_stream->SetCurrentPosition(flac_start)) ||
            !km_mf_read_exact(raw_stream, magic, 4)) {
            raw_stream->SetCurrentPosition(0);
            return raw_stream;
        }
    }
    if (std::memcmp(magic, "fLaC", 4) != 0) {
        raw_stream->SetCurrentPosition(0);
        return raw_stream;
    }

    std::vector<KMFlacMetadataBlock> blocks;
    QWORD pos = flac_start + 4u;
    bool found_last = false;
    for (int i = 0; i < 1024 && pos + 4 <= file_len; ++i) {
        uint8_t hdr[4]{};
        if (FAILED(raw_stream->SetCurrentPosition(pos)) || !km_mf_read_exact(raw_stream, hdr, 4)) break;
        const bool is_last = (hdr[0] & 0x80u) != 0;
        const uint8_t type = hdr[0] & 0x7Fu;
        const uint32_t len = (static_cast<uint32_t>(hdr[1]) << 16) |
            (static_cast<uint32_t>(hdr[2]) << 8) |
            static_cast<uint32_t>(hdr[3]);
        if (type == 127u || pos + 4u + len > file_len) break;
        blocks.push_back(KMFlacMetadataBlock{type, pos + 4u, len});
        pos += 4u + len;
        if (is_last) {
            found_last = true;
            break;
        }
    }

    // Only wrap when pre-audio metadata exceeds 1 MiB (well below Windows mfflac's ~4 MiB cap).
    constexpr QWORD kFlacHeaderWrapThreshold = 1024u * 1024u;
    if (!found_last || pos <= kFlacHeaderWrapThreshold || pos + 2u > file_len) {
        raw_stream->SetCurrentPosition(0);
        return raw_stream;
    }

    uint8_t sync[2]{};
    if (FAILED(raw_stream->SetCurrentPosition(pos)) || !km_mf_read_exact(raw_stream, sync, 2) ||
        sync[0] != 0xFFu || (sync[1] & 0xFEu) != 0xF8u) {
        raw_stream->SetCurrentPosition(0);
        return raw_stream;
    }

    std::vector<uint8_t> compact_prefix;
    if (!km_build_compact_flac_prefix(raw_stream, blocks, compact_prefix)) {
        raw_stream->SetCurrentPosition(0);
        return raw_stream;
    }

    IMFAttributes *attrs = nullptr;
    if (SUCCEEDED(MFCreateAttributes(&attrs, 2)) && attrs) {
        attrs->SetString(KM_MF_BYTESTREAM_CONTENT_TYPE, L"audio/flac");
        attrs->SetString(KM_MF_BYTESTREAM_ORIGIN_NAME, url_hint.c_str());
    }
    auto *wrapped = new (std::nothrow) KMFlacStrippedByteStream(
        raw_stream, attrs, std::move(compact_prefix), pos, file_len
    );
    if (attrs) attrs->Release();
    if (!wrapped) {
        raw_stream->SetCurrentPosition(0);
        return raw_stream;
    }
    raw_stream->Release();
    return wrapped;
}
