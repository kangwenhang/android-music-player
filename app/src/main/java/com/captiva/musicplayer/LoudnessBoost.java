package com.captiva.musicplayer;

import android.media.audiofx.AudioEffect;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * 音量增强(突破 setVolume 的 1.0 上限):直接挂系统 LoudnessEnhancer effect。
 *
 * 【为什么不用 android.media.audiofx.LoudnessEnhancer 类】
 * 那个类从 API 19 才有,我们是 API 17(minSdk 17),编译不过。
 * 但它继承的 AudioEffect 基类从 API 9 就有,且基类有公开构造函数
 * AudioEffect(UUID type, UUID uuid, int priority, int audioSession)。
 *
 * 【UUID(来自 AOSP,2013 年 4.4 引入)】
 * type = fe3199be-aed0-413f-87bb-11260eb63cf1
 * uuid = fa415329-2034-4bea-b5dc-5b381c8d1e2c
 * 增益参数 PARAM_TARGET_GAIN_MB = 0,单位 mB(100mB=1dB)。
 * setTargetGain 内部就是 setParameter(0, gainmB),但 setParameter(int,int) 是
 * @hide 方法,编译时不可见 —— 这里用反射调用,API 17 运行时可用。
 *
 * 【可用性】
 * 标准 AOSP 4.2.2 不带 libldnhncr.so(effect 库 2013-09 才进 AOSP 4.4 分支),
 * 但部分厂商 4.2.2 ROM 从 4.4 backport 过。构造失败即静默降级(supported=false),
 * 音量均衡回退到现有"只压不抬"方案,零影响。
 *
 * 【性能】
 * effect 挂在系统 audioflinger,native C++ 处理,App 只在构造函数设一次增益,
 * 运行期零 App CPU 开销。
 */
public class LoudnessBoost {

    private static final String TAG = "LoudnessBoost";

    private static final String TYPE_UUID = "fe3199be-aed0-413f-87bb-11260eb63cf1";
    private static final String EFFECT_UUID = "fa415329-2034-4bea-b5dc-5b381c8d1e2c";
    /** 目标增益 mB:+3dB = 300mB。放大同时由系统 DRC 防削顶。 */
    private static final int TARGET_GAIN_MB = 300;

    private AudioEffect effect;
    private Method setParameterMethod;
    private boolean supported = false;
    private int boundSession = -1;

    /**
     * 尝试在指定 audioSession 上挂 effect 并设增益。
     * 任何失败都静默降级(supported 保持 false),不抛异常。
     */
    public void attach(int audioSession) {
        release();
        if (audioSession <= 0) {
            return;
        }
        try {
            effect = new AudioEffect(UUID.fromString(TYPE_UUID), UUID.fromString(EFFECT_UUID),
                    0, audioSession);
            // 反射调用隐藏的 setParameter(int, int)
            try {
                setParameterMethod = AudioEffect.class.getMethod("setParameter", int.class, int.class);
            } catch (NoSuchMethodException e) {
                // 某些 ROM 上方法签名不同,尝试 getDeclaredMethod
                setParameterMethod = AudioEffect.class.getDeclaredMethod("setParameter",
                        int.class, int.class);
                setParameterMethod.setAccessible(true);
            }
            int rc = ((Integer) setParameterMethod.invoke(effect, 0, TARGET_GAIN_MB)).intValue();
            if (rc != AudioEffect.SUCCESS) {
                Log.w(TAG, "setParameter 返回 " + rc + ",effect 不可用");
                release();
                return;
            }
            effect.setEnabled(true);
            supported = true;
            boundSession = audioSession;
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "LoudnessEnhancer 已挂载, session=" + audioSession
                        + " gain=" + TARGET_GAIN_MB + "mB");
            }
        } catch (Throwable t) {
            // ROM 无此 effect / 反射受限 / 参数不支持 → 静默降级
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "LoudnessEnhancer 不可用,降级到只压不抬: " + t);
            }
            release();
        }
    }

    /** 音量均衡开关关闭时停用 effect(不释放,便于再次开启) */
    public void setEnabled(boolean on) {
        if (effect == null) {
            return;
        }
        try {
            effect.setEnabled(on);
        } catch (Exception ignored) {
        }
    }

    public boolean isSupported() {
        return supported;
    }

    public int getBoundSession() {
        return boundSession;
    }

    /** 释放 effect */
    public void release() {
        if (effect != null) {
            try {
                effect.setEnabled(false);
                effect.release();
            } catch (Exception ignored) {
            }
            effect = null;
        }
        setParameterMethod = null;
        supported = false;
        boundSession = -1;
    }
}
