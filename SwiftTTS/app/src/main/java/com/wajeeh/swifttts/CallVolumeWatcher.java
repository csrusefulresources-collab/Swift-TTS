package com.wajeeh.swifttts;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;

/**
 * Raises the accessibility volume to maximum while a phone call rings or is active,
 * and puts it back to the earlier level when the call ends.
 */
final class CallVolumeWatcher {
    private static final int STREAM_ACCESSIBILITY = 10;
    private static boolean registered;
    private static Object listener;

    private CallVolumeWatcher() { }

    static boolean hasPermission(Context c) {
        try {
            return c.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Safe to call many times, from any thread. */
    static void start(Context ctx) {
        final Context c = ctx.getApplicationContext();
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() { startNow(c); }
        });
    }

    private static synchronized void startNow(Context c) {
        if (registered || !Prefs.callVolume(c) || !hasPermission(c)) return;
        try {
            TelephonyManager tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) return;
            if (Build.VERSION.SDK_INT >= 31) {
                CallCb31 cb = new CallCb31(c);
                tm.registerTelephonyCallback(c.getMainExecutor(), cb);
                listener = cb;
            } else {
                final Context app = c;
                PhoneStateListener l = new PhoneStateListener() {
                    @Override public void onCallStateChanged(int state, String number) {
                        onState(app, state);
                    }
                };
                tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE);
                listener = l;
            }
            registered = true;
            DebugLog.add("call volume watcher started");
            // The app may have been started or restarted during a call (raise now) or after a call that was cut by a kill (put the volume back).
            try {
                int cs = tm.getCallState();
                core(c).startedWith(cs == TelephonyManager.CALL_STATE_RINGING ? CallVolumeCore.RINGING
                        : cs == TelephonyManager.CALL_STATE_OFFHOOK ? CallVolumeCore.OFFHOOK : CallVolumeCore.IDLE);
            } catch (Throwable ignored) { }
        } catch (Throwable t) {
            DebugLog.add("call volume watcher failed: " + t);
        }
    }

    static synchronized void stop(Context ctx) {
        Context c = ctx.getApplicationContext();
        try {
            if (registered && listener != null) {
                TelephonyManager tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
                if (tm != null) {
                    if (Build.VERSION.SDK_INT >= 31) {
                        tm.unregisterTelephonyCallback((TelephonyCallback) listener);
                    } else {
                        tm.listen((PhoneStateListener) listener, PhoneStateListener.LISTEN_NONE);
                    }
                }
            }
        } catch (Throwable t) {
            DebugLog.add("call volume watcher stop: " + t);
        }
        registered = false;
        listener = null;
        restore(c);
    }

    private static CallVolumeCore core;

    private static synchronized CallVolumeCore core(final Context app) {
        if (core == null) {
            final Handler h = new Handler(Looper.getMainLooper());
            core = new CallVolumeCore(new CallVolumeCore.Env() {
                private AudioManager am() { return (AudioManager) app.getSystemService(Context.AUDIO_SERVICE); }
                @Override public boolean enabled() { return Prefs.callVolume(app); }
                @Override public int get() { return am().getStreamVolume(stream()); }
                @Override public int max() { return am().getStreamMaxVolume(stream()); }
                @Override public void set(int v) {
                    am().setStreamVolume(stream(), v, 0);
                    DebugLog.add("call: accessibility volume set to " + v);
                }
                @Override public int saved() { return Prefs.savedCallVolume(app); }
                @Override public void save(int v) { Prefs.setSavedCallVolume(app, v); }
                @Override public void post(Runnable r, long delayMs) { h.postDelayed(r, delayMs); }
                @Override public void log(String t) { DebugLog.add(t); }
            });
        }
        return core;
    }

    /**
     * The call state changed. The core raises the volume (and keeps it at maximum on whatever device the sound moves to) while the call
     * rings or lasts, and puts the old volume back when it ends. The way back always works, even if the check box was turned off during the call.
     */
    static synchronized void onState(Context ctx, int state) {
        Context c = ctx.getApplicationContext();
        int st = state == TelephonyManager.CALL_STATE_RINGING ? CallVolumeCore.RINGING
                : state == TelephonyManager.CALL_STATE_OFFHOOK ? CallVolumeCore.OFFHOOK : CallVolumeCore.IDLE;
        core(c).onState(st);
    }

    private static int stream() {
        return Build.VERSION.SDK_INT >= 26 ? STREAM_ACCESSIBILITY : AudioManager.STREAM_MUSIC;
    }

    private static void restore(Context c) {
        core(c).stop();
    }
}
