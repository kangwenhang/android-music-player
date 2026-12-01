package com.captiva.musicplayer;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;

/**
 * 读取音频文件的 ReplayGain 响度标签(只扫描文件头部,不解码音频,零播放开销)。
 *
 * 支持两种主流存放方式:
 * - MP3 / ID3v2:  TXXX 帧,description = REPLAYGAIN_TRACK_GAIN,value = "-3.45 dB"
 * - FLAC / OGG:   Vorbis Comment "REPLAYGAIN_TRACK_GAIN=-3.45 dB"
 *
 * 返回值语义与 ReplayGain 标准一致:
 * - 正值 = 原录音偏轻,播放时应放大
 * - 负值 = 原录音偏响,播放时应压低
 * 单位 dB。无标签返回 null。
 *
 * 车机场景:曲库多在电脑上用 foobar2000 / mp3gain 批量写过标签,直接读即可,
 * 不需要在弱 CPU 上做音频解码(那样一首 4 分钟的歌要扫很久)。
 */
public final class ReplayGainReader {

    private static final String TAG = "ReplayGainReader";
    /** 标签区上限,防止头部被误判时申请超大内存 */
    private static final int MAX_TAG_BYTES = 4 * 1024 * 1024;
    private static final String KEY = "REPLAYGAIN_TRACK_GAIN";

    private ReplayGainReader() {
    }

    /** 读 ReplayGain track gain;无标签 / 解析失败返回 null */
    public static Float read(String path) {
        if (path == null || path.length() == 0) {
            return null;
        }
        Float v = readId3v2(path);
        if (v != null) {
            return v;
        }
        return readVorbisComment(path);
    }

    // ==================== ID3v2 (MP3) ====================

    private static Float readId3v2(String path) {
        FileInputStream fis = null;
        BufferedInputStream in = null;
        try {
            File f = new File(path);
            if (!f.exists() || f.length() < 10) {
                return null;
            }
            fis = new FileInputStream(f);
            in = new BufferedInputStream(fis, 32 * 1024);

            byte[] hdr = new byte[10];
            if (readFully(in, hdr, 10) < 10) {
                return null;
            }
            if (hdr[0] != 'I' || hdr[1] != 'D' || hdr[2] != '3') {
                return null;   // 无 ID3v2 标签
            }
            int major = hdr[3] & 0xFF;
            int tagSize = synchsafe(hdr[6], hdr[7], hdr[8], hdr[9]);
            if (tagSize <= 0 || tagSize > MAX_TAG_BYTES) {
                return null;
            }
            byte[] tag = new byte[tagSize];
            if (readFully(in, tag, tagSize) < tagSize) {
                return null;
            }

            int pos = 0;
            // 扩展头:整块跳过(v2.3 / v2.4)
            if ((hdr[5] & 0x40) != 0 && major >= 3) {
                if (tag.length < 4) {
                    return null;
                }
                int extSize = (major == 4)
                        ? synchsafe(tag[0], tag[1], tag[2], tag[3])
                        : be32(tag[0], tag[1], tag[2], tag[3]);
                pos = 4 + extSize;
                if (pos < 0 || pos > tag.length) {
                    return null;
                }
            }
            boolean tagUnsync = (hdr[5] & 0x80) != 0;

            while (pos + 6 <= tag.length) {
                String id;
                int size;
                int body;
                boolean frameUnsync = false;

                if (major == 2) {
                    // ID3v2.2:3 字节 ID + 3 字节长度(无 flags)
                    id = new String(tag, pos, 3, "ISO-8859-1");
                    size = be24(tag[pos + 3], tag[pos + 4], tag[pos + 5]);
                    body = pos + 6;
                } else {
                    // ID3v2.3 / 2.4:4 字节 ID + 4 字节长度 + 2 字节 flags
                    if (pos + 10 > tag.length) {
                        break;
                    }
                    id = new String(tag, pos, 4, "ISO-8859-1");
                    size = (major == 4)
                            ? synchsafe(tag[pos + 4], tag[pos + 5], tag[pos + 6], tag[pos + 7])
                            : be32(tag[pos + 4], tag[pos + 5], tag[pos + 6], tag[pos + 7]);
                    frameUnsync = major == 4 && (tag[pos + 9] & 0x02) != 0;
                    body = pos + 10;
                }

                // ID 首字节为 0 → padding,结束
                if (tag[pos] == 0 || id.length() == 0) {
                    break;
                }
                if (size <= 0 || body + size > tag.length) {
                    break;
                }

                // v2.2 是 TXX,v2.3/2.4 是 TXXX
                if ("TXXX".equals(id) || "TXX".equals(id)) {
                    byte[] frame = new byte[size];
                    System.arraycopy(tag, body, frame, 0, size);
                    if (tagUnsync || frameUnsync) {
                        frame = deunsync(frame);
                    }
                    Float v = parseTxxx(frame);
                    if (v != null) {
                        return v;
                    }
                }
                pos = body + size;
            }
            return null;
        } catch (Exception e) {
            Log.w(TAG, "readId3v2 failed", e);
            return null;
        } finally {
            closeQuietly(in);
            closeQuietly(fis);
        }
    }

    /**
     * TXXX 帧体:[1B 编码][描述符(编码对应的 0 结尾)][值]
     * 只认描述符 = REPLAYGAIN_TRACK_GAIN 的帧。
     */
    private static Float parseTxxx(byte[] b) {
        if (b == null || b.length < 2) {
            return null;
        }
        int enc = b[0] & 0xFF;
        int term = (enc == 1 || enc == 2) ? 2 : 1;
        String charset;
        if (enc == 1) {
            charset = "UTF-16";
        } else if (enc == 2) {
            charset = "UTF-16BE";
        } else if (enc == 3) {
            charset = "UTF-8";
        } else {
            charset = "ISO-8859-1";
        }

        int descStart = 1;
        int p = descStart;
        while (p + term <= b.length) {
            boolean isTerm = true;
            for (int i = 0; i < term; i++) {
                if (b[p + i] != 0) {
                    isTerm = false;
                    break;
                }
            }
            p += term;
            if (isTerm) {
                break;
            }
        }
        if (p < descStart + term || p > b.length) {
            return null;
        }
        String desc;
        try {
            desc = new String(b, descStart, p - descStart - term, charset).trim();
        } catch (Exception e) {
            return null;
        }
        if (!KEY.equalsIgnoreCase(desc)) {
            return null;
        }
        if (p >= b.length) {
            return null;
        }
        String value;
        try {
            value = new String(b, p, b.length - p, charset);
        } catch (Exception e) {
            return null;
        }
        int nul = value.indexOf('\0');
        if (nul >= 0) {
            value = value.substring(0, nul);
        }
        return parseDb(value);
    }

    // ==================== Vorbis Comment (FLAC / OGG) ====================

    private static Float readVorbisComment(String path) {
        FileInputStream fis = null;
        try {
            File f = new File(path);
            if (!f.exists()) {
                return null;
            }
            fis = new FileInputStream(f);
            // Vorbis Comment 在文件头部,读前 64KB 足够
            byte[] head = new byte[64 * 1024];
            int n = fis.read(head);
            if (n <= 0) {
                return null;
            }
            String s = new String(head, 0, n, "ISO-8859-1");
            String key = KEY + "=";
            int idx = s.indexOf(key);
            if (idx < 0) {
                return null;
            }
            int end = s.indexOf('\n', idx);
            if (end < 0) {
                end = Math.min(idx + 128, s.length());
            }
            String line = s.substring(idx + key.length(), end);
            return parseDb(line);
        } catch (Exception e) {
            Log.w(TAG, "readVorbisComment failed", e);
            return null;
        } finally {
            closeQuietly(fis);
        }
    }

    /** 从 "-3.45 dB" / "+1.20 dB" / "-3.45" 中提取 dB 数值 */
    private static Float parseDb(String s) {
        if (s == null) {
            return null;
        }
        s = s.trim();
        if (s.length() == 0) {
            return null;
        }
        int end = 0;
        while (end < s.length()) {
            char c = s.charAt(end);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.') {
                end++;
            } else {
                break;
            }
        }
        if (end == 0) {
            return null;
        }
        try {
            float v = Float.parseFloat(s.substring(0, end));
            if (Float.isNaN(v) || Float.isInfinite(v) || v < -30f || v > 30f) {
                return null;
            }
            return Float.valueOf(v);
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 二进制工具 ====================

    /** 反同步还原:0xFF 0x00 → 0xFF */
    private static byte[] deunsync(byte[] src) {
        int outLen = 0;
        for (int i = 0; i < src.length; i++) {
            if (i + 1 < src.length && (src[i] & 0xFF) == 0xFF && src[i + 1] == 0) {
                i++;
            }
            outLen++;
        }
        if (outLen == src.length) {
            return src;
        }
        byte[] out = new byte[outLen];
        int w = 0;
        for (int i = 0; i < src.length; i++) {
            if (i + 1 < src.length && (src[i] & 0xFF) == 0xFF && src[i + 1] == 0) {
                out[w++] = (byte) 0xFF;
                i++;
            } else {
                out[w++] = src[i];
            }
        }
        return out;
    }

    private static int synchsafe(byte b0, byte b1, byte b2, byte b3) {
        return ((b0 & 0x7F) << 21) | ((b1 & 0x7F) << 14)
                | ((b2 & 0x7F) << 7) | (b3 & 0x7F);
    }

    private static int be32(byte b0, byte b1, byte b2, byte b3) {
        return ((b0 & 0xFF) << 24) | ((b1 & 0xFF) << 16)
                | ((b2 & 0xFF) << 8) | (b3 & 0xFF);
    }

    private static int be24(byte b0, byte b1, byte b2) {
        return ((b0 & 0xFF) << 16) | ((b1 & 0xFF) << 8) | (b2 & 0xFF);
    }

    private static int readFully(BufferedInputStream in, byte[] buf, int len) throws Exception {
        int read = 0;
        while (read < len) {
            int n = in.read(buf, read, len - read);
            if (n < 0) {
                break;
            }
            read += n;
        }
        return read;
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }
}
