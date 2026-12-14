package com.wajeeh.swifttts;
import java.io.*; import java.util.*;

/** Symbols / pauses / pieces: the parts of the reading pipeline that do not need Android. */
public class PipelineTest {
    static int pass = 0, fail = 0;
    static void check(String n, boolean ok, String d) { if (ok) pass++; else { fail++; System.out.println("FAIL " + n + "  " + d); } }

    static boolean hasContent(String s) { for (int i = 0; i < s.length(); ) { int cp = s.codePointAt(i); if (Character.isLetterOrDigit(cp)) return true; i += Character.charCount(cp); } return false; }

    /** The same steps as SwitcherService.synthesize: sanitize, segment, apply the level to each run, cut into pieces. */
    static List<String> pieces(String text, int level, boolean readEmoji) {
        text = Symbols.sanitize(text, level);
        List<String> out = new ArrayList<>(); boolean first = true;
        boolean drop = level == Symbols.NONE && !readEmoji;
        for (ScriptRouter.Run run : ScriptRouter.segment(text, true, true, "ur", null, null, null)) {
            String rt = level > 0 ? Symbols.apply(run.text, level, run.lang, drop) : run.text;
            if (rt.isEmpty()) continue;
            for (String ct : first ? TextChunker.chunkFirst(rt, TextChunker.maxFor(level)) : TextChunker.chunk(rt, TextChunker.maxFor(level)))
                if (hasContent(ct)) { out.add(run.lang.code + ": " + ct); first = false; }
        }
        return out;
    }
    static boolean anyLang(List<String> p, String code) { for (String s : p) if (s.startsWith(code + ":")) return true; return false; }

    static File wav(short[] pcm, int rate) throws IOException {
        File f = File.createTempFile("tst", ".wav");
        try (DataOutputStream o = new DataOutputStream(new FileOutputStream(f))) {
            int len = pcm.length * 2;
            o.writeBytes("RIFF"); o.writeInt(Integer.reverseBytes(36 + len)); o.writeBytes("WAVEfmt ");
            o.writeInt(Integer.reverseBytes(16)); o.writeShort(Short.reverseBytes((short) 1)); o.writeShort(Short.reverseBytes((short) 1));
            o.writeInt(Integer.reverseBytes(rate)); o.writeInt(Integer.reverseBytes(rate * 2)); o.writeShort(Short.reverseBytes((short) 2)); o.writeShort(Short.reverseBytes((short) 16));
            o.writeBytes("data"); o.writeInt(Integer.reverseBytes(len));
            for (short s : pcm) o.writeShort(Short.reverseBytes(s));
        }
        return f;
    }
    static short[] signal(int rate, double[][] parts, long seed) {   // parts: {ms, amplitude(0..1), type 0=tone 1=noise}
        Random r = new Random(seed); int total = 0; for (double[] p : parts) total += (int) (p[0] * rate / 1000);
        short[] x = new short[total]; int pos = 0;
        for (double[] p : parts) { int n = (int) (p[0] * rate / 1000);
            for (int i = 0; i < n; i++) { double v = p[2] == 0 ? Math.sin(2 * Math.PI * 180 * i / rate) + 0.5 * Math.sin(2 * Math.PI * 900 * i / rate) : (r.nextDouble() * 2 - 1) * 1.6;
                x[pos++] = (short) (v * p[1] * 32767 / 1.5); } }
        return x;
    }
    static double seconds(byte[] pcm) { return pcm.length / 2.0 / Audio.OUT_RATE; }

    public static void main(String[] a) throws Exception {
        String urdu = "السلام علیکم! آج کا موسم بہت اچھا ہے، لیکن ہوا تیز ہے... ضروری نوٹ: قیمت 500 روپے ہے۔ کیا آپ آئیں گے؟ ہاں! یہ ٹھیک ہے۔";

        // ---- stray pieces: a symbol never goes to another voice ----
        for (int lv = 0; lv < 5; lv++) {
            List<String> p = pieces("hello ！ world 。 میں ٹھیک ہوں， شکریہ\u3000جی 5ª edition ‽ done", lv, false);
            check("no Chinese piece from full-width marks (level " + lv + ")", !anyLang(p, "zh"), "" + p);
        }
        List<String> p0 = pieces("آج موسم اچھا ہے！ کل بھی۔ \u3001 \u3002 ٹھیک", Symbols.ENGINE, false);
        check("one Urdu piece for Urdu with full-width marks", p0.size() == 1 && p0.get(0).startsWith("ur:"), "" + p0);

        // ---- the salawat sign keeps the sentence in one piece ----
        List<String> ps = pieces("فرمانِ مصطفیٰ \uFDFA کی شان بہت بلند ہے", Symbols.NONE, false);
        check("salawat sign: one Urdu piece", ps.size() == 1 && ps.get(0).startsWith("ur:") && ps.get(0).contains("صلی اللہ علیہ وسلم"), "" + ps);

        // ---- None: no punctuation at all reaches the engine, and the text is cut at spaces only when it is long ----
        List<String> pn = pieces(urdu, Symbols.NONE, false);
        boolean clean = true; for (String s : pn) for (char c : s.substring(3).toCharArray()) if (c == '.' || c == ',' || c == '!' || c == '?' || c == '\u06D4' || c == '\u060C' || c == '\u061F' || c == ':') clean = false;
        check("None: no punctuation left in any piece", clean, "" + pn);
        StringBuilder big = new StringBuilder(); while (big.length() < 3000) big.append(urdu).append(' ');
        List<String> bn = pieces(big.toString(), Symbols.NONE, false), be = pieces(big.toString(), Symbols.ENGINE, false);
        System.out.println("pieces for 3000 chars: None=" + bn.size() + "  Engine=" + be.size());
        check("None makes no more pieces than Engine", bn.size() <= be.size(), bn.size() + " vs " + be.size());
        int maxLen = 0; for (String s : bn) maxLen = Math.max(maxLen, s.length());
        check("None piece length limit respected", maxLen <= TextChunker.MAX_CHUNK_NONE + TextChunker.TINY_TAIL + 4, "" + maxLen);

        // ---- levels still differ ----
        String t = "قیمت: 5 روپے (ٹھیک) ہے";
        check("Some keeps a pause mark, None does not", Symbols.apply("ہاں، ٹھیک ہے۔", Symbols.SOME, Lang.UR).contains("،") || Symbols.apply("ہاں، ٹھیک ہے۔", Symbols.SOME, Lang.UR).contains(","), Symbols.apply("ہاں، ٹھیک ہے۔", Symbols.SOME, Lang.UR));
        check("None removes the mark", !Symbols.apply("ہاں، ٹھیک ہے۔", Symbols.NONE, Lang.UR).matches(".*[،۔,.].*"), Symbols.apply("ہاں، ٹھیک ہے۔", Symbols.NONE, Lang.UR));

        // ---- emoji ----
        check("None ignores emoji", !Symbols.apply("بہت اچھا ✅ ہے 😀", Symbols.NONE, Lang.UR, true).contains("✅") && !Symbols.apply("بہت اچھا ✅ ہے 😀", Symbols.NONE, Lang.UR, true).contains("😀"), "");
        check("None keeps emoji when Read emoji is on", Symbols.apply("اچھا 😀 ہے", Symbols.NONE, Lang.UR, false).contains("😀"), "");
        check("Engine never touches emoji", Symbols.apply("اچھا 😀 ہے", Symbols.ENGINE, Lang.UR, true).contains("😀"), "");
        check("keycap and heart with FE0F removed at None", !Symbols.apply("1\uFE0F\u20E3 \u2764\uFE0F ok", Symbols.NONE, Lang.EN, true).matches(".*[\uFE0F\u20E3\u2764].*"), Symbols.apply("1\uFE0F\u20E3 \u2764\uFE0F ok", Symbols.NONE, Lang.EN, true));
        check("row of equal emoji is one", Symbols.sanitize("بہت اچھا 😂😂😂😂😂😂 ہے", Symbols.ENGINE).split("😂", -1).length == 2, Symbols.sanitize("بہت اچھا 😂😂😂😂😂😂 ہے", Symbols.ENGINE));
        check("ZWJ in Urdu text survives None", Symbols.apply("ک\u200Dھ", Symbols.NONE, Lang.UR, true).contains("\u200D"), "");

        // ---- fold ----
        check("full-width digits and letters", Symbols.sanitize("ＡＢＣ １２３ ok yes", Symbols.ENGINE).startsWith("ABC 123"), Symbols.sanitize("ＡＢＣ １２３ ok yes", Symbols.ENGINE));
        check("circled digits are digits", Symbols.sanitize("① ② ⑩ ❶ ➀ item", Symbols.ENGINE).startsWith("1 2 10 1 1"), Symbols.sanitize("① ② ⑩ ❶ ➀ item", Symbols.ENGINE));
        check("celsius", Symbols.sanitize("25℃ garmi hai", Symbols.ENGINE).contains("25°C"), Symbols.sanitize("25℃ garmi hai", Symbols.ENGINE));
        check("every space becomes a space", !Symbols.sanitize("aa\u3000bb\u2007cc\u202Fdd\u00A0ee", Symbols.ENGINE).matches(".*[\u3000\u2007\u202F\u00A0].*"), "");
        check("private use icons removed", !Symbols.sanitize("\uE001 Settings \uF0A1 Back", Symbols.ENGINE).matches(".*[\uE000-\uF8FF].*"), "");
        check("ornate brackets and end of ayah removed", !Symbols.sanitize("﴾ آیت ﴿ ۝ ٹھیک", Symbols.ENGINE).matches(".*[\uFD3E\uFD3F\u06DD].*"), "");
        check("quran pause signs dropped at None only", !Symbols.apply("ٹھیک ۖ ہے ۚ", Symbols.NONE, Lang.UR, true).matches(".*[\u06D6-\u06DC].*")
                && Symbols.apply("ٹھیک ۖ ہے", Symbols.SOME, Lang.UR, true).contains("\u06D6"), "");
        check("short texts untouched (word navigation)", Symbols.sanitize("！", Symbols.NONE).equals("！"), "");

        // ---- pauses: per-level limit ----
        check("None pause limit 30..40 ms", Audio.maxPauseMsFor(1.17f, Symbols.NONE) == 40 && Audio.maxPauseMsFor(3.9f, Symbols.NONE) == 30, Audio.maxPauseMsFor(1.17f, Symbols.NONE) + "/" + Audio.maxPauseMsFor(3.9f, Symbols.NONE));
        check("other levels unchanged", Audio.maxPauseMsFor(1.17f, Symbols.SOME) == Audio.maxPauseMsFor(1.17f), "");

        // ---- pauses: real audio shapes ----
        int R = 22050;
        // speech, 600 ms pause with NOISE whose loudest sample is 1.6 % of the speech peak (a little above the old 1.2 % limit), speech
        short[] noisy = signal(R, new double[][]{{50, 0, 1}, {500, 0.6, 0}, {600, 0.009, 1}, {500, 0.6, 0}, {50, 0, 1}}, 1);
        short[] clean0 = signal(R, new double[][]{{50, 0, 1}, {500, 0.6, 0}, {600, 0.0, 1}, {500, 0.6, 0}, {50, 0, 1}}, 1);
        byte[] a1 = Audio.wavToPcm(wav(noisy, R), true, null, 60), a2 = Audio.wavToPcm(wav(clean0, R), true, null, 60);
        System.out.printf("pause with noise: %.3f s   pause digital silence: %.3f s   (speech alone 1.000 s)%n", seconds(a1), seconds(a2));
        check("a noisy 600 ms pause is shortened like a clean one", seconds(a1) < 1.12 && Math.abs(seconds(a1) - seconds(a2)) < 0.03, seconds(a1) + " vs " + seconds(a2));
        // soft fricative at 4 % of peak (between 2 % and the vowels) must NOT be cut
        short[] soft = signal(R, new double[][]{{30, 0, 1}, {300, 0.6, 0}, {200, 0.04, 1}, {300, 0.6, 0}, {30, 0, 1}}, 2);
        byte[] a3 = Audio.wavToPcm(wav(soft, R), true, null, 60);
        check("a soft sound (4 % of peak, 200 ms) is kept", seconds(a3) > 0.78, "" + seconds(a3));
        // a quiet tail that fades (1.5 %): treated as silence, edge trimmed
        short[] tail = signal(R, new double[][]{{300, 0.6, 0}, {400, 0.009, 1}}, 3);
        byte[] a4 = Audio.wavToPcm(wav(tail, R), true, null, 60);
        check("noise after the speech is trimmed", seconds(a4) < 0.36, "" + seconds(a4));
        // continuous speech without pauses is not shortened
        short[] cont = signal(R, new double[][]{{1500, 0.5, 0}}, 4);
        check("continuous sound untouched", seconds(Audio.wavToPcm(wav(cont, R), true, null, 40)) > 1.45, "");

        System.out.println("PASS " + pass + "  FAIL " + fail);
        System.exit(fail == 0 ? 0 : 1);
    }
}
