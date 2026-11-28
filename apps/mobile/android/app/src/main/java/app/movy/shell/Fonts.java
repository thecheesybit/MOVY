package app.movy.shell;

import android.content.res.AssetManager;
import android.graphics.Typeface;
import android.os.Build;
import android.util.SparseArray;

/**
 * The Movie Player design system's type: Geist for all UI, Geist Mono for timecodes. Both ship as variable fonts in
 * assets/fonts (SIL OFL, see Geist-OFL.txt); a weight is picked through the 'wght' axis. Android 7 (API 24-25) cannot
 * set a variation axis, so it falls back to the system sans in the nearest style.
 */
final class Fonts {
    private Fonts() {}

    static final int REGULAR = 400;
    static final int MEDIUM = 500;
    static final int SEMIBOLD = 600;
    static final int BOLD = 700;

    private static AssetManager assets;
    private static final SparseArray<Typeface> SANS = new SparseArray<>();
    private static final SparseArray<Typeface> MONO = new SparseArray<>();

    /** Called once from MainActivity before any view is built. */
    static void init(AssetManager a) {
        assets = a;
    }

    /** Geist at {@code weight} (100..900). */
    static Typeface sans(int weight) {
        return get(SANS, "fonts/Geist.ttf", weight, false);
    }

    /** Geist Mono at {@code weight}: timecodes and spec lines. */
    static Typeface mono(int weight) {
        return get(MONO, "fonts/GeistMono.ttf", weight, true);
    }

    /** Geist medium (600) when {@code strong}, else regular: what "sans-serif-medium" / "sans-serif" meant before. */
    static Typeface ui(boolean strong) {
        return sans(strong ? SEMIBOLD : REGULAR);
    }

    private static synchronized Typeface get(SparseArray<Typeface> cache, String path, int weight, boolean mono) {
        Typeface t = cache.get(weight);
        if (t != null) return t;
        t = load(path, weight);
        if (t == null) t = Typeface.create(mono ? "monospace" : weight >= SEMIBOLD ? "sans-serif-medium" : "sans-serif",
                weight >= BOLD ? Typeface.BOLD : Typeface.NORMAL);
        cache.put(weight, t);
        return t;
    }

    private static Typeface load(String path, int weight) {
        if (assets == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null;
        try {
            return new Typeface.Builder(assets, path).setFontVariationSettings("'wght' " + weight).setWeight(weight).build();
        } catch (RuntimeException e) {
            return null; // a missing or unreadable font file: the system font is used
        }
    }
}
