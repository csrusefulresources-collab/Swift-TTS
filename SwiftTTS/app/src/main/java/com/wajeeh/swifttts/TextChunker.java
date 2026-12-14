package com.wajeeh.swifttts;

import java.util.ArrayList;
import java.util.List;

/**
 * Cuts the text of one language into pieces for the engines (pure code, no Android: it is tested on a normal JVM).
 * The first piece is short so the first words are heard sooner; the rest are long, so there are few engine calls and few joints.
 */
final class TextChunker {
    private TextChunker() { }

    static final int FIRST_CHUNK = 100;       // the first piece of a text is short, so the first words are heard sooner
    static final int SECOND_CHUNK = 200;      // the second piece is medium; the rest are MAX_CHUNK
    static final int MAX_CHUNK = 320;         // characters per piece
    static final int MAX_CHUNK_NONE = 400;    // at "None" there is no punctuation to stop at: longer pieces, fewer joints
    static final int TINY_TAIL = 60;          // a leftover shorter than this is joined to the piece before it

    /** The longest piece for a Punctuation and Symbols level. */
    static int maxFor(int symLevel) {
        return symLevel == Symbols.NONE ? MAX_CHUNK_NONE : MAX_CHUNK;
    }

    /** Where to cut `rest` so that the first part is at most `max` characters: sentence end, else clause end, else a space. */
    static int cutPoint(String rest, int max) {
        int cut = -1;
        for (int i = max - 1; i >= max / 3; i--) {
            char c = rest.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '\n' || c == '\u06D4' || c == '\u061F'
                    || c == '\u0964' || c == '\u0965' || c == '\u3002' || c == '\uFF01' || c == '\uFF1F') {
                cut = i + 1;
                break;
            }
        }
        if (cut < 0) {
            for (int i = max - 1; i >= max / 3; i--) {
                char c = rest.charAt(i);
                if (c == ',' || c == ';' || c == ':' || c == '\u060C' || c == '\u061B'
                        || c == '\uFF0C' || c == '\u3001' || c == '\uFF1B') {
                    cut = i + 1;
                    break;
                }
            }
        }
        if (cut < 0) {
            for (int i = max - 1; i >= max / 3; i--) {
                if (Character.isWhitespace(rest.charAt(i))) { cut = i + 1; break; }
            }
        }
        if (cut < 0) cut = max;
        // never split a surrogate pair
        if (cut < rest.length() && Character.isLowSurrogate(rest.charAt(cut))) cut++;
        return cut;
    }

    /** Like chunk(), but the first piece is at most FIRST_CHUNK and the second at most SECOND_CHUNK characters. */
    static List<String> chunkFirst(String s, int max) {
        List<String> out = new ArrayList<>();
        String rest = s;
        int[] limits = {FIRST_CHUNK, SECOND_CHUNK};
        for (int k = 0; k < limits.length && rest.length() > limits[k] + TINY_TAIL; k++) {
            int cut = cutPoint(rest, limits[k]);
            out.add(rest.substring(0, cut));
            rest = rest.substring(cut);
        }
        out.addAll(chunk(rest, max));
        return out;
    }

    /** Splits long text at sentence/clause ends so the first words are spoken sooner. */
    static List<String> chunk(String s, int max) {
        List<String> out = new ArrayList<>();
        String rest = s;
        while (rest.length() > max) {
            int cut = cutPoint(rest, max);
            out.add(rest.substring(0, cut));
            rest = rest.substring(cut);
        }
        if (!rest.isEmpty()) {
            // A very short leftover is joined to the piece before it (same language), so no tiny piece is sent to an
            // engine on its own: tiny pieces are the ones whose first and last letters get clipped.
            int n = out.size();
            if (n > 0 && rest.length() < TINY_TAIL && out.get(n - 1).length() + rest.length() <= max + TINY_TAIL) {
                out.set(n - 1, out.get(n - 1) + rest);
            } else {
                out.add(rest);
            }
        }
        return out;
    }
}
