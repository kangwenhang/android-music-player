package com.captiva.musicplayer;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 响度统一(避免切歌忽大忽小)。
 *
 * 原理:读取每首歌内嵌的 ReplayGain track gain(dB),换算出播放时应施加的音量系数,
 * 在 MediaPlayer 上通过 setVolume 应用,让不同响度的歌曲听起来一致。
 *
 * 【为什么"只压不抬"】
 * MediaPlayer.setVolume 的取值范围是 0~1,只能衰减不能放大。ReplayGain 正值表示
 * 原曲偏轻、需要放大,这在 API 17 上做不到。因此本项目采用保守策略:
 * - 增益为负(原曲偏响)→ 压低到 10^(gain/20),例如 -6dB → 0.5 倍
 * - 增益为正(原曲偏轻)→ 不处理(保持 1.0),避免削顶失真
 * 这样"最响的几首歌被拉下来",整体听感趋于一致,且不会破音。
 *
 * 【数据来源】
 * 1. 文件内嵌 ReplayGain 标签(MP3 的 TXXX / FLAC-OGG 的 Vorbis Comment),
 *    由 ReplayGainReader 只读文件头解析,零解码开销 —— 主要来源。
 * 2. 无标签的歌,中性处理(系数 1.0),不影响原播放。
 *
 * 【缓存】
 * 标签读取结果按歌曲 key 缓存在内存 + SharedPreferences(持久化),
 * 避免每次切歌都读一遍文件头。
 */
public class LoudnessNormalizer {

    private static final String TAG = "LoudnessNorm";
    private static final String PREFS = "loudness_norm";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_STRENGTH = "strength";   // 强度 0~100
    private static final String KEY_GAIN_PREFIX = "gain_";    // gain_{songKey} = 标签 dB 浮点
    private static final String KEY_RMS_PREFIX = "rms_";      // rms_{songKey} = 客户端扫描 dB 浮点
    /** 扫描失败标记:fail_{songKey} = "标题|路径",记下来给设置页查看,且避免反复重扫 */
    private static final String KEY_FAIL_PREFIX = "fail_";

    /** 默认目标:应用 100% 的 ReplayGain 衰减 */
    private static final int DEFAULT_STRENGTH = 100;

    private final SharedPreferences prefs;
    /** 内存缓存:songKey → ReplayGain 标签 dB(含"无标签"标记 Float.NaN) */
    private final Map<String, Float> gainCache = new ConcurrentHashMap<String, Float>();
    /** 内存缓存:songKey → 客户端 RMS 扫描 dB(仅无标签歌才有) */
    private final Map<String, Float> rmsCache = new ConcurrentHashMap<String, Float>();
    /** 扫描失败集合:songKey → "标题|路径"(仅内存,持久化在 prefs 的 fail_ 条目) */
    private final Map<String, String> failCache = new ConcurrentHashMap<String, String>();

    /** 后台预读线程:单线程 + 最低优先级,不抢 UI/播放线程 */
    private final ExecutorService prewarmExecutor;
    /** 预读代次:列表连续刷新时,旧批次读到最后会自行作废 */
    private volatile int prewarmGeneration = 0;

    public LoudnessNormalizer(Context context) {
        prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // 把持久化的增益载入内存缓存,避免切歌时读盘
        Map<String, ?> all = prefs.getAll();
        for (Map.Entry<String, ?> e : all.entrySet()) {
            String k = e.getKey();
            if (!(e.getValue() instanceof Float)) {
                continue;
            }
            if (k.startsWith(KEY_GAIN_PREFIX)) {
                gainCache.put(k.substring(KEY_GAIN_PREFIX.length()), (Float) e.getValue());
            } else if (k.startsWith(KEY_RMS_PREFIX)) {
                rmsCache.put(k.substring(KEY_RMS_PREFIX.length()), (Float) e.getValue());
            }
        }
        // 失败标记存的是 String,单独载入
        for (Map.Entry<String, ?> e : all.entrySet()) {
            if (e.getKey().startsWith(KEY_FAIL_PREFIX) && e.getValue() instanceof String) {
                failCache.put(e.getKey().substring(KEY_FAIL_PREFIX.length()),
                        (String) e.getValue());
            }
        }
        prewarmExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "loudness-prewarm");
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            }
        });
    }

    /**
     * 后台批量预读列表里所有歌的 ReplayGain 标签,填进缓存。
     * 这样用户点歌时 getVolume 100% 内存命中,主线程零文件 IO。
     *
     * 不阻塞调用方(列表照常秒显);单线程低优先级慢慢读;
     * 连续调用只有最后一批生效(代次 token 防旧任务堆积)。
     */
    public void prewarm(final List<MusicBean> songs) {
        if (!isEnabled() || songs == null || songs.isEmpty()) {
            return;
        }
        final int gen = ++prewarmGeneration;
        // 挑需要处理的歌:没有有效标签 且 没有 RMS 结果 且 有本地路径
        final List<MusicBean> pending = new ArrayList<MusicBean>();
        for (MusicBean b : songs) {
            if (b == null) {
                continue;
            }
            String key = b.getCachedKey();
            String path = b.getData();
            if (key == null || path == null || path.length() == 0) {
                continue;
            }
            // 扫过但失败的歌不再重扫,除非用户手动清了失败标记
            if (failCache.containsKey(key)) {
                continue;
            }
            Float tag = gainCache.get(key);
            boolean hasTag = tag != null && !Float.isNaN(tag.floatValue());
            if (!hasTag && !rmsCache.containsKey(key)) {
                pending.add(b);   // 无标签、也没扫过 RMS → 需要处理
            }
        }
        if (pending.isEmpty()) {
            return;
        }
        prewarmExecutor.execute(new Runnable() {
            @Override
            public void run() {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LOWEST);
                int withTag = 0;
                int scanned = 0;
                for (MusicBean b : pending) {
                    if (gen != prewarmGeneration) {
                        return;   // 已被更新的一批取代
                    }
                    String key = b.getCachedKey();
                    try {
                        // 1) 先读内嵌 ReplayGain 标签(快,只读文件头)
                        if (readAndCache(b, true)) {
                            withTag++;
                            continue;   // 有标签就不用解码扫描
                        }
                        // 2) 无标签的本地歌:解码前 30 秒算 RMS(后台,慢)
                        String path = b.getData();
                        if (key != null && path != null && path.length() > 0
                                && !rmsCache.containsKey(key)) {
                            float db = LoudnessScanner.scan(path);
                            if (!Float.isNaN(db)) {
                                rmsCache.put(key, Float.valueOf(db));
                                synchronized (pendingRms) {
                                    pendingRms.put(key, db);
                                }
                                scanned++;
                            } else {
                                // 扫描失败:记标记,不再反复重扫;存"标题|路径"给设置页展示
                                String desc = b.getTitle() + "|" + path;
                                failCache.put(key, desc);
                                synchronized (pendingFail) {
                                    pendingFail.put(key, desc);
                                }
                            }
                        }
                    } catch (Exception e) {
                        // 单首失败不影响其余
                    }
                }
                // 整批结束一次性持久化
                flushToPrefs();
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "预读完成 " + pending.size() + " 首:标签 " + withTag
                            + " 首, RMS 扫描 " + scanned + " 首, 失败 "
                            + (pending.size() - withTag - scanned) + " 首(代次 " + gen + ")");
                }
            }
        });
    }

    /** 服务/Activity 销毁时停止预读线程,避免泄漏 */
    public void shutdown() {
        ++prewarmGeneration;   // 让在途任务作废
        prewarmExecutor.shutdownNow();
    }

    // ==================== 开关 / 强度 ====================

    public boolean isEnabled() {
        return prefs.getBoolean(KEY_ENABLED, false);
    }

    public void setEnabled(boolean on) {
        prefs.edit().putBoolean(KEY_ENABLED, on).apply();
    }

    /** 强度 0~100:100=完全按 ReplayGain 衰减,50=衰减一半 */
    public int getStrength() {
        return prefs.getInt(KEY_STRENGTH, DEFAULT_STRENGTH);
    }

    public void setStrength(int strength) {
        if (strength < 0) {
            strength = 0;
        }
        if (strength > 100) {
            strength = 100;
        }
        prefs.edit().putInt(KEY_STRENGTH, strength).apply();
    }

    // ==================== 增益计算 ====================

    /**
     * 获取某首歌的播放音量系数(0.0~1.0),供 MediaPlayer.setVolume 使用。
     * 未开启 / 无标签 / 偏轻(正增益)→ 1.0。
     */
    public float getVolume(MusicBean bean) {
        if (!isEnabled() || bean == null) {
            return 1.0f;
        }
        float gainDb = getGainDb(bean);
        if (Float.isNaN(gainDb)) {
            return 1.0f;   // 无标签或读取失败
        }

        // ReplayGain 负值 = 原曲偏响,需要压低;正值 = 偏轻,setVolume 做不到放大 → 不处理
        if (gainDb >= 0f) {
            return 1.0f;
        }

        // 按强度缩放衰减量:强度 100 用完整 dB,50 用一半 dB
        float strength = getStrength() / 100f;
        float effectiveDb = gainDb * strength;      // 仍是负值

        // dB → 线性系数:10^(dB/20)
        float volume = (float) Math.pow(10.0, effectiveDb / 20.0);
        if (volume < 0.05f) {
            volume = 0.05f;   // 防止压到几乎听不见
        }
        if (volume > 1.0f) {
            volume = 1.0f;
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "音量均衡: " + bean.getTitle() + " gain=" + gainDb
                    + "dB → 音量系数=" + volume);
        }
        return volume;
    }

    /**
     * 取得歌曲的 ReplayGain dB(带内存 + 持久化缓存)。
     * Float.NaN 表示"无标签 / 读取失败",且会被缓存,避免反复读同一个文件。
     */
    private float getGainDb(MusicBean bean) {
        String key = bean.getCachedKey();
        if (key == null || key.length() == 0) {
            return Float.NaN;
        }
        Float cached = gainCache.get(key);
        if (cached != null) {
            return cached.floatValue();
        }
        // 缓存未命中:读标签填内存 + 即时写盘
        readAndCache(bean, false);
        Float tag = gainCache.get(key);
        if (tag != null && !Float.isNaN(tag.floatValue())) {
            return tag.floatValue();   // 有 ReplayGain 标签,优先
        }
        // 无标签:回退到客户端 RMS 扫描结果(后台预读时算的)
        Float rms = rmsCache.get(key);
        return rms != null ? rms.floatValue() : Float.NaN;
    }

    /**
     * 读一首歌的标签并填入内存缓存。
     * @param deferPersist true=累积到 pendingPersist 批量写盘(预读用);
     *                     false=立即写盘(用户点歌即时路径用)
     * @return 是否读到有效标签
     */
    private boolean readAndCache(MusicBean bean, boolean deferPersist) {
        String key = bean.getCachedKey();
        if (key == null || key.length() == 0 || gainCache.containsKey(key)) {
            return false;
        }
        // 只处理本地文件(网络流没有本地路径,无法读标签)
        String path = bean.getData();
        Float gain = null;
        if (path != null && path.length() > 0) {
            java.io.File f = new java.io.File(path);
            if (f.exists()) {
                gain = ReplayGainReader.read(path);
            }
        }
        float result = (gain != null) ? gain.floatValue() : Float.NaN;
        gainCache.put(key, Float.valueOf(result));
        if (gain != null) {
            if (deferPersist) {
                // 累积待写盘,整批结束时一次性提交(见 flushToPrefs)
                synchronized (pendingPersist) {
                    pendingPersist.put(key, result);
                }
            } else {
                prefs.edit().putFloat(KEY_GAIN_PREFIX + key, result).apply();
            }
            return true;
        }
        return false;
    }

    /** 预读期间累积的待写盘增益;整批结束一次性 flush,避免逐首 apply */
    private final Map<String, Float> pendingPersist = new ConcurrentHashMap<String, Float>();
    /** 预读期间累积的待写盘 RMS 扫描结果 */
    private final Map<String, Float> pendingRms = new ConcurrentHashMap<String, Float>();
    /** 预读期间累积的待写盘失败标记:songKey → "标题|路径" */
    private final Map<String, String> pendingFail = new ConcurrentHashMap<String, String>();

    private void flushToPrefs() {
        SharedPreferences.Editor ed = null;
        synchronized (pendingPersist) {
            if (!pendingPersist.isEmpty()) {
                ed = prefs.edit();
                for (Map.Entry<String, Float> e : pendingPersist.entrySet()) {
                    ed.putFloat(KEY_GAIN_PREFIX + e.getKey(), e.getValue().floatValue());
                }
                pendingPersist.clear();
            }
        }
        synchronized (pendingRms) {
            if (!pendingRms.isEmpty()) {
                if (ed == null) ed = prefs.edit();
                for (Map.Entry<String, Float> e : pendingRms.entrySet()) {
                    ed.putFloat(KEY_RMS_PREFIX + e.getKey(), e.getValue().floatValue());
                }
                pendingRms.clear();
            }
        }
        synchronized (pendingFail) {
            if (!pendingFail.isEmpty()) {
                if (ed == null) ed = prefs.edit();
                for (Map.Entry<String, String> e : pendingFail.entrySet()) {
                    ed.putString(KEY_FAIL_PREFIX + e.getKey(), e.getValue());
                }
                pendingFail.clear();
            }
        }
        if (ed != null) {
            ed.apply();
        }
    }

    /** 清除某首歌的增益缓存(文件被替换/重写标签后调用) */
    public void clearCache(MusicBean bean) {
        if (bean == null) {
            return;
        }
        clearKey(bean.getCachedKey());
    }

    /**
     * 清除指定 songKey 的所有缓存(标签/RMS/失败标记)。
     * 清掉后下次列表加载会重新处理这首歌。
     */
    public void clearKey(String key) {
        if (key == null || key.length() == 0) {
            return;
        }
        gainCache.remove(key);
        rmsCache.remove(key);
        failCache.remove(key);
        SharedPreferences.Editor ed = prefs.edit();
        ed.remove(KEY_GAIN_PREFIX + key);
        ed.remove(KEY_RMS_PREFIX + key);
        ed.remove(KEY_FAIL_PREFIX + key);
        ed.apply();
    }

    /**
     * 批量清除多个 songKey 的缓存。返回清除数量。
     */
    public int clearKeys(List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        SharedPreferences.Editor ed = prefs.edit();
        for (String key : keys) {
            if (key == null) {
                continue;
            }
            gainCache.remove(key);
            rmsCache.remove(key);
            failCache.remove(key);
            ed.remove(KEY_GAIN_PREFIX + key);
            ed.remove(KEY_RMS_PREFIX + key);
            ed.remove(KEY_FAIL_PREFIX + key);
        }
        ed.apply();
        return keys.size();
    }

    /**
     * 获取所有扫描失败的歌曲(供设置页展示)。
     * @return songKey → "标题|路径" 的映射(按标题排序)
     */
    public Map<String, String> getFailures() {
        Map<String, String> out = new LinkedHashMap<String, String>();
        List<Map.Entry<String, String>> entries =
                new ArrayList<Map.Entry<String, String>>(failCache.entrySet());
        java.util.Collections.sort(entries, new java.util.Comparator<Map.Entry<String, String>>() {
            @Override
            public int compare(Map.Entry<String, String> a, Map.Entry<String, String> b) {
                String ta = titleOf(a.getValue());
                String tb = titleOf(b.getValue());
                return ta.compareTo(tb);
            }
        });
        for (Map.Entry<String, String> e : entries) {
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    private static String titleOf(String desc) {
        if (desc == null) {
            return "";
        }
        int i = desc.indexOf('|');
        return i >= 0 ? desc.substring(0, i) : desc;
    }

    /** 清空所有增益缓存 */
    public void clearAll() {
        ++prewarmGeneration;   // 让在途预读批次作废
        gainCache.clear();
        rmsCache.clear();
        failCache.clear();
        synchronized (pendingPersist) {
            pendingPersist.clear();
        }
        synchronized (pendingRms) {
            pendingRms.clear();
        }
        synchronized (pendingFail) {
            pendingFail.clear();
        }
        SharedPreferences.Editor ed = prefs.edit();
        Map<String, ?> all = prefs.getAll();
        for (String k : all.keySet()) {
            if (k.startsWith(KEY_GAIN_PREFIX) || k.startsWith(KEY_RMS_PREFIX)
                    || k.startsWith(KEY_FAIL_PREFIX)) {
                ed.remove(k);
            }
        }
        ed.apply();
    }
}
