package com.pydm.app;

import java.util.*;

/**
 * Chooses which YouTube result really is the wanted song.
 * - live / cover / remix / karaoke versions, compilations and other singers' songs are refused;
 * - a result of the right length comes first; a result of ANOTHER length (video intro, radio edit …)
 *   is still accepted when it is clearly the same song - the caller then takes its length as the true one.
 * All texts arrive already normalised (normText). Plain Java (no Android classes).
 */
public final class MusicMatch {
    private MusicMatch() { }

    public static final class Cand {
        public final String url, title, channel;
        public final int duration;      // seconds, 0 = unknown
        public final long views;
        public Cand(String url, String normTitle, String normChannel, int duration, long views) {
            this.url = url;
            this.title = normTitle;
            this.channel = normChannel;
            this.duration = duration;
            this.views = views;
        }
    }

    public static final class Pick {
        public final Cand cand;
        public final boolean exact;     // length agrees with the catalogue
        public final double score;
        Pick(Cand cand, boolean exact, double score) { this.cand = cand; this.exact = exact; this.score = score; }
    }

    private static final String[] VERSIONS = {
            "live", "cover", "remix", "karaoke", "instrumental", "slowed", "reverb", "nightcore", "8d", "concert",
            "sped up", "acoustic", "unplugged", "demo", "reaction", "mashup",
            "ریمیکس", "کارائوکه", "اجرای زنده", "کنسرت", "کاور", "بازخوانی", "بی کلام"};
    private static final String[] COMPILATIONS = {
            "megamix", "nonstop", "non stop", "full album", "compilation", "playlist", "best of", "greatest hits",
            "collection", "tutorial", "گلچین", "مجموعه", "بهترین ها", "فول البوم"};
    /** Words that say nothing about WHICH song it is. */
    private static final Set<String> NOISE = new HashSet<>(Arrays.asList(
            "official", "video", "audio", "lyrics", "lyric", "hd", "hq", "4k", "music", "clip", "topic", "ft", "feat",
            "featuring", "remastered", "remaster", "version", "full", "song", "single", "mv", "visualizer", "clean",
            "explicit", "new", "vevo", "the", "a", "of", "by", "and", "with",
            "اهنگ", "آهنگ", "ویدیو", "ویدئو", "کلیپ", "رسمی", "جدید", "با", "متن", "موزیک", "من", "از"));

    public static int tolerance(int expected) { return Math.max(7, expected * 4 / 100); }

    public static boolean durationOk(int expected, int actual) {
        return expected <= 0 || actual <= 0 || Math.abs(expected - actual) <= tolerance(expected);
    }

    /** Far too short / long to be the same recording (a clip, a mix …). */
    public static boolean plausibleLength(int expected, int actual) {
        if (expected <= 0 || actual <= 0) return true;
        return actual >= Math.min(30, expected * 0.6) && actual >= expected * 0.6 && actual <= expected * 1.7;
    }

    private static boolean word(String text, String w) { return (" " + text + " ").contains(" " + w + " "); }

    private static boolean persian(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) >= '\u0600' && s.charAt(i) <= '\u06FF') return true;
        return false;
    }

    private static boolean year(String t) { return t.length() == 4 && t.chars().allMatch(Character::isDigit); }

    /** True when the candidate is a version (live, cover …) the wanted title did not ask for. */
    public static boolean wrongVersion(String wantedFull, String candidate) {
        for (String v : VERSIONS) if (word(candidate, v) && !word(wantedFull, v)) return true;
        return false;
    }

    /** Words of the candidate title that belong neither to the wanted title, the singer nor to the noise. */
    private static int extraWords(String title, String wantedFull, List<String> artists) {
        Set<String> known = new HashSet<>(Arrays.asList(wantedFull.split(" ")));
        for (String a : artists) known.addAll(Arrays.asList(a.split(" ")));
        int extra = 0;
        for (String t : title.split(" ")) {
            if (t.isEmpty() || known.contains(t) || NOISE.contains(t) || year(t)) continue;
            extra++;
        }
        return extra;
    }

    /**
     * @param wantedKey    title without "(feat …)" / "(Remastered)" parts
     * @param wantedFull   the whole title
     * @param originalOnly refuse live / cover / remix versions (otherwise they are only ranked lower)
     * @return acceptable results: the right length first, then the others; best first inside each group
     */
    public static List<Pick> rank(List<Cand> in, String wantedKey, String wantedFull, List<String> artists,
                                  int expected, boolean originalOnly) {
        List<Pick> out = new ArrayList<>();
        String[] tokens = wantedKey.trim().isEmpty() ? new String[0] : wantedKey.trim().split(" ");
        for (int pos = 0; pos < in.size(); pos++) {
            Cand c = in.get(pos);
            if (c.title.isEmpty()) continue;
            boolean compilation = false;
            for (String w : COMPILATIONS) if (word(c.title, w) && !word(wantedFull, w)) compilation = true;
            if (compilation) continue;

            String text = (c.title + " " + c.channel).trim();
            int hit = 0;
            for (String t : tokens) if (word(text, t)) hit++;
            double ratio = tokens.length == 0 ? 0 : (double) hit / tokens.length;

            String compact = text.replace(" ", "");
            boolean artist = false, comparable = false;
            for (String a : artists) {
                if (a.isEmpty()) continue;
                if (compact.contains(a.replace(" ", ""))) artist = true;
                if (persian(a) == persian(text)) comparable = true;
            }
            boolean crossTitle = persian(wantedKey) != persian(c.title);
            boolean topic = word(c.channel, "topic");
            boolean version = wrongVersion(wantedFull, c.title);
            boolean known = expected > 0 && c.duration > 0;
            int diff = known ? Math.abs(expected - c.duration) : -1;
            boolean exact = known ? durationOk(expected, c.duration) : false;
            int extra = crossTitle ? 0 : extraWords(c.title, wantedFull, artists);

            if (known && !plausibleLength(expected, c.duration)) continue;
            if (originalOnly) {
                if (version) continue;
                if (!artist && comparable) continue;                 // another singer with the same song name = a cover
                if (ratio < 0.5) {
                    // Persian <-> Latin spelling cannot be compared: only a top result with other proof
                    boolean proof = (known && diff <= 3) || topic || artist;
                    if (!(crossTitle && proof && pos < 5)) continue;
                }
                if (extra > (tokens.length <= 2 ? 2 : 3)) continue;     // a different, longer title
                if (tokens.length <= 2 && extra == 2 && !(exact && artist)) continue;
            } else if (ratio == 0 && !artist && !crossTitle) continue;

            double s = 4 * ratio + (artist ? 3 : 0) - pos * 0.1 - 1.2 * extra;
            if (known) s += exact ? (diff <= 3 ? 3 : 2) : -Math.min(3.0, 3.0 * diff / expected);
            if (version) s -= 4;
            if (topic) s += 1.5;
            if (word(c.title, "official") || word(c.title, "رسمی")) s += 0.5;
            s += Math.min(1.5, Math.log10(c.views + 1.0) / 5);
            out.add(new Pick(c, exact, s));
        }
        out.sort((a, b) -> a.exact != b.exact ? (a.exact ? -1 : 1) : Double.compare(b.score, a.score));
        return out;
    }
}
