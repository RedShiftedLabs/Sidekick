package com.genymobile.scrcpy.wrappers;

import com.genymobile.scrcpy.util.Ln;

import android.annotation.SuppressLint;
import android.os.IInterface;
import android.os.IVibratorStateListener;

import java.lang.reflect.Method;

@SuppressLint("PrivateApi,DiscouragedPrivateApi")
public final class VibratorManager {

    private final IInterface manager;
    private Method getVibratorIdsMethod;
    private Method registerVibratorStateListenerMethod;
    private Method unregisterVibratorStateListenerMethod;

    static VibratorManager create() {
        try {
            IInterface manager = ServiceManager.getService("vibrator_manager", "android.os.IVibratorManagerService");
            if (manager == null) {
                return null;
            }
            return new VibratorManager(manager);
        } catch (Throwable e) {
            Ln.w("Could not access vibrator_manager service", e);
            return null;
        }
    }

    private VibratorManager(IInterface manager) {
        this.manager = manager;
    }

    private Method getGetVibratorIdsMethod() throws NoSuchMethodException {
        if (getVibratorIdsMethod == null) {
            getVibratorIdsMethod = manager.getClass().getMethod("getVibratorIds");
        }
        return getVibratorIdsMethod;
    }

    private Method getRegisterVibratorStateListenerMethod() throws NoSuchMethodException {
        if (registerVibratorStateListenerMethod == null) {
            registerVibratorStateListenerMethod = manager.getClass()
                    .getMethod("registerVibratorStateListener", int.class, IVibratorStateListener.class);
        }
        return registerVibratorStateListenerMethod;
    }

    private Method getUnregisterVibratorStateListenerMethod() throws NoSuchMethodException {
        if (unregisterVibratorStateListenerMethod == null) {
            unregisterVibratorStateListenerMethod = manager.getClass()
                    .getMethod("unregisterVibratorStateListener", int.class, IVibratorStateListener.class);
        }
        return unregisterVibratorStateListenerMethod;
    }

    public int[] getVibratorIds() {
        try {
            int[] ids = (int[]) getGetVibratorIdsMethod().invoke(manager);
            return ids != null ? ids : new int[0];
        } catch (Exception e) {
            Ln.w("Could not get vibrator IDs", e);
            return new int[0];
        }
    }

    public boolean registerVibratorStateListener(int vibratorId, IVibratorStateListener listener) {
        try {
            Object result = getRegisterVibratorStateListenerMethod().invoke(manager, vibratorId, listener);
            return result instanceof Boolean ? (Boolean) result : true;
        } catch (Exception e) {
            Ln.w("Could not register vibrator state listener for id=" + vibratorId, e);
            return false;
        }
    }

    public boolean unregisterVibratorStateListener(int vibratorId, IVibratorStateListener listener) {
        try {
            Object result = getUnregisterVibratorStateListenerMethod().invoke(manager, vibratorId, listener);
            return result instanceof Boolean ? (Boolean) result : true;
        } catch (Exception e) {
            Ln.w("Could not unregister vibrator state listener for id=" + vibratorId, e);
            return false;
        }
    }
}
