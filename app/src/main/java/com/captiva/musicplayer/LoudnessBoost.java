package com.captiva.musicplayer;

import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.UUID;

/**
 * 音量增强(突破 setVolume 的 1.0 上限):反射挂系统 LoudnessEnhancer effect。
 *
 * 【为什么全用反射】
 * android.media.audiofx.LoudnessEnhancer 类从 API 19 才有(我们 minSdk 17)。
 * 它的父类 AudioEffect 虽有公开构造函数 AudioEffect(UUID,UUID,int,int),
 * 但该构造函数在 compileSdk 30 被 @hide(实测 CI 编译报 cannot be applied to given types),
 * setParameter(int,int) 同样是 @hide。所以构造、设参、开关全部走反射,
 * 编译期零依赖隐藏 API,运行期兼容 API 17。
 *
 * 【UUID(来自 AOSP,2013 年 4.4 引入)】
 * type = fe3199be-aed0-413f-87bb-11260eb63cf1
 * uuid = fa415329-2034-4bea-b5dc-5b381c8d1e2c
 * 增益参数 PARAM_TARGET_GAIN_MB = 0,单位 mB(100mB=1dB),+3dB=300mB。
 * LoudnessEnhancer.setTargetGain(int) 内部就是 setParameter(0, gainmB)。
 *
 * 【可用性 / 性能】
 * 标准 AOSP 4.2.2 不带 libldnhncr.so(2013-09 才进 AOSP),部分厂商 ROM backport 过。
 * 任何一步失败都静默降级(supported=false),音量均衡回退"只压不抬",零影响。
 * effect 跑在 audioflinger native 层,App 只在构造时设一次参数,零持续 CPU 开销。
 */
public class LoudnessBoost {

    private static final String TAG = "LoudnessBoost";

    private static final String TYPE_UUID = "fe3199be-aed0-413f-87bb-11260eb63cf1";
    private static final String EFFECT_UUID = "fa415329-2034-4bea-b5dc-5b381c8d1e2c";
    /** 目标增益 mB:+3dB = 300mB,系统自带 DRC 防削顶 */
    private static final int TARGET_GAIN_MB = 300;

    /** effect 实例(运行时是 android.media.audiofx.AudioEffect,编译期不引用) */
    private Object effect;
    private Method setParameterMethod;
    private Method setEnabledMethod;
    private Method releaseMethod;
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
            Class<?> audioEffectClass = Class.forName("android.media.audiofx.AudioEffect");
            Constructor<?> ctor = audioEffectClass.getConstructor(
                    UUID.class, UUID.class, int.class, int.class);
            effect = ctor.newInstance(UUID.fromString(TYPE_UUID), UUID.fromString(EFFECT_UUID),
                    0, audioSession);

            setParameterMethod = audioEffectClass.getMethod("setParameter", int.class, int.class);
            setEnabledMethod = audioEffectClass.getMethod("setEnabled", boolean.class);
            releaseMethod = audioEffectClass.getMethod("release");

            Object rc = setParameterMethod.invoke(effect, 0, TARGET_GAIN_MB);
            if (!(rc instanceof Integer) || ((Integer) rc).intValue() != 0) {
                Log.w(TAG, "setParameter 返回 " + rc + ",effect 不可用");
                release();
                return;
            }
            setEnabledMethod.invoke(effect, true);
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

    /** 音量均衡开关关闭时停用 effect */
    public void setEnabled(boolean on) {
        if (!supported || effect == null || setEnabledMethod == null) {
            return;
        }
        try {
            setEnabledMethod.invoke(effect, on);
        } catch (Exception ignored) {
        }
    }

    public boolean isSupported() {
        return supported;
    }

    public int getBoundSession() {
        return boundSession;
    }

    /**
     * 探测系统是否带 LoudnessEnhancer effect(不依赖正在播放,随时可查)。
     * 用公开的 AudioEffect.getEffectDescriptors() 列系统 effect,按 type/uuid 匹配。
     *
     * @return 可读状态:"支持(厂商已适配)" / "不支持( ROM 无此音效,将只压不抬)" / "探测失败"
     */
    public static String probeSupport() {
        try {
            Class<?> audioEffectClass = Class.forName("android.media.audiofx.AudioEffect");
            Method getDescriptors = audioEffectClass.getMethod("getEffectDescriptors");
            Object[] descriptors = (Object[]) getDescriptors.invoke(null);
            if (descriptors == null) {
                return "不支持(系统无音效列表)";
            }
            UUID targetType = UUID.fromString(TYPE_UUID);
            UUID targetUuid = UUID.fromString(EFFECT_UUID);
            for (Object d : descriptors) {
                try {
                    java.lang.reflect.Field typeField = d.getClass().getField("type");
                    java.lang.reflect.Field uuidField = d.getClass().getField("uuid");
                    Object typeObj = typeField.get(d);
                    Object uuidObj = uuidField.get(d);
                    if (typeObj instanceof UUID && targetType.equals(typeObj)) {
                        return "支持(系统音效已就绪)";
                    }
                    if (uuidObj instanceof UUID && targetUuid.equals(uuidObj)) {
                        return "支持(系统音效已就绪)";
                    }
                } catch (Exception ignored) {
                }
            }
            return "不支持(ROM 无此音效,将只压不抬)";
        } catch (Throwable t) {
            return "探测失败(" + t.getClass().getSimpleName() + ")";
        }
    }

    /** 释放 effect */
    public void release() {
        if (effect != null && releaseMethod != null) {
            try {
                setEnabledMethod.invoke(effect, false);
            } catch (Exception ignored) {
            }
            try {
                releaseMethod.invoke(effect);
            } catch (Exception ignored) {
            }
        }
        effect = null;
        setParameterMethod = null;
        setEnabledMethod = null;
        releaseMethod = null;
        supported = false;
        boundSession = -1;
    }
}
