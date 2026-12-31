package com.instanthotspot.helper;

import android.content.AttributionSource;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.PersistableBundle;
import android.os.Process;
import android.os.RemoteException;
import android.provider.MediaStore;

import java.io.InputStream;
import java.io.OutputStream;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detached shell-level (UID 2000) helper launched via app_process.
 *
 * Uses Binder handoff (same pattern as Shizuku) instead of LocalSocket, because
 * SELinux blocks untrusted_app from connecting to u:r:shell:s0 Unix sockets.
 *
 * Security model:
 * 1. Hands its Binder directly to com.instanthotspot.app.helperprovider via
 *    IActivityManager.getContentProviderExternal(...).
 * 2. Registers an IProcessObserver so when the app is closed and reopened later
 *    (even with USB unplugged, Wireless Debugging OFF, and Wi-Fi OFF), the helper
 *    immediately re-delivers its Binder with zero polling or wakelocks.
 * 3. Checks Binder.getCallingUid() == allowedUid on every single transaction.
 * 4. Accepts ONLY the 5 fixed transaction codes (no arbitrary shell commands).
 *
 * Verified on Samsung Galaxy S24 (Android 17, SDK 37, One UI 9.0).
 */
public final class HotspotHelperMain {
    private static final String BINDER_DESC = "com.instanthotspot.helper.IHotspotHelper";
    private static final String LISTENER_DESC = "com.instanthotspot.helper.IHotspotStateListener";
    private static final String CLIP_LISTENER_DESC = "com.instanthotspot.helper.IClipboardListener";
    private static final String ICLIPBOARD_LISTENER_DESC = "android.content.IOnPrimaryClipChangedListener";
    private static final String PROVIDER_AUTHORITY = "com.instanthotspot.app.helperprovider";
    private static final String PROVIDER_METHOD_SEND_BINDER = "sendBinder";
    private static final String EXTRA_BINDER = "binder";

    private static final String CONNECTOR_DESC = "android.net.ITetheringConnector";
    private static final String RESULT_LISTENER_DESC = "android.net.IIntResultListener";
    private static final String EVENT_CB_DESC = "android.net.ITetheringEventCallback";
    private static final String PROCESS_OBSERVER_DESC = "android.app.IProcessObserver";
    private static final String CALLER_PKG = "com.android.shell";
    private static final int TETHERING_WIFI = 0;

    // Helper Binder fixed command transaction codes
    private static final int TX_PING = 1;
    private static final int TX_GET_STATE = 2;
    private static final int TX_START_HOTSPOT = 3;
    private static final int TX_STOP_HOTSPOT = 4;
    private static final int TX_STOP_HELPER = 5;
    private static final int TX_REGISTER_LISTENER = 6;
    private static final int TX_UNREGISTER_LISTENER = 7;
    private static final int TX_GET_AP_CONFIG = 8;
    private static final int TX_GET_CLIP = 9;
    private static final int TX_SET_CLIP = 10;
    private static final int TX_REGISTER_CLIP_LISTENER = 11;
    private static final int TX_UNREGISTER_CLIP_LISTENER = 12;
    private static final int TX_GET_CLIP_IMAGE = 13;
    private static final int TX_SET_CLIP_IMAGE = 14;
    private static final int TX_START_MIRROR = 15;
    private static final int TX_STOP_MIRROR = 16;
    private static final int TX_MIRROR_STATUS = 17;
    private static final int MAX_CLIP_IMAGE_BYTES = 8 * 1024 * 1024;
    private volatile Uri lastWrittenImageUri = null;
    private final ScreenMirrorServer mirrorServer = new ScreenMirrorServer(HotspotHelperMain::log);

    // State / clipboard listener callback transaction codes
    private static final int TX_ON_STATE_CHANGED = 1;
    private static final int TX_ON_CLIP_CHANGED = 1;

    // Verified from /apex/com.android.tethering/javalib/framework-tethering.jar
    private static final int TX_START_TETHERING = 4;
    private static final int TX_STOP_TETHERING = 5;
    private static final int TX_REGISTER_EVENT_CB = 8;
    private static final int TX_UNREGISTER_EVENT_CB = 9;
    private static final int TX_ON_RESULT = 1;
    private static final int TX_ON_CALLBACK_STARTED = 1;
    private static final int TX_ON_TETHER_STATES_CHANGED = 5;

    // Verified from /system/framework/framework.jar
    private static final int TX_PO_ON_PROCESS_STARTED = 1;
    private static final int TX_PO_ON_FOREGROUND_ACTIVITIES_CHANGED = 2;

    private static final int BINDER_TIMEOUT_SECONDS = 15;

    private final int allowedUid;
    private final long startedAtMs = System.currentTimeMillis();
    private final int myPid = Process.myPid();
    private final int myUid = Process.myUid();
    private final ExecutorService deliveryExecutor = Executors.newSingleThreadExecutor();
    private final HotspotHelperBinder helperBinder = new HotspotHelperBinder();
    private final IBinder externalToken = new Binder();
    private final CopyOnWriteArrayList<IBinder> stateListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<IBinder> clipListeners = new CopyOnWriteArrayList<>();
    private volatile Object clipSystemProxy = null;
    private volatile IBinder registeredClipboardBinder = null;
    private volatile Context cachedShellContext = null;

    private volatile boolean hasStates = false;
    private volatile String wifiIfacesCsv = "";
    private volatile int lastWifiError = 0;
    private volatile IBinder registeredConnector = null;
    private volatile EventCallback eventCallback = null;
    private volatile long lastDeliverAttemptMs = 0L;
    private volatile boolean restoreScanAlwaysAvailable = false;
    private volatile boolean hotspotObservedOnAfterStart = false;

    private HotspotHelperMain(int allowedUid) {
        this.allowedUid = allowedUid;
    }

    private static void log(String msg) {
        System.out.println("[ih_helper ts=" + System.currentTimeMillis() + " pid=" + Process.myPid() + "] " + msg);
        System.out.flush();
    }

    private static String errorName(int code) {
        switch (code) {
            case 0: return "TETHER_ERROR_NO_ERROR";
            case 2: return "TETHER_ERROR_SERVICE_UNAVAIL";
            case 5: return "TETHER_ERROR_INTERNAL_ERROR";
            case 11: return "TETHER_ERROR_PROVISIONING_FAILED";
            case 14: return "TETHER_ERROR_NO_CHANGE_TETHERING_PERMISSION";
            case 18: return "TETHER_ERROR_DUPLICATE_REQUEST";
            case 20: return "TETHER_ERROR_SOFT_AP_CALLBACK_PENDING";
            default: return "TETHER_ERROR_" + code;
        }
    }

    private static IBinder getTetheringConnector() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method getService = sm.getMethod("getService", String.class);
        return (IBinder) getService.invoke(null, "tethering");
    }

    private static Object getActivityManagerService() throws Exception {
        Class<?> am = Class.forName("android.app.ActivityManager");
        return am.getMethod("getService").invoke(null);
    }

    private static AttributionSource shellAttributionSource() {
        return new AttributionSource.Builder(Process.myUid())
                .setPackageName(CALLER_PKG)
                .build();
    }

    private static Object acquireProviderExternal(Object am, String authority, IBinder token) throws Exception {
        Object holder = am.getClass()
                .getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(am, authority, 0, token, "*ih*");
        if (holder == null) return null;
        return holder.getClass().getField("provider").get(holder);
    }

    private static void releaseProviderExternal(Object am, String authority, IBinder token) {
        if (am == null || authority == null || token == null) return;
        try {
            am.getClass()
                    .getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                    .invoke(am, authority, token, 0);
        } catch (Throwable ignored) {}
    }

    private final class HotspotHelperBinder extends Binder {
        HotspotHelperBinder() {
            attachInterface(null, BINDER_DESC);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                reply.writeString(BINDER_DESC);
                return true;
            }
            if (code < TX_PING || code > TX_MIRROR_STATUS) {
                return super.onTransact(code, data, reply, flags);
            }

            data.enforceInterface(BINDER_DESC);
            int callingUid = Binder.getCallingUid();
            if (callingUid != allowedUid) {
                log("REJECT unauthorized binder caller uid=" + callingUid);
                throw new SecurityException("Unauthorized caller UID: " + callingUid);
            }

            if (code == TX_GET_AP_CONFIG) {
                Bundle apBundle = readSoftApConfigBundle();
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeBundle(apBundle);
                }
                return true;
            }

            if (code == TX_GET_CLIP) {
                Bundle clipBundle = readClipboardBundle();
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeBundle(clipBundle);
                }
                return true;
            }

            if (code == TX_SET_CLIP) {
                String text = data.readString();
                Bundle resBundle = writeClipboardText(text == null ? "" : text);
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeBundle(resBundle);
                }
                return true;
            }

            if (code == TX_REGISTER_CLIP_LISTENER) {
                IBinder listener = data.readStrongBinder();
                if (listener != null) {
                    clipListeners.addIfAbsent(listener);
                    ensureClipboardListenerRegistered();
                }
                if (reply != null) reply.writeNoException();
                return true;
            }

            if (code == TX_UNREGISTER_CLIP_LISTENER) {
                IBinder listener = data.readStrongBinder();
                if (listener != null) {
                    clipListeners.remove(listener);
                }
                if (reply != null) reply.writeNoException();
                return true;
            }

            if (code == TX_GET_CLIP_IMAGE) {
                Bundle imgBundle = readClipboardImageBundle();
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeBundle(imgBundle);
                }
                return true;
            }

            if (code == TX_SET_CLIP_IMAGE) {
                String mime = data.readString();
                String label = data.readString();
                ParcelFileDescriptor readFd = data.readFileDescriptor();
                Bundle resBundle = writeClipboardImageFromFd(mime, label, readFd);
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeBundle(resBundle);
                }
                return true;
            }

            if (code == TX_START_MIRROR) {
                String host = data.readString();
                int port = data.readInt();
                String deviceName = data.readString();
                int maxDim = data.readInt();
                int bitrate = data.readInt();
                byte[] derivedKey = data.createByteArray();
                mirrorServer.setBaseContext(cachedShellContext);
                boolean started = mirrorServer.start(host, port, deviceName, maxDim, bitrate, derivedKey);
                if (derivedKey != null) java.util.Arrays.fill(derivedKey, (byte) 0);
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(started ? 1 : 0);
                }
                return true;
            }

            if (code == TX_STOP_MIRROR) {
                mirrorServer.stop();
                if (reply != null) reply.writeNoException();
                return true;
            }

            if (code == TX_MIRROR_STATUS) {
                Bundle st = mirrorServer.getStatusBundle();
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeBundle(st);
                }
                return true;
            }

            if (code == TX_REGISTER_LISTENER) {
                IBinder listener = data.readStrongBinder();
                if (listener != null) {
                    stateListeners.addIfAbsent(listener);
                    if (hasStates) {
                        notifyListener(listener, formatStateLine());
                    }
                }
                if (reply != null) reply.writeNoException();
                return true;
            }
            if (code == TX_UNREGISTER_LISTENER) {
                IBinder listener = data.readStrongBinder();
                if (listener != null) {
                    stateListeners.remove(listener);
                }
                if (reply != null) reply.writeNoException();
                return true;
            }

            String result = handleCommand(code);
            if (reply != null) {
                reply.writeNoException();
                reply.writeString(result);
            }

            if (code == TX_STOP_HELPER) {
                mirrorServer.stop();
                new Thread(() -> {
                    try {
                        Thread.sleep(150);
                    } catch (InterruptedException ignored) {
                    }
                    unregisterEventCallback();
                    log("EXITING cleanly");
                    System.exit(0);
                }, "ih-exit").start();
            }
            return true;
        }
    }

    private static final class ResultListener extends Binder {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger result = new AtomicInteger(Integer.MIN_VALUE);

        ResultListener() {
            attachInterface(null, RESULT_LISTENER_DESC);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == TX_ON_RESULT) {
                data.enforceInterface(RESULT_LISTENER_DESC);
                result.set(data.readInt());
                latch.countDown();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    private final class EventCallback extends Binder {
        private final Parcelable.Creator<?> startedCreator;
        private final Parcelable.Creator<?> statesCreator;

        EventCallback() {
            attachInterface(null, EVENT_CB_DESC);
            this.startedCreator = findCreator("android.net.TetheringCallbackStartedParcel");
            this.statesCreator = findCreator("android.net.TetherStatesParcel");
        }

        private Parcelable.Creator<?> findCreator(String className) {
            try {
                Class<?> cls = Class.forName(className);
                Field f = cls.getField("CREATOR");
                return (Parcelable.Creator<?>) f.get(null);
            } catch (Throwable t) {
                log("WARN: could not resolve CREATOR for " + className + ": " + t);
                return null;
            }
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == TX_ON_CALLBACK_STARTED) {
                data.enforceInterface(EVENT_CB_DESC);
                if (startedCreator != null) {
                    try {
                        Object started = data.readTypedObject(startedCreator);
                        if (started != null) {
                            Field statesField = started.getClass().getField("states");
                            updateFromTetherStates(statesField.get(started));
                        }
                    } catch (Throwable t) {
                        log("WARN: failed to parse onCallbackStarted: " + t);
                    }
                }
                return true;
            }
            if (code == TX_ON_TETHER_STATES_CHANGED) {
                data.enforceInterface(EVENT_CB_DESC);
                if (statesCreator != null) {
                    try {
                        Object states = data.readTypedObject(statesCreator);
                        updateFromTetherStates(states);
                    } catch (Throwable t) {
                        log("WARN: failed to parse onTetherStatesChanged: " + t);
                    }
                }
                return true;
            }
            if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) {
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    private void updateFromTetherStates(Object states) {
        if (states == null) return;
        try {
            Object[] tethered = (Object[]) states.getClass().getField("tetheredList").get(states);
            Object[] errored = (Object[]) states.getClass().getField("erroredIfaceList").get(states);
            int[] lastErrors = (int[]) states.getClass().getField("lastErrorList").get(states);

            List<String> wifiIfaces = new ArrayList<>();
            if (tethered != null) {
                for (Object ifaceObj : tethered) {
                    if (ifaceObj == null) continue;
                    int type = (Integer) ifaceObj.getClass().getMethod("getType").invoke(ifaceObj);
                    if (type == TETHERING_WIFI) {
                        String name = (String) ifaceObj.getClass().getMethod("getInterface").invoke(ifaceObj);
                        if (name != null && !name.isEmpty()) {
                            wifiIfaces.add(name);
                        }
                    }
                }
            }

            int err = 0;
            if (errored != null && lastErrors != null) {
                int len = Math.min(errored.length, lastErrors.length);
                for (int i = 0; i < len; i++) {
                    Object ifaceObj = errored[i];
                    if (ifaceObj == null) continue;
                    int type = (Integer) ifaceObj.getClass().getMethod("getType").invoke(ifaceObj);
                    if (type == TETHERING_WIFI && lastErrors[i] != 0) {
                        err = lastErrors[i];
                    }
                }
            }

            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < wifiIfaces.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(wifiIfaces.get(i));
            }
            this.wifiIfacesCsv = sb.toString();
            this.lastWifiError = err;
            this.hasStates = true;
            if (restoreScanAlwaysAvailable) {
                if (!wifiIfaces.isEmpty()) {
                    hotspotObservedOnAfterStart = true;
                } else if (hotspotObservedOnAfterStart) {
                    restoreScanAlwaysAvailableIfNeeded("tetherOff");
                }
            }
            broadcastState(formatStateLine());
        } catch (Throwable t) {
            log("WARN: updateFromTetherStates failed: " + t);
        }
    }

    private String formatStateLine() {
        String state = !hasStates ? "UNKNOWN" : (wifiIfacesCsv.isEmpty() ? "OFF" : "ON");
        return "OK HOTSPOT=" + state
                + " IFACES=" + wifiIfacesCsv
                + " LAST_ERR=" + lastWifiError
                + " PID=" + myPid
                + " STARTED_AT=" + startedAtMs;
    }

    private void broadcastState(String line) {
        for (IBinder listener : stateListeners) {
            if (!listener.isBinderAlive()) {
                stateListeners.remove(listener);
                continue;
            }
            notifyListener(listener, line);
        }
    }

    private void notifyListener(IBinder listener, String line) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(LISTENER_DESC);
            data.writeString(line);
            listener.transact(TX_ON_STATE_CHANGED, data, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            stateListeners.remove(listener);
        } finally {
            data.recycle();
        }
    }

    private void ensureEventCallbackRegistered() {
        try {
            IBinder current = registeredConnector;
            if (current != null && current.isBinderAlive() && eventCallback != null) {
                return;
            }
            IBinder connector = getTetheringConnector();
            if (connector == null) {
                log("WARN: tethering service unavailable for callback registration");
                return;
            }
            EventCallback cb = new EventCallback();
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CONNECTOR_DESC);
                data.writeStrongBinder(cb);
                data.writeString(CALLER_PKG);
                connector.transact(TX_REGISTER_EVENT_CB, data, null, IBinder.FLAG_ONEWAY);
                this.eventCallback = cb;
                this.registeredConnector = connector;
                log("Registered ITetheringEventCallback");
            } finally {
                data.recycle();
            }
        } catch (Throwable t) {
            log("WARN: registerTetheringEventCallback failed: " + t);
        }
    }

    private void unregisterEventCallback() {
        IBinder connector = registeredConnector;
        EventCallback cb = eventCallback;
        if (connector == null || cb == null) return;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(CONNECTOR_DESC);
            data.writeStrongBinder(cb);
            data.writeString(CALLER_PKG);
            connector.transact(TX_UNREGISTER_EVENT_CB, data, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            log("WARN: unregisterTetheringEventCallback failed: " + t);
        } finally {
            data.recycle();
            registeredConnector = null;
            eventCallback = null;
        }
    }

    private static Object getWifiManagerService() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder wifiBinder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "wifi");
        if (wifiBinder == null) {
            throw new IllegalStateException("wifi binder is null");
        }
        Class<?> stubCls = Class.forName("android.net.wifi.IWifiManager$Stub");
        return stubCls.getMethod("asInterface", IBinder.class).invoke(null, wifiBinder);
    }

    private static Object readSavedSoftApConfiguration() throws Exception {
        Object wifiMgr = getWifiManagerService();
        Object cfg = wifiMgr.getClass().getMethod("getSoftApConfiguration").invoke(wifiMgr);
        if (cfg == null) {
            throw new IllegalStateException("getSoftApConfiguration returned null");
        }
        return cfg;
    }

    /**
     * On S24 / One UI 9, STA + Bridged dual-band AP is unsupported. When Wi-Fi is OFF
     * but "Wi-Fi scanning" (scan-always-available) is ON, wlan0 stays in ScanOnlyModeState
     * and SoftApManager silently drops 2.4 GHz (falling back to single-band 5 GHz swlan0).
     * Match Samsung's hotspot switch by pausing scan-always-available while the dual-band
     * hotspot is active, and restoring it as soon as the hotspot turns off.
     */
    private void pauseScanAlwaysAvailableIfNeeded(Object softApCfg) {
        try {
            Object channels = softApCfg.getClass().getMethod("getChannels").invoke(softApCfg);
            int channelCount = (channels != null)
                    ? (Integer) channels.getClass().getMethod("size").invoke(channels)
                    : 0;
            if (channelCount < 2) {
                return;
            }
            Object wifiMgr = getWifiManagerService();
            int wifiState = (Integer) wifiMgr.getClass().getMethod("getWifiEnabledState").invoke(wifiMgr);
            boolean scanAlways = (Boolean) wifiMgr.getClass().getMethod("isScanAlwaysAvailable").invoke(wifiMgr);
            if (wifiState == 1 /* WIFI_STATE_DISABLED */ && scanAlways) {
                restoreScanAlwaysAvailable = true;
                hotspotObservedOnAfterStart = false;
                wifiMgr.getClass()
                        .getMethod("setScanAlwaysAvailable", boolean.class, String.class)
                        .invoke(wifiMgr, false, CALLER_PKG);
                log("Paused scan-always-available for dual-band hotspot");
                Thread.sleep(600);
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: pauseScanAlwaysAvailableIfNeeded failed: " + cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
        }
    }

    private void restoreScanAlwaysAvailableIfNeeded(String reason) {
        if (!restoreScanAlwaysAvailable) return;
        restoreScanAlwaysAvailable = false;
        hotspotObservedOnAfterStart = false;
        try {
            Object wifiMgr = getWifiManagerService();
            wifiMgr.getClass()
                    .getMethod("setScanAlwaysAvailable", boolean.class, String.class)
                    .invoke(wifiMgr, true, CALLER_PKG);
            log("Restored scan-always-available (" + reason + ")");
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: restoreScanAlwaysAvailableIfNeeded failed: " + cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
        }
    }

    private Parcelable buildNormalWifiRequest() throws Exception {
        Class<?> builderCls = Class.forName("android.net.TetheringManager$TetheringRequest$Builder");
        Constructor<?> ctor = builderCls.getConstructor(int.class);
        Object builder = ctor.newInstance(TETHERING_WIFI);
        Method setShowUi = builderCls.getMethod("setShouldShowEntitlementUi", boolean.class);
        setShowUi.invoke(builder, false);
        try {
            Object cfg = readSavedSoftApConfiguration();
            pauseScanAlwaysAvailableIfNeeded(cfg);
            Class<?> sacCls = Class.forName("android.net.wifi.SoftApConfiguration");
            Method setSoftApCfg = builderCls.getMethod("setSoftApConfiguration", sacCls);
            setSoftApCfg.invoke(builder, cfg);
            // Log non-secret fields only (never SSID or passphrase).
            Object channels = cfg.getClass().getMethod("getChannels").invoke(cfg);
            Object hidden = cfg.getClass().getMethod("isHiddenSsid").invoke(cfg);
            Object secType = cfg.getClass().getMethod("getSecurityType").invoke(cfg);
            Object macRand = cfg.getClass().getMethod("getMacRandomizationSetting").invoke(cfg);
            log("Using saved SoftApConfiguration channels=" + channels + " hidden=" + hidden + " secType=" + secType + " macRand=" + macRand);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: could not attach saved SoftApConfiguration: " + cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
        }
        Method build = builderCls.getMethod("build");
        Object request = build.invoke(builder);
        Method getParcel = request.getClass().getMethod("getParcel");
        return (Parcelable) getParcel.invoke(request);
    }

    private String runTetheringCommand(boolean start) {
        try {
            IBinder connector = getTetheringConnector();
            if (connector == null) {
                return "ERR SERVICE_UNAVAILABLE tethering binder is null";
            }
            ensureEventCallbackRegistered();
            ResultListener listener = new ResultListener();
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CONNECTOR_DESC);
                if (start) {
                    Parcelable reqParcel = buildNormalWifiRequest();
                    data.writeTypedObject(reqParcel, 0);
                    data.writeString(CALLER_PKG);
                    data.writeString(null);
                    data.writeStrongBinder(listener);
                    connector.transact(TX_START_TETHERING, data, null, IBinder.FLAG_ONEWAY);
                } else {
                    data.writeInt(TETHERING_WIFI);
                    data.writeString(CALLER_PKG);
                    data.writeString(null);
                    data.writeStrongBinder(listener);
                    connector.transact(TX_STOP_TETHERING, data, null, IBinder.FLAG_ONEWAY);
                }
            } finally {
                data.recycle();
            }

            boolean got = listener.latch.await(BINDER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!got) {
                if (start) restoreScanAlwaysAvailableIfNeeded("startTimeout");
                return "ERR TIMEOUT callback timed out after " + BINDER_TIMEOUT_SECONDS + "s";
            }
            int code = listener.result.get();
            if (!start) {
                restoreScanAlwaysAvailableIfNeeded("stopCommand");
            } else if (code != 0) {
                restoreScanAlwaysAvailableIfNeeded("startErr=" + code);
            }
            if (code == 0) {
                return "OK RESULT=0 NAME=" + errorName(0);
            }
            return "ERR RESULT=" + code + " NAME=" + errorName(code);
        } catch (Throwable t) {
            if (start) restoreScanAlwaysAvailableIfNeeded("startException");
            log("ERROR in runTetheringCommand(start=" + start + "): " + t);
            return "ERR EXCEPTION " + t.getClass().getSimpleName() + ": " + sanitize(t.getMessage());
        }
    }

    private Bundle readSoftApConfigBundle() {
        Bundle out = new Bundle();
        try {
            Object cfg = readSavedSoftApConfiguration();
            String ssid = null;
            try {
                Object raw = cfg.getClass().getMethod("getSsid").invoke(cfg);
                if (raw instanceof String) ssid = (String) raw;
            } catch (Throwable ignored) {
            }
            String passphrase = (String) cfg.getClass().getMethod("getPassphrase").invoke(cfg);
            int secType = (Integer) cfg.getClass().getMethod("getSecurityType").invoke(cfg);
            if (ssid == null || ssid.isEmpty()) {
                out.putString("error", "hotspot SSID unavailable");
                return out;
            }
            // Never log SSID or passphrase.
            out.putBoolean("ok", true);
            out.putString("ssid", ssid);
            out.putString("passphrase", passphrase == null ? "" : passphrase);
            out.putInt("securityType", secType);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: readSoftApConfigBundle failed: " + cause.getClass().getSimpleName());
            out.putString("error", cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
        }
        return out;
    }

    // ---- Clipboard bridge (verified on S24 Android 17; never logs clipboard text) ----

    private static IBinder getClipboardBinder() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        return (IBinder) sm.getMethod("getService", String.class).invoke(null, "clipboard");
    }

    private static Object getClipboardService(IBinder cb) throws Exception {
        return Class.forName("android.content.IClipboard$Stub")
                .getMethod("asInterface", IBinder.class)
                .invoke(null, cb);
    }

    private void ensureClipboardListenerRegistered() {
        try {
            IBinder current = registeredClipboardBinder;
            if (current != null && current.isBinderAlive() && clipSystemProxy != null) {
                return;
            }
            IBinder cb = getClipboardBinder();
            if (cb == null) {
                log("WARN: clipboard binder unavailable");
                return;
            }
            Object ic = getClipboardService(cb);
            Class<?> listenerCls = Class.forName(ICLIPBOARD_LISTENER_DESC);
            final Binder listenerBinder = new Binder() {
                { attachInterface(null, ICLIPBOARD_LISTENER_DESC); }
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                    if (code == INTERFACE_TRANSACTION) {
                        reply.writeString(ICLIPBOARD_LISTENER_DESC);
                        return true;
                    }
                    if (code == 1) {
                        data.enforceInterface(ICLIPBOARD_LISTENER_DESC);
                        broadcastClipChanged(System.currentTimeMillis());
                        return true;
                    }
                    return super.onTransact(code, data, reply, flags);
                }
            };
            InvocationHandler handler = (proxy, method, args) -> {
                String name = method.getName();
                if ("asBinder".equals(name)) return listenerBinder;
                if ("equals".equals(name)) return proxy == args[0];
                if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                if ("toString".equals(name)) return "HelperClipboardListener";
                return null;
            };
            Object proxy = Proxy.newProxyInstance(
                    listenerCls.getClassLoader(),
                    new Class<?>[]{listenerCls, IInterface.class},
                    handler
            );
            ic.getClass()
                    .getMethod("addPrimaryClipChangedListener", listenerCls, String.class, String.class, int.class, int.class)
                    .invoke(ic, proxy, CALLER_PKG, null, 0, 0);
            this.clipSystemProxy = proxy;
            this.registeredClipboardBinder = cb;
            log("Registered IOnPrimaryClipChangedListener");
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: ensureClipboardListenerRegistered failed: " + cause.getClass().getSimpleName());
        }
    }

    private void broadcastClipChanged(long observedAtMs) {
        for (IBinder listener : clipListeners) {
            if (!listener.isBinderAlive()) {
                clipListeners.remove(listener);
                continue;
            }
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CLIP_LISTENER_DESC);
                data.writeLong(observedAtMs);
                listener.transact(TX_ON_CLIP_CHANGED, data, null, IBinder.FLAG_ONEWAY);
            } catch (Throwable t) {
                clipListeners.remove(listener);
            } finally {
                data.recycle();
            }
        }
    }

    private Bundle readClipboardBundle() {
        Bundle out = new Bundle();
        try {
            IBinder cb = getClipboardBinder();
            if (cb == null) {
                out.putString("error", "clipboard binder is null");
                return out;
            }
            Object ic = getClipboardService(cb);
            Class<?> cls = ic.getClass();
            boolean has = (Boolean) cls.getMethod("hasPrimaryClip", String.class, String.class, int.class, int.class)
                    .invoke(ic, CALLER_PKG, null, 0, 0);
            if (!has) {
                out.putBoolean("ok", true);
                out.putBoolean("hasClip", false);
                return out;
            }
            ClipDescription desc = (ClipDescription) cls.getMethod("getPrimaryClipDescription", String.class, String.class, int.class, int.class)
                    .invoke(ic, CALLER_PKG, null, 0, 0);
            boolean sensitive = false;
            long timestampMs = 0L;
            boolean hasPlainTextMime = false;
            if (desc != null) {
                timestampMs = desc.getTimestamp();
                PersistableBundle ex = desc.getExtras();
                if (ex != null && ex.getBoolean("android.content.extra.IS_SENSITIVE", false)) {
                    sensitive = true;
                }
                for (int i = 0; i < desc.getMimeTypeCount(); i++) {
                    String m = desc.getMimeType(i);
                    if (ClipDescription.MIMETYPE_TEXT_PLAIN.equals(m) || ClipDescription.MIMETYPE_TEXT_HTML.equals(m)) {
                        hasPlainTextMime = true;
                        break;
                    }
                }
            }
            if (sensitive) {
                out.putBoolean("ok", true);
                out.putBoolean("hasClip", true);
                out.putBoolean("sensitive", true);
                out.putLong("timestampMs", timestampMs);
                return out;
            }
            ClipData clip = (ClipData) cls.getMethod("getPrimaryClip", String.class, String.class, int.class, int.class)
                    .invoke(ic, CALLER_PKG, null, 0, 0);
            if (clip == null || clip.getItemCount() == 0) {
                out.putBoolean("ok", true);
                out.putBoolean("hasClip", false);
                out.putBoolean("lockedOrEmpty", true);
                return out;
            }
            CharSequence cs = clip.getItemAt(0).getText();
            if (cs == null || !hasPlainTextMime) {
                boolean hasImage = false;
                String imageMime = null;
                if (desc != null) {
                    for (int i = 0; i < desc.getMimeTypeCount(); i++) {
                        String m = desc.getMimeType(i);
                        if (isAllowedImageMime(m)) {
                            hasImage = true;
                            imageMime = m;
                            break;
                        }
                    }
                }
                if (!hasImage && clip.getItemAt(0).getUri() != null) {
                    hasImage = true;
                }
                out.putBoolean("ok", true);
                out.putBoolean("hasClip", true);
                out.putBoolean("isText", false);
                out.putBoolean("isImage", hasImage);
                if (imageMime != null) out.putString("mime", imageMime);
                out.putLong("timestampMs", timestampMs);
                return out;
            }
            // Never log clipboard contents.
            out.putBoolean("ok", true);
            out.putBoolean("hasClip", true);
            out.putBoolean("isText", true);
            out.putBoolean("sensitive", false);
            out.putLong("timestampMs", timestampMs);
            out.putString("text", cs.toString());
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: readClipboardBundle failed: " + cause.getClass().getSimpleName());
            out.putString("error", cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
        }
        return out;
    }

    private static boolean isAllowedImageMime(String m) {
        return "image/png".equals(m) || "image/jpeg".equals(m) || "image/webp".equals(m);
    }

    private static String extensionForMime(String m) {
        if ("image/jpeg".equals(m)) return ".jpg";
        if ("image/webp".equals(m)) return ".webp";
        return ".png";
    }

    private void initShellContext() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object at = atClass.getMethod("currentActivityThread").invoke(null);
            if (at == null) {
                at = atClass.getMethod("systemMain").invoke(null);
            }
            cachedShellContext = (Context) atClass.getMethod("getSystemContext").invoke(at);
            log("Cached shell Context");
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: initShellContext failed: " + cause.getClass().getSimpleName());
        }
    }

    private Context getSystemShellContext() throws Exception {
        Context ctx = cachedShellContext;
        if (ctx != null) return ctx;
        final CountDownLatch latch = new CountDownLatch(1);
        final Context[] holder = new Context[1];
        final Exception[] err = new Exception[1];
        new android.os.Handler(Looper.getMainLooper()).post(() -> {
            try {
                initShellContext();
                holder[0] = cachedShellContext;
            } catch (Exception e) {
                err[0] = e;
            } finally {
                latch.countDown();
            }
        });
        latch.await(5, TimeUnit.SECONDS);
        if (err[0] != null) throw err[0];
        if (holder[0] == null) throw new IllegalStateException("shell Context unavailable");
        return holder[0];
    }

    /**
     * Streams the current clipboard image (content:// URI) over a Binder pipe FD so
     * multi-megabyte screenshots and photos never hit the 1 MB Binder limit.
     * Uses IActivityManager.getContentProviderExternal + AttributionSource("com.android.shell", uid=2000)
     * because ContentResolver fails inside app_process with "calling package android does not match uid 2000".
     * Never logs image bytes, source filenames, or URIs.
     */
    private Bundle readClipboardImageBundle() {
        Bundle out = new Bundle();
        Object am = null;
        String authority = null;
        Binder token = null;
        boolean providerAcquired = false;
        try {
            IBinder cb = getClipboardBinder();
            if (cb == null) {
                out.putString("error", "clipboard binder is null");
                return out;
            }
            Object ic = getClipboardService(cb);
            Class<?> cls = ic.getClass();
            boolean has = (Boolean) cls.getMethod("hasPrimaryClip", String.class, String.class, int.class, int.class)
                    .invoke(ic, CALLER_PKG, null, 0, 0);
            if (!has) {
                out.putBoolean("ok", true);
                out.putBoolean("hasImage", false);
                return out;
            }
            ClipDescription desc = (ClipDescription) cls.getMethod("getPrimaryClipDescription", String.class, String.class, int.class, int.class)
                    .invoke(ic, CALLER_PKG, null, 0, 0);
            long timestampMs = desc != null ? desc.getTimestamp() : 0L;
            if (desc != null) {
                PersistableBundle ex = desc.getExtras();
                if (ex != null && ex.getBoolean("android.content.extra.IS_SENSITIVE", false)) {
                    out.putBoolean("ok", true);
                    out.putBoolean("hasImage", false);
                    out.putBoolean("sensitive", true);
                    return out;
                }
            }
            ClipData clip = (ClipData) cls.getMethod("getPrimaryClip", String.class, String.class, int.class, int.class)
                    .invoke(ic, CALLER_PKG, null, 0, 0);
            if (clip == null || clip.getItemCount() == 0) {
                out.putBoolean("ok", true);
                out.putBoolean("hasImage", false);
                out.putBoolean("lockedOrEmpty", true);
                return out;
            }
            Uri uri = clip.getItemAt(0).getUri();
            if (uri == null || !"content".equals(uri.getScheme())) {
                out.putBoolean("ok", true);
                out.putBoolean("hasImage", false);
                return out;
            }
            authority = uri.getAuthority();
            if (authority == null || authority.isEmpty()) {
                out.putString("error", "missing content authority");
                return out;
            }

            am = getActivityManagerService();
            token = new Binder();
            Object icp = acquireProviderExternal(am, authority, token);
            if (icp == null) {
                out.putString("error", "provider unavailable for auth=" + authority);
                log("WARN: readClipboardImage provider null auth=" + authority);
                return out;
            }
            providerAcquired = true;
            AttributionSource attr = shellAttributionSource();

            String mime = null;
            try {
                mime = (String) icp.getClass().getMethod("getType", AttributionSource.class, Uri.class)
                        .invoke(icp, attr, uri);
            } catch (Throwable ignored) {}
            if (mime == null && desc != null) {
                for (int i = 0; i < desc.getMimeTypeCount(); i++) {
                    String m = desc.getMimeType(i);
                    if (isAllowedImageMime(m)) { mime = m; break; }
                }
            }
            if (!isAllowedImageMime(mime)) {
                log("CLIP image skipped unsupported mime=" + mime + " auth=" + authority);
                out.putBoolean("ok", true);
                out.putBoolean("hasImage", false);
                return out;
            }

            final ParcelFileDescriptor srcPfd = (ParcelFileDescriptor) icp.getClass()
                    .getMethod("openFile", AttributionSource.class, Uri.class, String.class, Class.forName("android.os.ICancellationSignal"))
                    .invoke(icp, attr, uri, "r", null);
            if (srcPfd == null) {
                out.putString("error", "openFile returned null");
                log("WARN: readClipboardImage openFile null auth=" + authority);
                return out;
            }

            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor readEnd = pipe[0];
            final ParcelFileDescriptor writeEnd = pipe[1];
            final Object finalAm = am;
            final String finalAuth = authority;
            final IBinder finalToken = token;
            final String finalMime = mime;
            // Release provider inside writer thread after the stream finishes!
            providerAcquired = false;
            Thread writer = new Thread(() -> {
                int total = 0;
                try (InputStream src = new ParcelFileDescriptor.AutoCloseInputStream(srcPfd);
                     OutputStream dst = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = src.read(buf)) >= 0) {
                        if (n == 0) continue;
                        total += n;
                        if (total > MAX_CLIP_IMAGE_BYTES) {
                            log("WARN: readClipboardImage exceeded max size bytes=" + total);
                            break;
                        }
                        dst.write(buf, 0, n);
                    }
                    dst.flush();
                    log("CLIP image read bytes=" + total + " mime=" + finalMime + " auth=" + finalAuth);
                } catch (Throwable t) {
                    log("WARN: readClipboardImage stream error: " + t.getClass().getSimpleName() + ": " + sanitize(t.getMessage()));
                } finally {
                    releaseProviderExternal(finalAm, finalAuth, finalToken);
                }
            }, "ih-clip-img-out");
            writer.setDaemon(true);
            writer.start();

            out.putBoolean("ok", true);
            out.putBoolean("hasImage", true);
            out.putString("mime", mime);
            out.putLong("timestampMs", timestampMs);
            out.putParcelable("fd", readEnd);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: readClipboardImageBundle failed: " + cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
            out.putString("error", cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
        } finally {
            if (providerAcquired) {
                releaseProviderExternal(am, authority, token);
            }
        }
        return out;
    }

    /**
     * Reads image bytes from a Binder FD into MediaStore (Pictures/InstantHotspot) via
     * IActivityManager.getContentProviderExternal("media") + AttributionSource("com.android.shell", uid=2000),
     * clears IS_PENDING, sets the system clipboard with ClipData(label, mime, uri) (no ContentResolver call),
     * and deletes the previous temporary synced image so MediaStore never accumulates junk.
     */
    private Bundle writeClipboardImageFromFd(String mime, String label, ParcelFileDescriptor readFd) {
        Bundle out = new Bundle();
        Uri inserted = null;
        Object am = null;
        Object icp = null;
        Binder token = null;
        AttributionSource attr = shellAttributionSource();
        try {
            if (!isAllowedImageMime(mime)) {
                out.putString("error", "unsupported mime: " + mime);
                log("WARN: writeClipboardImage unsupported mime=" + mime);
                return out;
            }
            if (readFd == null) {
                out.putString("error", "missing image fd");
                log("WARN: writeClipboardImage missing fd");
                return out;
            }
            am = getActivityManagerService();
            token = new Binder();
            icp = acquireProviderExternal(am, "media", token);
            if (icp == null) {
                out.putString("error", "media provider unavailable");
                log("WARN: writeClipboardImage media provider null");
                return out;
            }

            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, "ih_sync_" + System.currentTimeMillis() + extensionForMime(mime));
            cv.put(MediaStore.Images.Media.MIME_TYPE, mime);
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/InstantHotspot");
            cv.put(MediaStore.Images.Media.IS_PENDING, 1);

            inserted = (Uri) icp.getClass()
                    .getMethod("insert", AttributionSource.class, Uri.class, ContentValues.class, Bundle.class)
                    .invoke(icp, attr, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv, null);
            if (inserted == null) {
                out.putString("error", "MediaStore insert returned null");
                log("WARN: writeClipboardImage insert null");
                return out;
            }

            ParcelFileDescriptor dstPfd = (ParcelFileDescriptor) icp.getClass()
                    .getMethod("openFile", AttributionSource.class, Uri.class, String.class, Class.forName("android.os.ICancellationSignal"))
                    .invoke(icp, attr, inserted, "w", null);
            if (dstPfd == null) {
                throw new IllegalStateException("MediaStore openFile returned null");
            }

            int total = 0;
            try (InputStream src = new ParcelFileDescriptor.AutoCloseInputStream(readFd);
                 OutputStream dst = new ParcelFileDescriptor.AutoCloseOutputStream(dstPfd)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = src.read(buf)) >= 0) {
                    if (n == 0) continue;
                    total += n;
                    if (total > MAX_CLIP_IMAGE_BYTES) {
                        throw new IllegalArgumentException("image too large: " + total);
                    }
                    dst.write(buf, 0, n);
                }
                dst.flush();
            }
            if (total <= 0) {
                throw new IllegalArgumentException("empty image");
            }

            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            icp.getClass()
                    .getMethod("update", AttributionSource.class, Uri.class, ContentValues.class, Bundle.class)
                    .invoke(icp, attr, inserted, done, null);

            IBinder cb = getClipboardBinder();
            if (cb == null) {
                throw new IllegalStateException("clipboard binder is null");
            }
            Object ic = getClipboardService(cb);
            String safeLabel = (label == null || label.isEmpty()) ? "InstantHotspot" : label;
            ClipData clip = new ClipData(safeLabel, new String[]{mime}, new ClipData.Item(inserted));
            ic.getClass()
                    .getMethod("setPrimaryClip", ClipData.class, String.class, String.class, int.class, int.class)
                    .invoke(ic, clip, CALLER_PKG, null, 0, 0);

            Uri prev = lastWrittenImageUri;
            lastWrittenImageUri = inserted;
            if (prev != null && !prev.equals(inserted)) {
                try {
                    icp.getClass()
                            .getMethod("delete", AttributionSource.class, Uri.class, Bundle.class)
                            .invoke(icp, attr, prev, null);
                } catch (Throwable ignored) {}
            }
            out.putBoolean("ok", true);
            out.putInt("bytes", total);
            log("CLIP image written bytes=" + total + " mime=" + mime);
        } catch (Throwable t) {
            if (inserted != null && icp != null) {
                try {
                    icp.getClass()
                            .getMethod("delete", AttributionSource.class, Uri.class, Bundle.class)
                            .invoke(icp, attr, inserted, null);
                } catch (Throwable ignored) {}
            }
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: writeClipboardImageFromFd failed: " + cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
            out.putString("error", cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
        } finally {
            releaseProviderExternal(am, "media", token);
        }
        return out;
    }

    private Bundle writeClipboardText(String text) {
        Bundle out = new Bundle();
        try {
            IBinder cb = getClipboardBinder();
            if (cb == null) {
                out.putString("error", "clipboard binder is null");
                return out;
            }
            Object ic = getClipboardService(cb);
            ClipData clip = ClipData.newPlainText("InstantHotspot", text);
            ic.getClass()
                    .getMethod("setPrimaryClip", ClipData.class, String.class, String.class, int.class, int.class)
                    .invoke(ic, clip, CALLER_PKG, null, 0, 0);
            out.putBoolean("ok", true);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            log("WARN: writeClipboardText failed: " + cause.getClass().getSimpleName());
            out.putString("error", cause.getClass().getSimpleName() + ": " + sanitize(cause.getMessage()));
        }
        return out;
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ');
    }

    private String handleCommand(int code) {
        switch (code) {
            case TX_PING:
                return "OK PONG pid=" + myPid + " uid=" + myUid + " startedAt=" + startedAtMs;
            case TX_GET_STATE: {
                ensureEventCallbackRegistered();
                return formatStateLine();
            }
            case TX_START_HOTSPOT:
                log("CMD START_HOTSPOT");
                return runTetheringCommand(true);
            case TX_STOP_HOTSPOT:
                log("CMD STOP_HOTSPOT");
                return runTetheringCommand(false);
            case TX_STOP_HELPER:
                log("CMD STOP_HELPER");
                return "OK BYE";
            default:
                return "ERR UNKNOWN_COMMAND";
        }
    }

    private void scheduleSendBinder(String reason) {
        long now = System.currentTimeMillis();
        if (now - lastDeliverAttemptMs < 300 && !"startup".equals(reason)) {
            return;
        }
        lastDeliverAttemptMs = now;
        deliveryExecutor.execute(() -> deliverBinderWithRetry(reason));
    }

    private void deliverBinderWithRetry(String reason) {
        int maxAttempts = 4;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                if (sendBinderOnce(reason)) {
                    return;
                }
            } catch (Throwable t) {
                log("WARN: sendBinder attempt " + attempt + " (" + reason + ") failed: " + t);
            }
            if (attempt < maxAttempts) {
                try {
                    Thread.sleep(300L * attempt);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        }
    }

    private boolean sendBinderOnce(String reason) throws Exception {
        Object am = getActivityManagerService();
        Method getProvider = am.getClass().getMethod(
                "getContentProviderExternal",
                String.class, int.class, IBinder.class, String.class
        );
        Object holder = getProvider.invoke(am, PROVIDER_AUTHORITY, 0, externalToken, "ih_helper");
        if (holder == null) {
            log("WARN: getContentProviderExternal returned null (" + reason + ")");
            return false;
        }
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            if (provider == null) {
                log("WARN: ContentProviderHolder.provider is null (" + reason + ")");
                return false;
            }
            Bundle extras = new Bundle();
            extras.putBinder(EXTRA_BINDER, helperBinder);

            Method callMethod = findContentProviderCall(provider.getClass());
            if (callMethod.getParameterCount() == 5) {
                AttributionSource attr = new AttributionSource.Builder(myUid)
                        .setPackageName(CALLER_PKG)
                        .build();
                callMethod.invoke(provider, attr, PROVIDER_AUTHORITY, PROVIDER_METHOD_SEND_BINDER, null, extras);
            } else {
                callMethod.invoke(provider, CALLER_PKG, PROVIDER_AUTHORITY, PROVIDER_METHOD_SEND_BINDER, extras);
            }
            log("Delivered Binder to app (" + reason + ")");
            return true;
        } finally {
            try {
                Method remove = am.getClass().getMethod(
                        "removeContentProviderExternalAsUser",
                        String.class, IBinder.class, int.class
                );
                remove.invoke(am, PROVIDER_AUTHORITY, externalToken, 0);
            } catch (Throwable ignored) {
            }
        }
    }

    private static Method findContentProviderCall(Class<?> providerCls) throws NoSuchMethodException {
        for (Method m : providerCls.getMethods()) {
            if (!"call".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 5
                    && AttributionSource.class.isAssignableFrom(p[0])
                    && p[1] == String.class
                    && p[2] == String.class
                    && p[3] == String.class
                    && p[4] == Bundle.class) {
                return m;
            }
        }
        return providerCls.getMethod("call", String.class, String.class, String.class, Bundle.class);
    }

    private void registerProcessObserver() {
        try {
            Class<?> poInterface = Class.forName("android.app.IProcessObserver");
            final Binder observerBinder = new Binder() {
                {
                    attachInterface(null, PROCESS_OBSERVER_DESC);
                }

                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                    if (code == INTERFACE_TRANSACTION) {
                        reply.writeString(PROCESS_OBSERVER_DESC);
                        return true;
                    }
                    if (code == TX_PO_ON_PROCESS_STARTED) {
                        data.enforceInterface(PROCESS_OBSERVER_DESC);
                        data.readInt(); // pid
                        data.readInt(); // processUid
                        int packageUid = data.readInt();
                        if (packageUid == allowedUid) {
                            scheduleSendBinder("processStarted");
                        }
                        return true;
                    }
                    if (code == TX_PO_ON_FOREGROUND_ACTIVITIES_CHANGED) {
                        data.enforceInterface(PROCESS_OBSERVER_DESC);
                        data.readInt(); // pid
                        int uid = data.readInt();
                        boolean foreground = data.readInt() != 0;
                        if (uid == allowedUid && foreground) {
                            scheduleSendBinder("foreground");
                        }
                        return true;
                    }
                    if (code >= FIRST_CALL_TRANSACTION && code <= LAST_CALL_TRANSACTION) {
                        return true;
                    }
                    return super.onTransact(code, data, reply, flags);
                }
            };

            InvocationHandler handler = (proxy, method, args) -> {
                String name = method.getName();
                if ("asBinder".equals(name)) return observerBinder;
                if ("equals".equals(name)) return proxy == args[0];
                if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                if ("toString".equals(name)) return "HotspotProcessObserver";
                return null;
            };
            Object poProxy = Proxy.newProxyInstance(
                    poInterface.getClassLoader(),
                    new Class<?>[]{poInterface, IInterface.class},
                    handler
            );
            Object am = getActivityManagerService();
            Method register = am.getClass().getMethod("registerProcessObserver", poInterface);
            register.invoke(am, poProxy);
            log("Registered IProcessObserver for uid=" + allowedUid);
        } catch (Throwable t) {
            log("WARN: registerProcessObserver failed: " + t);
        }
    }

    private void run() {
        Looper.prepareMainLooper();
        initShellContext();
        log("STARTED uid=" + myUid + " allowedUid=" + allowedUid);
        ensureEventCallbackRegistered();
        registerProcessObserver();
        scheduleSendBinder("startup");
        Looper.loop();
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            System.out.println("USAGE: HotspotHelperMain <allowedUid>");
            System.exit(2);
            return;
        }
        try {
            int allowedUid = Integer.parseInt(args[0]);
            if (allowedUid < 10000) {
                System.out.println("ERROR: allowedUid must be an app UID (>=10000)");
                System.exit(2);
                return;
            }
            HotspotHelperMain helper = new HotspotHelperMain(allowedUid);
            helper.run();
        } catch (Throwable t) {
            log("FATAL: " + t);
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }
}
