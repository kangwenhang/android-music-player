package com.captiva.musicplayer;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 客户端响度扫描:解码音频前 N 秒的 PCM,算均方根(RMS),换算成等效增益 dB。
 *
 * 用途:曲库里没有 ReplayGain 标签时(飞牛曲库实测就没写),在后台算出每首歌的
 * 近似响度,让音量均衡依然生效。只用标准 MediaCodec/MediaExtractor(API 16+),
 * 车机 API 17 完全可用。
 *
 * 【为什么只扫前 30 秒】
 * 整首解码在弱 CPU 上太慢(一首歌可能几十秒)。前 30 秒对流行音乐的代表性足够,
 * 扫描时间压到 1~3 秒/首。且后台低优先级排队,不影响列表秒开和播放。
 *
 * 【RMS → 等效增益 dB】
 * 把 RMS 幅度换算成 dBFS: 20*log10(rms/32768)。假设一个"标准响度"参考值
 * (REFERENCE_RMS_DB=-18dBFS,接近 ReplayGain 2.0 的 -18 LUFS),则
 * 等效增益 = REFERENCE - 实际RMS_dBFS:
 * - 歌偏响(实际 -12dBFS)→ 增益 -6dB → 压低
 * - 歌偏轻(实际 -24dBFS)→ 增益 +6dB → 但 setVolume 不能放大,上层会忽略正值
 * 这与 ReplayGain 标签的语义一致,可共用 LoudnessNormalizer 的换算逻辑。
 *
 * 返回 Float.NaN 表示无法扫描(格式不支持/解码失败/无音轨),调用方忽略即可。
 */
public final class LoudnessScanner {

    private static final String TAG = "LoudnessScanner";

    /** 每次扫描的时长(微秒):前 30 秒 */
    private static final long SCAN_DURATION_US = 30L * 1000 * 1000;
    /** 标准响度参考(dBFS),接近 ReplayGain 2.0 的 -18 LUFS */
    private static final float REFERENCE_RMS_DB = -18.0f;
    /** 音频 codec 输出超时(微秒) */
    private static final long BUFFER_TIMEOUT_US = 10000L;

    private LoudnessScanner() {
    }

    /**
     * 扫描文件前 30 秒,返回等效增益 dB(负值=偏响需压低,正值=偏轻)。
     * 无法扫描返回 Float.NaN。
     */
    public static float scan(String path) {
        if (path == null || path.length() == 0) {
            return Float.NaN;
        }
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(path);
            int track = findAudioTrack(extractor);
            if (track < 0) {
                Log.w(TAG, "无音轨: " + path);
                return Float.NaN;
            }
            extractor.selectTrack(track);
            MediaFormat format = extractor.getTrackFormat(track);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime == null) {
                return Float.NaN;
            }

            codec = MediaCodec.createDecoderByType(mime);
            // 强制 PCM 16bit 输出,方便直接算 RMS
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT);
            codec.configure(format, null, null, 0);
            codec.start();

            // API 16/17 没有 getInputBuffer(int)/getOutputBuffer(int)(那是 API 21+),
            // 必须用数组方式,否则车机 API 17 直接 NoSuchMethodError 崩溃。
            ByteBuffer[] inputBuffers = codec.getInputBuffers();
            ByteBuffer[] outputBuffers = codec.getOutputBuffers();

            double sumSq = 0.0;      // 样本平方和
            long sampleCount = 0;    // 样本数
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            long lastPtsUs = 0;

            while (!outputDone) {
                // --- 喂输入 ---
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(BUFFER_TIMEOUT_US);
                    if (inIdx >= 0) {
                        ByteBuffer in = inputBuffers[inIdx];
                        in.clear();
                        int size = extractor.readSampleData(in, 0);
                        long pts = extractor.getSampleTime();
                        if (size < 0 || pts > SCAN_DURATION_US) {
                            // 读到结尾或超过扫描时长 → 送 EOS
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, pts, 0);
                            extractor.advance();
                        }
                    }
                }

                // --- 取输出 ---
                int outIdx = codec.dequeueOutputBuffer(info, BUFFER_TIMEOUT_US);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // 格式可能在此时才确定,刷新输出缓冲数组
                    outputBuffers = codec.getOutputBuffers();
                    continue;
                }
                if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    outputBuffers = codec.getOutputBuffers();
                    continue;
                }
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue;
                }
                if (outIdx < 0) {
                    continue;
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true;
                } else if (info.size > 0) {
                    ByteBuffer out = outputBuffers[outIdx];
                    if (out != null) {
                        out.order(ByteOrder.LITTLE_ENDIAN);
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        // 只统计 30 秒内的帧(边界帧可能越过,用 pts 卡一下)
                        if (info.presentationTimeUs <= SCAN_DURATION_US) {
                            int samples = info.size / 2;  // 16bit = 2 字节/样本
                            for (int i = 0; i < samples; i++) {
                                short v = out.getShort();
                                sumSq += (double) v * v;
                            }
                            sampleCount += samples;
                            lastPtsUs = info.presentationTimeUs;
                        }
                    }
                }
                codec.releaseOutputBuffer(outIdx, false);
            }

            if (sampleCount == 0) {
                Log.w(TAG, "无 PCM 样本: " + path);
                return Float.NaN;
            }
            double rms = Math.sqrt(sumSq / sampleCount);
            if (rms < 1.0) {
                return Float.NaN;   // 近乎静音
            }
            double rmsDb = 20.0 * Math.log10(rms / 32768.0);
            float gainDb = (float) (REFERENCE_RMS_DB - rmsDb);
            // 限制在合理范围,避免极端值
            if (gainDb < -30f) gainDb = -30f;
            if (gainDb > 30f) gainDb = 30f;
            Log.d(TAG, "扫描完成: " + path + " rms=" + (float) rms
                    + " rmsDb=" + (float) rmsDb + " gainDb=" + gainDb
                    + " pts=" + lastPtsUs / 1000000 + "s");
            return gainDb;
        } catch (Exception e) {
            Log.w(TAG, "扫描失败: " + path, e);
            return Float.NaN;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                    codec.release();
                } catch (Exception ignored) {
                }
            }
            try {
                extractor.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static int findAudioTrack(MediaExtractor extractor) {
        int count = extractor.getTrackCount();
        for (int i = 0; i < count; i++) {
            MediaFormat f = extractor.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                return i;
            }
        }
        return -1;
    }
}
