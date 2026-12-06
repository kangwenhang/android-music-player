package com.captiva.musicplayer;

import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;

/**
 * 车速音量补偿:车速越快,MediaPlayer 增益越大(0.85~1.0),补偿风噪/胎噪。
 *
 * 【为什么是 0.85~1.0 而不是放大到 >1】
 * MediaPlayer.setVolume 只能是 0~1。要"随车速变响",只能先把基准压到 0.85,
 * 再随车速回升到 1.0(满格)。系统音量/其他 app 完全不动。
 *
 * 【车速来源】
 * 优先 PASSIVE_PROVIDER(搭便车拿导航等 app 的 GPS 更新,零额外耗电),
 * 拿不到再退 GPS_PROVIDER 主动订阅。Location.getSpeed() 单位 m/s,
 * 乘 3.6 转 km/h。无速度数据的定位(speed=0 或无 GPS)按停车处理(0.85)。
 *
 * 【平滑】
 * 车速到增益的映射瞬时算,但用一阶低通平滑(每次向目标靠拢 30%),
 * 避免 GPS 抖动导致音量忽大忽小。
 *
 * 【开关】
 * 跟随音量均衡开关(LoudnessNormalizer.isEnabled()):关了就不生效,
 * getFactor() 恒返回 1.0(不改变原音量)。不新增独立开关。
 */
public class SpeedVolumeController {

    private static final String TAG = "SpeedVolume";

    /** 停车时的增益基准 */
    private static final float BASE_VOLUME = 0.85f;
    /** 达到此车速(km/h)时增益升到满格 1.0 */
    private static final float MAX_SPEED_KMH = 120f;
    /** 平滑系数:每次向目标靠拢的比例(0~1,越大跟得越快) */
    private static final float SMOOTH = 0.3f;
    /** GPS 监听最小间隔(ms)/最小距离(m):0 表示尽量快 */
    private static final long MIN_TIME_MS = 1000L;
    private static final float MIN_DIST_M = 0f;

    private final Context context;
    private final LoudnessNormalizer loudness;
    private LocationManager locationManager;
    private LocationListener listener;

    /** 当前平滑后的增益系数 */
    private volatile float currentFactor = 1.0f;
    /** 最新车速(m/s),由 GPS 回调写 */
    private volatile float speedMps = 0f;
    /** 是否有过有效速度定位(GPS 从未给速度时,不启用补偿) */
    private volatile boolean hasSpeedData = false;
    /** 是否正在监听 */
    private volatile boolean listening = false;

    /** 增益变化回调(主线程) */
    public interface OnFactorChangedListener {
        void onFactorChanged(float factor);
    }
    private OnFactorChangedListener callback;

    public SpeedVolumeController(Context context, LoudnessNormalizer loudness) {
        this.context = context.getApplicationContext();
        this.loudness = loudness;
    }

    public void setOnFactorChangedListener(OnFactorChangedListener l) {
        this.callback = l;
    }

    /** 开始监听车速(仅在音量均衡开启时有意义) */
    public void start() {
        if (listening) {
            return;
        }
        if (loudness == null || !loudness.isEnabled()) {
            return;
        }
        locationManager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (locationManager == null) {
            Log.w(TAG, "无定位服务,车速补偿不启用");
            return;
        }
        listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc == null) {
                    return;
                }
                // getSpeed():API 17 起可用;无速度数据的定位返回 0
                if (loc.hasSpeed()) {
                    speedMps = loc.getSpeed();
                    hasSpeedData = true;
                }
                updateFactor();
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
            }
        };

        // PASSIVE 优先(零耗电搭便车),失败退 GPS
        boolean ok = false;
        try {
            locationManager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER,
                    MIN_TIME_MS, MIN_DIST_M, listener, Looper.getMainLooper());
            ok = true;
        } catch (Exception e) {
            Log.w(TAG, "PASSIVE 定位不可用,退 GPS: " + e.getMessage());
        }
        if (!ok) {
            try {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER,
                        MIN_TIME_MS, MIN_DIST_M, listener, Looper.getMainLooper());
                ok = true;
            } catch (Exception e) {
                Log.w(TAG, "GPS 定位也不可用,车速补偿不启用: " + e.getMessage());
            }
        }
        listening = ok;
        if (ok && BuildConfig.DEBUG) {
            Log.d(TAG, "车速补偿已启动");
        }
    }

    /** 停止监听并复位系数 */
    public void stop() {
        if (locationManager != null && listener != null) {
            try {
                locationManager.removeUpdates(listener);
            } catch (Exception ignored) {
            }
        }
        listener = null;
        locationManager = null;
        listening = false;
        hasSpeedData = false;
        speedMps = 0f;
        currentFactor = 1.0f;
    }

    /** 开关/配置变化后调用:关了就停监听,开了就启动 */
    public void syncEnabled() {
        if (loudness != null && loudness.isEnabled()) {
            start();
        } else {
            stop();
        }
    }

    /**
     * 计算并平滑新的增益系数。
     * 目标 = 0.85 + (1.0-0.85) * min(speed/120, 1)
     * 平滑:current += (target-current) * 0.3
     */
    private void updateFactor() {
        float target;
        if (!hasSpeedData) {
            target = 1.0f;   // 无速度数据:不改变原音量
        } else {
            float kmh = speedMps * 3.6f;
            if (kmh < 0f) kmh = 0f;
            float ratio = kmh / MAX_SPEED_KMH;
            if (ratio > 1f) ratio = 1f;
            target = BASE_VOLUME + (1.0f - BASE_VOLUME) * ratio;
        }
        currentFactor += (target - currentFactor) * SMOOTH;
        if (currentFactor < BASE_VOLUME) currentFactor = BASE_VOLUME;
        if (currentFactor > 1.0f) currentFactor = 1.0f;

        if (callback != null) {
            callback.onFactorChanged(currentFactor);
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "车速=" + (speedMps * 3.6f) + "km/h 增益=" + currentFactor);
        }
    }

    /**
     * 当前车速补偿系数(0.85~1.0)。未启动/无数据/功能关闭时返回 1.0(不影响原音量)。
     */
    public float getFactor() {
        if (!listening || !hasSpeedData || loudness == null || !loudness.isEnabled()) {
            return 1.0f;
        }
        return currentFactor;
    }

    public boolean isRunning() {
        return listening;
    }
}
