package com.wajeeh.swifttts;

/**
 * The logic of "Raise the accessibility volume during a call" (pure code, no Android: it is tested on a normal JVM with a simulated phone).
 *
 * Why the old version failed: Android keeps a volume PER OUTPUT DEVICE (loudspeaker, earpiece, headset ...). The volume was raised once when
 * the call started ringing (the sound still came out of the loudspeaker), but a moment later, when the call was answered, the sound was
 * moved to the earpiece, whose volume had not been raised: during the call the voice was still quiet. When the call ended, "the old
 * volume" was put back on whatever device was active at that second (the earpiece, still), and the loudspeaker stayed at 100 for good.
 *
 * Now: the volume is set to maximum when the call rings or starts, set again a few times (0.3, 0.9, 2, 4 s) and then checked every 1.5 s for
 * as long as the call lasts, so it is also at maximum on the device the sound has been moved to (earpiece, loudspeaker, Bluetooth).
 * When the call ends, the volume from BEFORE the call is put back at once and again after 0.4, 1.2 and 3 s (the sound moves back to the
 * loudspeaker a moment after the call state changes); only then is the saved value forgotten. A new call during that time keeps the saved value.
 */
final class CallVolumeCore {
    static final int IDLE = 0, RINGING = 1, OFFHOOK = 2;

    interface Env {
        boolean enabled();                 // the check box in Settings
        int get();                         // volume of the accessibility stream on the active device
        int max();
        void set(int v);
        int saved();                       // volume before the call, -1 = nothing saved
        void save(int v);
        void post(Runnable r, long delayMs);   // runs r later on the main thread
        void log(String s);
    }

    private static final long[] RAISE_AGAIN_MS = {300, 900, 2000, 4000};
    private static final long[] RESTORE_AGAIN_MS = {400, 1200, 3000};
    private static final long POLL_MS = 1500;

    private final Env env;
    private boolean inCall;
    private int gen;       // every change of state makes older scheduled work obsolete

    CallVolumeCore(Env env) { this.env = env; }

    boolean inCall() { return inCall; }

    /** The call state changed (IDLE, RINGING or OFFHOOK). */
    void onState(int state) {
        if (state == RINGING || state == OFFHOOK) {
            if (!env.enabled()) return;
            if (inCall) { raiseNow(); return; }           // ringing -> answered: the same call
            inCall = true;
            final int g = ++gen;
            if (env.saved() < 0) env.save(env.get());      // the level from before the call (only the first time)
            raiseNow();
            for (long d : RAISE_AGAIN_MS) env.post(new Runnable() { @Override public void run() { if (g == gen && inCall) raiseNow(); } }, d);
            env.post(new Runnable() { @Override public void run() { tick(g); } }, POLL_MS);
        } else if (state == IDLE) {
            endCall();
        }
    }

    /** The check box was turned off, or the service stops: put the volume back. */
    void stop() {
        endCall();
    }

    /** Called when the watcher starts (also after the app was killed during a call). */
    void startedWith(int state) {
        if (state == IDLE) { if (env.saved() >= 0) endCall(); }
        else onState(state);
    }

    private void endCall() {
        inCall = false;
        final int g = ++gen;
        if (env.saved() < 0) return;
        restoreNow();
        for (int i = 0; i < RESTORE_AGAIN_MS.length; i++) {
            final boolean last = i == RESTORE_AGAIN_MS.length - 1;
            env.post(new Runnable() {
                @Override public void run() {
                    if (g != gen || inCall) return;        // a new call began: the saved value stays for it
                    restoreNow();
                    if (last) { env.save(-1); env.log("call ended: volume is back, saved value forgotten"); }
                }
            }, RESTORE_AGAIN_MS[i]);
        }
    }

    private void tick(int g) {
        if (g != gen || !inCall) return;
        raiseNow();
        env.post(new Runnable() { @Override public void run() { tick(g); } }, POLL_MS);
    }

    private void raiseNow() {
        try {
            int mx = env.max();
            if (env.get() < mx) { env.set(mx); }
        } catch (Throwable t) { env.log("raise volume failed: " + t); }
    }

    private void restoreNow() {
        try {
            int s = env.saved();
            if (s < 0) return;
            int v = Math.min(s, env.max());
            if (env.get() != v) env.set(v);
        } catch (Throwable t) { env.log("restore volume failed: " + t); }
    }
}
