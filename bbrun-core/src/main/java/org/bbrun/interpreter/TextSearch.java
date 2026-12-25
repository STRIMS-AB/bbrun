package org.bbrun.interpreter;

/**
 * Finds one text in others, in a time that grows with their lengths and not with their product, and
 * stops when the script is stopped. {@code String.indexOf} tries a long text again at every
 * character of one that nearly holds it: a million characters in three million took it minutes.
 */
final class TextSearch {

    /** A text this short, or a search this small, is {@code String.indexOf}'s: it is faster there. */
    private static final int SHORT = 32;
    private static final long SMALL = 1 << 22;

    private final Interpreter in;
    private final String what;
    /** For each part from the start of {@code what}, how much of its end is a start of {@code what} too; made when needed. */
    private int[] again;

    TextSearch(Interpreter in, String what) {
        this.in = in;
        this.what = what;
    }

    /** Where {@code what} stands in {@code text} from {@code from} on; -1 when it does not. */
    int next(String text, int from) {
        if (what.length() <= SHORT || (long) text.length() * what.length() <= SMALL) return text.indexOf(what, from);
        if (what.length() > text.length() - from) return -1;
        if (again == null) again = again();
        int found = 0;
        for (int i = from; i < text.length(); i++) {
            if ((i & 0xFFFF) == 0) in.checkCancelled();
            char c = text.charAt(i);
            while (found > 0 && c != what.charAt(found)) found = again[found - 1];
            if (c == what.charAt(found)) found++;
            if (found == what.length()) return i - found + 1;
        }
        return -1;
    }

    private int[] again() {
        in.reserve(4L * what.length());
        int[] again = new int[what.length()];
        int same = 0;
        for (int i = 1; i < again.length; i++) {
            if ((i & 0xFFFF) == 0) in.checkCancelled();
            char c = what.charAt(i);
            while (same > 0 && c != what.charAt(same)) same = again[same - 1];
            if (c == what.charAt(same)) same++;
            again[i] = same;
        }
        return again;
    }
}
