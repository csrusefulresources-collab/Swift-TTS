package com.wajeeh.swifttts;
import java.util.*;

/** Simulated phone: volume is kept PER DEVICE, the route changes a moment after the call state (as on a real phone). */
public class CallVolTest {
    static int pass = 0, fail = 0;
    static void check(String n, boolean ok, String d) { if (ok) pass++; else { fail++; System.out.println("FAIL " + n + " " + d); } }

    static class Phone implements CallVolumeCore.Env {
        long now = 0; int route = 0; /*0 speaker 1 earpiece*/ int[] vol = {40, 55}; int saved = -1; boolean enabled = true; final int MAX = 100;
        PriorityQueue<Object[]> q = new PriorityQueue<>((a, b) -> Long.compare((Long) a[0], (Long) b[0]));
        long seq = 0;
        public boolean enabled() { return enabled; }
        public int get() { return vol[route]; }
        public int max() { return MAX; }
        public void set(int v) { vol[route] = v; }
        public int saved() { return saved; }
        public void save(int v) { saved = v; }
        public void post(Runnable r, long d) { q.add(new Object[]{now + d, seq++, r}); }
        public void log(String s) { }
        void at(long t, Runnable r) { q.add(new Object[]{t, seq++, r}); }
        void run(long until) {
            while (!q.isEmpty() && (Long) q.peek()[0] <= until) { Object[] e = q.poll(); now = (Long) e[0]; ((Runnable) e[2]).run(); }
            now = until;
        }
    }

    public static void main(String[] a) {
        // ===== 1. the old algorithm on the simulated phone (shows the bug) =====
        {
            Phone p = new Phone();
            // ring at 0 (speaker), answer at 5000 (route to earpiece at 5500), hang up at 20000 (route back to speaker at 20800)
            p.at(0, () -> { p.saved = p.get(); p.set(p.MAX); });
            p.at(5000, () -> p.set(p.MAX)); p.at(5500, () -> p.route = 1);
            p.at(20000, () -> { p.set(p.saved); p.saved = -1; }); p.at(20800, () -> p.route = 0);
            p.run(10000); int earDuring = p.vol[1]; boolean quietCall = earDuring != 100;
            p.run(30000); boolean stuck = p.vol[0] == 100;
            System.out.println("old algorithm: earpiece during call = " + earDuring + " (not 100), loudspeaker after call = " + p.vol[0] + " (stuck at 100)  -> bug reproduced: " + (quietCall && stuck));
            check("old algorithm shows the bug", quietCall && stuck, "");
        }
        // ===== 2. new core, same scenario =====
        {
            Phone p = new Phone(); CallVolumeCore c = new CallVolumeCore(p);
            p.at(0, () -> c.onState(CallVolumeCore.RINGING));
            p.at(5000, () -> c.onState(CallVolumeCore.OFFHOOK)); p.at(5500, () -> p.route = 1);
            p.at(20000, () -> c.onState(CallVolumeCore.IDLE)); p.at(20800, () -> p.route = 0);
            p.run(4000); check("ringing: speaker at max", p.vol[0] == 100, "" + p.vol[0]);
            p.run(7500); check("2 s after the route moved to the earpiece: earpiece at max", p.vol[1] == 100, "" + p.vol[1]);
            p.at(12000, () -> p.route = 0); p.run(13600); check("user switches loudspeaker on: still max", p.vol[0] == 100, "");
            p.at(14000, () -> p.route = 1); p.run(19900); check("in the call", p.vol[1] == 100, "");
            p.run(30000);
            check("after the call: loudspeaker back to 40", p.vol[0] == 40, "" + p.vol[0]);
            check("saved value forgotten", p.saved == -1, "" + p.saved);
            check("nothing runs forever", p.q.isEmpty(), "queue " + p.q.size());
        }
        // ===== 3. a missed call (ring then hang up, never answered) =====
        {
            Phone p = new Phone(); CallVolumeCore c = new CallVolumeCore(p);
            p.at(0, () -> c.onState(CallVolumeCore.RINGING)); p.at(8000, () -> c.onState(CallVolumeCore.IDLE));
            p.run(20000); check("missed call: back to 40", p.vol[0] == 40 && p.saved == -1, p.vol[0] + " saved " + p.saved);
        }
        // ===== 4. second call right after the first: the volume from BEFORE the first call is kept =====
        {
            Phone p = new Phone(); CallVolumeCore c = new CallVolumeCore(p);
            p.at(0, () -> c.onState(CallVolumeCore.RINGING)); p.at(3000, () -> c.onState(CallVolumeCore.IDLE));
            p.at(3500, () -> c.onState(CallVolumeCore.RINGING));           // before the restore sequence has finished
            p.at(9000, () -> c.onState(CallVolumeCore.IDLE));
            p.run(8000); check("second call: at max", p.vol[0] == 100, "" + p.vol[0]);
            p.run(20000); check("second call: the ORIGINAL 40 is restored (not 100)", p.vol[0] == 40, "" + p.vol[0]);
        }
        // ===== 5. option turned off during the call: the volume still goes back =====
        {
            Phone p = new Phone(); CallVolumeCore c = new CallVolumeCore(p);
            p.at(0, () -> c.onState(CallVolumeCore.OFFHOOK)); p.at(5000, () -> { p.enabled = false; });
            p.at(9000, () -> c.onState(CallVolumeCore.IDLE));
            p.run(20000); check("option off during call: still restored", p.vol[0] == 40, "" + p.vol[0]);
        }
        // ===== 6. option off: a call does nothing =====
        {
            Phone p = new Phone(); p.enabled = false; CallVolumeCore c = new CallVolumeCore(p);
            p.at(0, () -> c.onState(CallVolumeCore.RINGING)); p.at(5000, () -> c.onState(CallVolumeCore.IDLE));
            p.run(20000); check("option off: untouched", p.vol[0] == 40 && p.saved == -1, "");
        }
        // ===== 7. app killed during a call, restarted after the call ended (stale saved value) =====
        {
            Phone p = new Phone(); p.vol[0] = 100; p.saved = 35; CallVolumeCore c = new CallVolumeCore(p);
            c.startedWith(CallVolumeCore.IDLE); p.run(10000);
            check("restart after a killed call: 35 restored", p.vol[0] == 35 && p.saved == -1, p.vol[0] + " saved " + p.saved);
        }
        // ===== 8. app (re)started in the middle of a call =====
        {
            Phone p = new Phone(); CallVolumeCore c = new CallVolumeCore(p);
            c.startedWith(CallVolumeCore.OFFHOOK); p.run(3000);
            check("started during call: raised", p.vol[0] == 100 && p.saved == 40, p.vol[0] + " saved " + p.saved);
            c.onState(CallVolumeCore.IDLE); p.run(20000);
            check("then restored", p.vol[0] == 40, "" + p.vol[0]);
        }
        // ===== 9. the volume was already at max before the call =====
        {
            Phone p = new Phone(); p.vol[0] = 100; CallVolumeCore c = new CallVolumeCore(p);
            p.at(0, () -> c.onState(CallVolumeCore.OFFHOOK)); p.at(4000, () -> c.onState(CallVolumeCore.IDLE));
            p.run(20000); check("already max: stays max", p.vol[0] == 100 && p.saved == -1, "");
        }
        System.out.println("PASS " + pass + "  FAIL " + fail);
        System.exit(fail == 0 ? 0 : 1);
    }
}
