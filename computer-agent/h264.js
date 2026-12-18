/**
 * Annex-B H.264 字节流切分工具。
 *
 * ffmpeg 输出的是连续 Annex-B 码流，这里把它切成一个个 access unit（一帧一个），
 * 每个 AU 作为一条 WebSocket 二进制消息发给控制端。
 *
 * 编码器统一加了 AUD（NAL type 9）作为帧分隔符：
 *   - x264 的 zerolatency 会启用多 slice，一帧由多个 slice NAL 组成，不能按 slice 切
 *   - 按 AUD 切分对多 slice 和单 slice 都可靠
 * 万一没有 AUD，则退化为“遇到下一个 VCL NAL 时切分”。
 */

const NAL_AUD = 9;
const NAL_SPS = 7;
const NAL_PPS = 8;

function isVcl(type) {
    return type === 1 || type === 2 || type === 3 || type === 4 || type === 5;
}

function createAnnexBSplitter(onAccessUnit) {
    let buf = Buffer.alloc(0);
    let parts = [];
    let partsSize = 0;
    let hasVcl = false;
    let hasKey = false;
    let hasAud = false;

    function emit() {
        if (!parts.length) return;
        const au = Buffer.concat(parts, partsSize);
        const isKey = hasKey;
        parts = [];
        partsSize = 0;
        hasVcl = false;
        hasKey = false;
        hasAud = false;
        onAccessUnit(au, { isKey });
    }

    function handleNal(payload, withStartCode) {
        const type = payload[0] & 0x1f;

        if (type === NAL_AUD) {
            // AUD 是新一帧的开头
            if (parts.length) emit();
            parts.push(withStartCode);
            partsSize += withStartCode.length;
            hasAud = true;
            return;
        }

        const vcl = isVcl(type);
        // 兜底：没有 AUD 时，遇到新的一帧的 VCL NAL 就切分
        if (vcl && hasVcl && !hasAud) emit();

        parts.push(withStartCode);
        partsSize += withStartCode.length;
        if (vcl) {
            hasVcl = true;
            if (type === 5) hasKey = true;
        }
    }

    /** 在 buf 中查找起始码，返回 { index, len }，找不到返回 null */
    function findStartCode(from) {
        for (let i = from; i < buf.length - 2; i++) {
            if (buf[i] === 0 && buf[i + 1] === 0) {
                if (buf[i + 2] === 1) return { index: i, len: 3 };
                if (buf[i + 2] === 0 && i + 3 < buf.length && buf[i + 3] === 1) {
                    return { index: i, len: 4 };
                }
            }
        }
        return null;
    }

    function parse() {
        for (;;) {
            const first = findStartCode(0);
            if (!first) {
                // 保留末尾 3 字节，可能是一个被拆开的起始码
                if (buf.length > 3) buf = buf.subarray(buf.length - 3);
                return;
            }
            if (first.index > 0) buf = buf.subarray(first.index);
            const len = first.len;
            const next = findStartCode(len);
            if (!next) {
                // 当前 NAL 还没结束，等后续数据
                return;
            }
            const payload = buf.subarray(len, next.index);
            const withStartCode = Buffer.from(buf.subarray(0, next.index));
            buf = buf.subarray(next.index);
            if (payload.length) handleNal(payload, withStartCode);
        }
    }

    return {
        /** 喂入任意大小的字节块 */
        push(chunk) {
            if (!chunk || !chunk.length) return;
            buf = buf.length ? Buffer.concat([buf, chunk]) : Buffer.from(chunk);
            parse();
        },
        /** 流结束时把剩余一帧发出去 */
        flush() {
            if (hasVcl) emit();
            buf = Buffer.alloc(0);
        },
        reset() {
            buf = Buffer.alloc(0);
            parts = [];
            partsSize = 0;
            hasVcl = false;
            hasKey = false;
            hasAud = false;
        }
    };
}

/**
 * 解析 ffmpeg `-f flv pipe:1` 的输出（需要 `-flvflags no_duration_filesize -flush_packets 1`）。
 * 每个 FLV video tag 就是一帧，编码完立刻能拿到，不用等下一帧开头，
 * 比按 AUD 切 Annex-B 码流少一帧延迟；输出仍是 Annex-B 的 access unit，客户端无需改。
 */
function createH264FlvParser(onAccessUnit) {
    const FLV_HEADER_SIZE = 13; // 9 字节头 + 4 字节 PreviousTagSize0
    let buf = Buffer.alloc(0);
    let headerParsed = false;
    let spsPpsPrefix = null;    // 关键帧前要拼上的 SPS/PPS（Annex-B）

    function parseAvcConfig(extra) {
        if (!extra || extra.length < 8) return null;
        const parts = [];
        const numSps = extra[5] & 0x1f;
        let p = 6;
        for (let i = 0; i < numSps && p + 2 <= extra.length; i++) {
            const len = extra.readUInt16BE(p);
            p += 2;
            if (len <= 0 || p + len > extra.length) break;
            parts.push(Buffer.from([0, 0, 0, 1]), extra.subarray(p, p + len));
            p += len;
        }
        if (p >= extra.length) return parts.length ? Buffer.concat(parts) : null;
        const numPps = extra[p];
        p += 1;
        for (let i = 0; i < numPps && p + 2 <= extra.length; i++) {
            const len = extra.readUInt16BE(p);
            p += 2;
            if (len <= 0 || p + len > extra.length) break;
            parts.push(Buffer.from([0, 0, 0, 1]), extra.subarray(p, p + len));
            p += len;
        }
        return parts.length ? Buffer.concat(parts) : null;
    }

    function handleTag(type, payload) {
        if (type !== 9 || payload.length < 5) return;
        const frameType = payload[0] >> 4;
        const avcType = payload[1];
        if (avcType === 0) {
            // AVC sequence header：SPS/PPS
            const prefix = parseAvcConfig(payload.subarray(5));
            if (prefix) spsPpsPrefix = prefix;
            return;
        }
        if (avcType !== 1) return;
        const isKey = frameType === 1;
        // payload[2..4] 为 composition time；payload[5..] 是 4 字节长度前缀的 NAL 列表
        const nals = [];
        let p = 5;
        while (p + 4 <= payload.length) {
            const n = payload.readUInt32BE(p);
            p += 4;
            if (n <= 0 || p + n > payload.length) break;
            nals.push(payload.subarray(p, p + n));
            p += n;
        }
        if (!nals.length) return;
        const parts = [];
        if (isKey && spsPpsPrefix) parts.push(spsPpsPrefix);
        for (const nal of nals) {
            parts.push(Buffer.from([0, 0, 0, 1]), nal);
        }
        onAccessUnit(Buffer.concat(parts), { isKey });
    }

    return {
        push(chunk) {
            if (!chunk || !chunk.length) return;
            buf = buf.length ? Buffer.concat([buf, chunk]) : Buffer.from(chunk);
            if (!headerParsed) {
                if (buf.length < FLV_HEADER_SIZE) return;
                if (buf[0] !== 0x46 || buf[1] !== 0x4c || buf[2] !== 0x56) {
                    buf = buf.subarray(1); // 不是 FLV 头，丢 1 字节重试
                    return;
                }
                buf = buf.subarray(FLV_HEADER_SIZE);
                headerParsed = true;
            }
            for (;;) {
                if (buf.length < 11) return;
                const type = buf[0];
                const size = (buf[1] << 16) | (buf[2] << 8) | buf[3];
                const need = 11 + size + 4;
                if (buf.length < need) return;
                const payload = buf.subarray(11, 11 + size);
                buf = buf.subarray(need);
                handleTag(type, payload);
            }
        },
        reset() {
            buf = Buffer.alloc(0);
            headerParsed = false;
            spsPpsPrefix = null;
        }
    };
}

module.exports = { createAnnexBSplitter, createH264FlvParser, NAL_AUD, NAL_SPS, NAL_PPS };
