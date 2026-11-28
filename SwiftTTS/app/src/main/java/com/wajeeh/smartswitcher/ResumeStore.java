package com.wajeeh.smartswitcher;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.security.MessageDigest;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * "Continue reading": remembers, in memory only (RAM, never on disk), how far a long text was read
 * when the speech was cut off, so that the same text can go on from there. An entry is thrown away
 * from RAM when its time (5 or 10 minutes) is over, or when the feature is switched off.
 * Only a fingerprint of the text is kept, not the text itself.
 */
final class ResumeStore {

    /** Only texts of MORE than 800 characters are remembered (a shorter text is always read again from its start). */
    static final int MIN_CHARS = 801;
    /** If less than this part of the very first piece was heard, there is nothing worth continuing from. */
    private static final float MIN_HEARD_FRAC = 0.08f;
    private static final int MAX_ENTRIES = 5;

    private static final class Entry {
        int count;          // number of pieces of the text
        long[] end;         // when each piece finishes playing (-1 = never given to the player)
        long[] start;       // when each piece began playing (-1 = never given to the player)
        int startIdx;       // the piece this reading began with
        float baseFrac;     // how far into that piece this reading began (0 = at its start)
        long stopN;         // when the speech was cut off (0 = not known yet, the next request tells)
        long expireN;       // forget at this time
        int touches;        // how many times the text was touched again and continued (for "Auto start")
    }

    /** Where to start reading, and how many continues in a row led here. */
    static final class Place {
        final int idx;
        final int touches;
        /** How far into piece idx to go on from (0 to 0.98 of its letters). */
        final float frac;
        Place(int idx, int touches, float frac) { this.idx = idx; this.touches = touches; this.frac = frac; }
    }

    private static final LinkedHashMap<String, Entry> MAP = new LinkedHashMap<>();
    private static Handler handler;
    private static final Runnable PURGE = new Runnable() {
        @Override public void run() { purgeNow(); }
    };

    private ResumeStore() { }

    static long now() {
        return SystemClock.elapsedRealtimeNanos();
    }

    /** Fingerprint of the text. */
    static String key(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(text.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2 + 12);
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return sb.append(':').append(text.length()).toString();
        } catch (Throwable t) {
            return text.hashCode() + ":" + text.length();
        }
    }

    /** First piece that was not completely played at time t, or -1 if all were played. */
    private static int firstUnplayed(long[] end, long t) {
        for (int i = 0; i < end.length; i++) {
            if (end[i] < 0 || end[i] > t) return i;
        }
        return -1;
    }

    /** How far (0..0.98) piece idx had been played at time t, counted from where this reading began inside it. */
    private static float localFrac(long[] start, long[] end, int idx, long t) {
        if (start == null || idx < 0 || idx >= start.length || idx >= end.length) return 0f;
        long s = start[idx], e = end[idx];
        if (s < 0 || e <= s || t <= s) return 0f;
        double f = (double) (t - s) / (double) (e - s);
        return (float) Math.max(0.0, Math.min(0.98, f));
    }

    /** The same, but counted from the beginning of the whole piece (a reading may have begun in the middle of it). */
    private static float absFrac(float local, int idx, int startIdx, float base) {
        if (idx == startIdx && base > 0f) return Math.min(0.98f, base + local * (1f - base));
        return local;
    }

    /**
     * Where to go on inside a piece: the character index (start of a word, one word back from the exact spot, so the last
     * heard word is said again). 0 means "from the start of the piece". The place is found by the letters of the text.
     */
    static int resumeCut(String text, float frac) {
        if (text == null || frac <= 0.03f) return 0;
        int n = text.length();
        int letters = 0;
        boolean spaces = false;
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (Character.isLetterOrDigit(c)) letters++;
            else if (Character.isWhitespace(c)) spaces = true;
        }
        if (letters < 6) return 0;
        int target = (int) (frac * letters);
        if (target < 1) return 0;
        int seen = 0, p = n;
        for (int i = 0; i < n; i++) {
            if (Character.isLetterOrDigit(text.charAt(i))) {
                if (seen >= target) { p = i; break; }
                seen++;
            }
        }
        if (p >= n) return 0;
        if (spaces) {
            while (p > 0 && !Character.isWhitespace(text.charAt(p - 1))) p--;        // start of the word
            int q = p;                                                               // one word further back
            while (q > 0 && Character.isWhitespace(text.charAt(q - 1))) q--;
            while (q > 0 && !Character.isWhitespace(text.charAt(q - 1))) q--;
            p = q;
        } else {
            p = Math.max(0, p - 2);                                                  // no spaces (Chinese): two letters back
        }
        if (p <= 0 || p >= n) return 0;
        // never leave only a tiny end
        int left = 0;
        for (int i = p; i < n; i++) if (Character.isLetterOrDigit(text.charAt(i))) left++;
        return left < 2 ? 0 : p;
    }

    /** The part of the letters of the text that come before character index cut (0..1). */
    static float letterRatio(String text, int cut) {
        int total = 0, before = 0;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i))) {
                total++;
                if (i < cut) before++;
            }
        }
        return total == 0 ? 0f : (float) before / (float) total;
    }

    /**
     * Returns the piece to start from for this text (0 = from the beginning).
     * If autoStartAfter is more than 0, the touch that reaches that number starts from the beginning.
     * The remembered place is used up: it is saved again if the speech is cut off again.
     */
    static synchronized Place take(String key, int count, int autoStartAfter) {
        long n = now();
        purgeExpired(n);
        Entry e = MAP.remove(key);
        if (e == null || e.count != count) return new Place(0, 0, 0f);
        long t = e.stopN != 0 ? e.stopN : n;
        int idx = firstUnplayed(e.end, t);
        if (idx < 0) return new Place(0, 0, 0f);           // it was played to the end: start again
        int touches = e.touches + 1;                 // how many times the reading has gone on
        int touchNumber = e.touches + 2;             // which touch of the text this is (the first reading is touch 1)
        if (autoStartAfter > 0 && touchNumber >= autoStartAfter) {
            DebugLog.add("auto start: touch " + touchNumber + " reached, reading from the beginning");
            return new Place(0, 0, 0f);
        }
        float frac = absFrac(localFrac(e.start, e.end, idx, t), idx, e.startIdx, e.baseFrac);
        return new Place(idx, touches, frac);
    }

    /**
     * Remembers the place of a text.
     * @param end   per piece, the time it finishes playing (-1 if it was never given to the player)
     * @param start per piece, the time it began playing (-1 if it was never given to the player)
     * @param startIdx the piece this reading began with, baseFrac how far into it (0 = at its start)
     * @param stopN when the speech was cut off, or 0 if it was not cut off while the service was working
     *              (the audio may still have been playing; the next request for the same text tells where)
     */
    static synchronized void save(String key, int count, long[] end, long[] start, long stopN, long windowMs, int touches,
                                  int startIdx, float baseFrac) {
        long n = now();
        purgeExpired(n);
        MAP.remove(key);
        long t = stopN != 0 ? stopN : n;
        int idx = firstUnplayed(end, t);
        if (idx < 0) return;
        float frac = absFrac(localFrac(start, end, idx, t), idx, startIdx, baseFrac);
        // hardly anything of the very first piece was heard: nothing to continue from
        if (stopN != 0 && idx == 0 && frac < MIN_HEARD_FRAC) return;
        long maxEnd = 0;
        for (long v : end) if (v > maxEnd) maxEnd = v;
        Entry e = new Entry();
        e.count = count;
        e.end = end;
        e.start = start;
        e.startIdx = startIdx;
        e.baseFrac = baseFrac;
        e.stopN = stopN;
        e.touches = touches;
        e.expireN = (stopN != 0 ? stopN : maxEnd) + windowMs * 1000000L;
        while (MAP.size() >= MAX_ENTRIES) {
            Iterator<Map.Entry<String, Entry>> it = MAP.entrySet().iterator();
            it.next();
            it.remove();
        }
        MAP.put(key, e);
        DebugLog.add(String.format(java.util.Locale.US, "continue reading: remembered place %d of %d (%.0f%% into it)",
                idx + 1, count, frac * 100f));
        schedulePurge();
    }

    /** Forgets everything. */
    static synchronized void clearAll() {
        MAP.clear();
    }

    private static void purgeExpired(long n) {
        Iterator<Map.Entry<String, Entry>> it = MAP.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expireN <= n) it.remove();
        }
    }

    private static synchronized void purgeNow() {
        purgeExpired(now());
        schedulePurge();
    }

    /** Makes sure the memory is really emptied when the time is over, even if nothing else happens. */
    private static void schedulePurge() {
        try {
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            handler.removeCallbacks(PURGE);
            if (MAP.isEmpty()) return;
            long first = Long.MAX_VALUE;
            for (Entry e : MAP.values()) if (e.expireN < first) first = e.expireN;
            long delayMs = Math.max(500L, (first - now()) / 1000000L + 500L);
            handler.postDelayed(PURGE, delayMs);
        } catch (Throwable ignored) { }
    }
}
