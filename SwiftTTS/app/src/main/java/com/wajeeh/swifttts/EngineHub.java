package com.wajeeh.swifttts;

import android.content.Context;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns one TextToSpeech instance per language (engine + language) and renders text to WAV files with it.
 * A separate instance per language means that switching between two voices of the same engine (for example
 * Google Urdu and Google Hindi) never has to reload a voice inside one shared instance.
 */
final class EngineHub {

    /** Raised by the Refresh button: every engine instance made before is thrown away and made again when it is needed. */
    private static volatile int refreshGen = 0;

    static void refreshEngines() { refreshGen++; }

    static final class Slot {
        final String pkg;
        final String key;                              // engine + language: every language has its own engine instance
        volatile TextToSpeech tts;
        volatile int status = -99;
        final CountDownLatch initLatch = new CountDownLatch(1);
        final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();
        boolean listenerSet;
        String lastKey = "";
        volatile boolean dead;                         // the engine process died or disconnected: make a fresh instance
        int gen = refreshGen;                          // the "Refresh" counter when this instance was made
        final Map<String, Long> voiceMiss = new HashMap<>();
        Slot(String pkg, String key) { this.pkg = pkg; this.key = key; }
    }

    /** One piece of text being rendered by an engine. */
    final class Job {
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean ok;
        volatile boolean cancelled;
        volatile File file;
        final long timeoutMs;
        volatile String label;
        // What was used and what came back (for the log): engine, voice, the sample rate the engine wrote, sound length.
        volatile String engine = "";
        volatile String voice = "";
        volatile int srcRate;
        volatile int srcBits;
        volatile int srcMs;
        volatile String problem = "";

        Job(int chars, String label) {
            this.timeoutMs = 20000 + 60L * chars;
            this.label = label;
        }

        boolean isDone() { return done.getCount() == 0; }

        void fail(String why) {
            problem = why;
            DebugLog.add("FAIL " + label + ": " + why);
            ok = false;
            done.countDown();
        }

        /** Waits for the engine; returns PCM at OUT_RATE, or null if the piece failed. */
        byte[] await(SwitcherService owner) {
            long end = System.currentTimeMillis() + timeoutMs;
            try {
                while (!done.await(20, TimeUnit.MILLISECONDS)) {
                    if (owner != null && owner.isStopRequested()) { cancel(); return null; }
                    if (System.currentTimeMillis() > end) {
                        DebugLog.add("TIMEOUT " + label);
                        cancel();
                        return null;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancel();
                return null;
            }
            File f = file;
            if (!ok || f == null) {
                if (problem.isEmpty()) problem = "engine reported an error";
                DebugLog.add("piece failed: " + label + " engine=" + engine + " (" + problem + ")");
                cleanup();
                return null;
            }
            waitUntilWritten(f);
            int[] info = new int[4];
            byte[] pcm = Audio.wavToPcm(f, true, info);
            cleanup();
            if (pcm == null) {
                problem = "bad or empty WAV file";
                DebugLog.add("BAD WAV " + label + " engine=" + engine);
            } else {
                srcRate = info[0];
                srcBits = info[2];
                srcMs = info[3];
            }
            return pcm;
        }

        /**
         * Some engines close the file a moment after they say "done". If the WAV header is already final (the data size in
         * it matches the file size) there is nothing to wait for; otherwise wait (at most 150 ms) until the size stops growing.
         */
        private void waitUntilWritten(File f) {
            try {
                if (headerIsFinal(f)) return;
                long last = -1;
                for (int i = 0; i < 30; i++) {
                    long len = f.length();
                    if (len > 44 && len == last) return;
                    last = len;
                    Thread.sleep(5);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) { }
        }

        /** True if the file is a canonical WAV whose data chunk size says exactly how long the file is. */
        private boolean headerIsFinal(File f) {
            try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
                long len = r.length();
                if (len <= 44) return false;
                byte[] h = new byte[44];
                r.readFully(h);
                if (h[0] != 'R' || h[1] != 'I' || h[2] != 'F' || h[3] != 'F') return false;
                if (h[36] != 'd' || h[37] != 'a' || h[38] != 't' || h[39] != 'a') return false;
                long dataLen = (h[40] & 0xFFL) | ((h[41] & 0xFFL) << 8) | ((h[42] & 0xFFL) << 16) | ((h[43] & 0xFFL) << 24);
                return dataLen > 0 && 44 + dataLen == len;
            } catch (Throwable t) {
                return false;
            }
        }

        void cancel() {
            cancelled = true;
            cleanup();
        }

        void cleanup() {
            File f = file;
            if (f != null) { try { f.delete(); } catch (Throwable ignored) { } }
        }
    }

    private final Context ctx;
    private final File dir;
    private final Map<String, Slot> slots = new HashMap<>();
    private final Map<String, Voice> voiceCache = new HashMap<>();
    private final AtomicInteger counter = new AtomicInteger();

    EngineHub(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        File d = new File(this.ctx.getCacheDir(), "sw");
        d.mkdirs();
        this.dir = d;
        File[] old = d.listFiles();
        if (old != null) for (File f : old) { try { f.delete(); } catch (Throwable ignored) { } }
    }

    /** Starts initialising every configured engine so the first sentence is not delayed. */
    void prewarm() {
        new Thread(this::warmAll, "sw-prewarm").start();
    }

    /** Per engine app: the voice that was loaded last, by any language. */
    private final java.util.concurrent.ConcurrentHashMap<String, String> pkgLoaded = new java.util.concurrent.ConcurrentHashMap<>();

    private final java.util.concurrent.atomic.AtomicBoolean warming = new java.util.concurrent.atomic.AtomicBoolean(false);

    /** All engines are started at the same time (not one after the other), then each saved voice is looked up. */
    private void warmAll() {
        if (!warming.compareAndSet(false, true)) return;
        try {
            java.util.List<Slot> started = new java.util.ArrayList<>();
            java.util.List<Lang> langs = new java.util.ArrayList<>();
            for (Lang l : Lang.EVERY) {
                if (!Prefs.langActive(ctx, l)) continue;
                String pkg = Prefs.engine(ctx, l);
                if (pkg.isEmpty()) continue;
                try {
                    started.add(getOrCreate(pkg, l));
                    langs.add(l);
                } catch (Throwable t) { DebugLog.add("prewarm " + pkg + ": " + t); }
            }
            for (int i = 0; i < started.size(); i++) {
                Slot s = started.get(i);
                Lang l = langs.get(i);
                try {
                    String vn = Prefs.voice(ctx, l);
                    if (!vn.isEmpty() && awaitReady(s)) {
                        synchronized (s) { findVoiceWaiting(s, vn); }
                    }
                } catch (Throwable t) { DebugLog.add("prewarm " + s.pkg + ": " + t); }
            }
        } finally {
            warming.set(false);
        }
    }

    /**
     * Called with every text: if a language has an engine chosen but no running engine yet (the engine was chosen after the
     * service started, or it died), it is started now in the background, so the next text does not wait for it.
     */
    void warmMissing() {
        try {
            boolean missing = false;
            for (Lang l : Lang.EVERY) {
                if (!Prefs.langActive(ctx, l)) continue;
                String pkg = Prefs.engine(ctx, l);
                if (pkg.isEmpty()) continue;
                Slot s;
                synchronized (this) { s = slots.get(pkg + "|" + l.code); }
                if (s == null || s.dead) { missing = true; break; }
            }
            if (missing && !warming.get()) new Thread(this::warmAll, "sw-warm").start();
        } catch (Throwable ignored) { }
    }

    private synchronized Slot getOrCreate(String pkg, Lang lang) {
        final String key = pkg + "|" + lang.code;
        Slot s = slots.get(key);
        if (s != null && !s.dead && s.gen == refreshGen) return s;
        if (s != null) {
            DebugLog.add((s.gen != refreshGen ? "refresh: " : "") + "restarting engine " + pkg + " for " + lang.name);
            slots.remove(key);
            for (Job j : s.jobs.values()) j.fail("engine restarted");
            s.jobs.clear();
            try { if (s.tts != null) s.tts.shutdown(); } catch (Throwable ignored) { }
        }
        final Slot ns = new Slot(pkg, key);
        slots.put(key, ns);
        DebugLog.add("starting engine " + pkg + " for " + lang.name);
        ns.tts = new TextToSpeech(ctx, status -> {
            ns.status = status;
            ns.initLatch.countDown();
        }, pkg);
        return ns;
    }

    private boolean awaitReady(Slot s) {
        try {
            if (!s.initLatch.await(12, TimeUnit.SECONDS)) {
                DebugLog.add("engine " + s.pkg + " did not start in 12 s");
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (s.status != TextToSpeech.SUCCESS) {
            DebugLog.add("engine " + s.pkg + " failed to start (status " + s.status + ")");
            synchronized (this) { if (slots.get(s.key) == s) slots.remove(s.key); }
            try { s.tts.shutdown(); } catch (Throwable ignored) { }
            return false;
        }
        synchronized (s) {
            if (!s.listenerSet) {
                s.tts.setOnUtteranceProgressListener(listenerFor(s));
                s.listenerSet = true;
            }
        }
        return true;
    }

    private UtteranceProgressListener listenerFor(final Slot s) {
        return new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onDone(String id) { finish(s, id, true); }
            @Override @SuppressWarnings("deprecation") public void onError(String id) { finish(s, id, false); }
            @Override public void onError(String id, int code) {
                DebugLog.add("engine " + s.pkg + " synthesis error " + errorName(code) + " (code " + code + ")");
                if (code == TextToSpeech.ERROR_SERVICE) s.dead = true;
                finish(s, id, false);
            }
            @Override public void onStop(String id, boolean interrupted) { finish(s, id, false); }
        };
    }

    static String errorName(int code) {
        switch (code) {
            case TextToSpeech.ERROR_SYNTHESIS: return "ERROR_SYNTHESIS";
            case TextToSpeech.ERROR_SERVICE: return "ERROR_SERVICE";
            case TextToSpeech.ERROR_OUTPUT: return "ERROR_OUTPUT";
            case TextToSpeech.ERROR_NETWORK: return "ERROR_NETWORK";
            case TextToSpeech.ERROR_NETWORK_TIMEOUT: return "ERROR_NETWORK_TIMEOUT";
            case TextToSpeech.ERROR_INVALID_REQUEST: return "ERROR_INVALID_REQUEST";
            case TextToSpeech.ERROR_NOT_INSTALLED_YET: return "ERROR_NOT_INSTALLED_YET";
            default: return "ERROR";
        }
    }

    private void finish(Slot s, String id, boolean ok) {
        Job j = s.jobs.remove(id);
        if (j != null) {
            j.ok = ok && !j.cancelled;
            j.done.countDown();
        }
    }

    /** Selects the saved voice (or the language) on the engine. Call while holding the slot lock. */
    /** True if Urdu and Arabic use the same engine app and "Safe Urdu / Arabic switching" is on (the default). */
    boolean sharedUrAr(Lang lang) {
        try {
            if (lang != Lang.UR && lang != Lang.AR) return false;
            if (!Prefs.safeSwitch(ctx)) return false;
            String u = Prefs.engine(ctx, Lang.UR), a = Prefs.engine(ctx, Lang.AR);
            return !u.isEmpty() && u.equals(a);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean apply(Slot s, Lang lang) {
        TextToSpeech t = s.tts;
        String voiceName = Prefs.voice(ctx, lang);
        String key = lang.code + "|" + voiceName;
        // Urdu and Arabic voices of the SAME engine app (for example Microsoft TTS) can be mixed up by the engine: when the other
        // one of the two used the engine since, this voice is loaded again. Every other language is never reloaded (fast).
        boolean pair = sharedUrAr(lang);
        if (key.equals(s.lastKey) && (!pair || key.equals(pkgLoaded.get(s.pkg)))) return true;
        try {
            boolean fellBack = false;
            if (!voiceName.isEmpty()) {
                // Right after the phone starts an engine may not list its voices yet, so wait a little for the saved one.
                Voice v = findVoiceWaiting(s, voiceName);
                if (v != null) {
                    for (int i = 0; i < 3; i++) {
                        if (t.setVoice(v) == TextToSpeech.SUCCESS) {
                            s.lastKey = key;
                            pkgLoaded.put(s.pkg, key);
                            return true;
                        }
                        try { Thread.sleep(400); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                    }
                }
                DebugLog.add("saved voice " + voiceName + " not usable on " + s.pkg + ", using language (will try the saved voice again next time)");
                fellBack = true;
            }
            // No voice chosen for this language (the voice field is empty): the engine's own voice for the language is used.
            int r = t.setLanguage(lang.locale);
            if (r < TextToSpeech.LANG_AVAILABLE && lang.locale.getCountry() != null && !lang.locale.getCountry().isEmpty()) {
                // The engine does not know the country variant (for example zh-CN): try the bare language (zh).
                int r2 = t.setLanguage(new java.util.Locale(lang.locale.getLanguage()));
                if (r2 >= TextToSpeech.LANG_AVAILABLE) r = r2;
            }
            if (r < TextToSpeech.LANG_AVAILABLE) {
                DebugLog.add(lang.name + " is not available on engine " + s.pkg + " (code " + r + ")");
                s.lastKey = "";
                return false;
            }
            // A fallback is not remembered: the saved voice is looked for again with the next piece of text.
            s.lastKey = fellBack ? "" : key;
            pkgLoaded.put(s.pkg, key);
            return true;
        } catch (Throwable e) {
            DebugLog.add("apply voice failed: " + e);
            s.lastKey = "";
            return false;
        }
    }

    /** Looks for the saved voice; if the engine does not list it yet, waits up to 5 seconds (not again for a minute after a miss). */
    private Voice findVoiceWaiting(Slot s, String name) {
        Voice v = null;
        try { v = findVoice(s, name); } catch (Throwable ignored) { }
        if (v != null) { s.voiceMiss.remove(name); return v; }
        long now = System.currentTimeMillis();
        Long last = s.voiceMiss.get(name);
        if (last != null && now - last < 60000L) return null;
        long end = now + 5000L;
        while (v == null && System.currentTimeMillis() < end) {
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            try { v = findVoice(s, name); } catch (Throwable ignored) { }
        }
        if (v != null) s.voiceMiss.remove(name); else s.voiceMiss.put(name, System.currentTimeMillis());
        return v;
    }

    private Voice findVoice(Slot s, String name) {
        String ck = s.pkg + "|" + name;
        synchronized (voiceCache) {
            Voice c = voiceCache.get(ck);
            if (c != null) return c;
        }
        Set<Voice> all = s.tts.getVoices();
        if (all == null) return null;
        Voice found = null;
        for (Voice v : all) {
            if (name.equals(v.getName())) { found = v; break; }
        }
        if (found != null) synchronized (voiceCache) { voiceCache.put(ck, found); }
        return found;
    }

    /** Starts rendering `text` in the engine chosen for `lang`. Never throws. */
    Job submit(Lang lang, String text, float rate, float pitch) {
        Job job = new Job(text.length(), lang.name + " (" + text.length() + " chars)");
        String pkg;
        try {
            pkg = Prefs.engine(ctx, lang);
            job.engine = pkg;
            job.voice = Prefs.voice(ctx, lang);
        } catch (Throwable e) {
            job.fail("exception " + e);
            return job;
        }
        if (pkg.isEmpty()) { job.fail("no engine chosen for " + lang.name); return job; }
        // Two tries: if the engine had died (for example after the cache was cleared) it is started again and the piece is retried.
        for (int attempt = 0; attempt < 2; attempt++) {
            Slot s = null;
            boolean retry = false;
            try {
                s = getOrCreate(pkg, lang);
                if (!awaitReady(s)) { job.fail("engine " + pkg + " not ready"); return job; }
                // Clearing the app cache deletes this folder while the service keeps running: make it again every time.
                try { dir.mkdirs(); } catch (Throwable ignored) { }
                File out = new File(dir, UUID.randomUUID().toString() + ".wav");
                job.file = out;
                String id = "sw" + counter.incrementAndGet();
                synchronized (s) {
                    if (!apply(s, lang)) { job.fail("language not available"); return job; }
                    s.tts.setSpeechRate(rate);
                    s.tts.setPitch(pitch);
                    s.jobs.put(id, job);
                    int r = s.tts.synthesizeToFile(text, null, out, id);
                    if (r != TextToSpeech.SUCCESS) {
                        s.jobs.remove(id);
                        s.dead = true;
                        if (attempt == 0) retry = true;
                        else job.fail("synthesizeToFile returned " + r);
                    }
                }
                if (!retry) return job;
                DebugLog.add("engine " + pkg + " did not accept the text, starting it again");
            } catch (Throwable e) {
                if (s != null) s.dead = true;
                if (attempt == 1) { job.fail("exception " + e); return job; }
                DebugLog.add("engine " + pkg + " problem (" + e + "), starting it again");
            }
        }
        return job;
    }

    /** Cancels whatever the engines are still rendering. Engines with nothing in progress are not disturbed (no wasted calls). */
    void stopAll() {
        Slot[] copy;
        synchronized (this) { copy = slots.values().toArray(new Slot[0]); }
        for (Slot s : copy) {
            try {
                if (s.status == TextToSpeech.SUCCESS && s.tts != null && !s.jobs.isEmpty()) s.tts.stop();
            } catch (Throwable ignored) { }
        }
    }

    synchronized void shutdown() {
        for (Slot s : slots.values()) {
            try { if (s.tts != null) s.tts.shutdown(); } catch (Throwable ignored) { }
        }
        slots.clear();
    }
}
