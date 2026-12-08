package com.pydm.app;

import java.util.*;

/**
 * Chooses which YouTube result really is the wanted song: the length must match the catalogue, and
 * live / cover / remix versions are refused. All texts arrive already normalised (normText).
 * Plain Java (no Android classes).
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

    private static final String[] VERSIONS = {
            "live", "cover", "remix", "karaoke", "instrumental", "slowed", "reverb", "nightcore", "8d", "concert",
            "sped up", "acoustic", "unplugged", "demo", "reaction", "mashup",
            "ریمیکس", "کارائوکه", "اجرای زنده", "کنسرت", "کاور", "بازخوانی", "بی کلام"};
    private static final String[] COMPILATIONS = {
            "megamix", "nonstop", "non stop", "full album", "compilation", "playlist", "best of", "greatest hits",
            "collection", "tutorial", "گلچین", "مجموعه", "بهترین ها", "فول البوم"};

    public static int tolerance(int expected) { return Math.max(7, expected * 4 / 100); }

    public static boolean durationOk(int expected, int actual) {
        return expected <= 0 || actual <= 0 || Math.abs(expected - actual) <= tolerance(expected);
    }

    private static boolean word(String text, String w) { return (" " + text + " ").contains(" " + w + " "); }

    private static boolean persian(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) >= '\u0600' && s.charAt(i) <= '\u06FF') return true;
        return false;
    }

    /** True when the candidate is a version (live, cover …) the wanted title did not ask for. */
    public static boolean wrongVersion(String wantedFull, String candidate) {
        for (String v : VERSIONS) if (word(candidate, v) && !word(wantedFull, v)) return true;
        return false;
    }

    /**
     * @param wantedKey  title without "(feat …)" / "(Remastered)" parts
     * @param wantedFull the whole title
     * @param strict     refuse wrong length / version / artist instead of only ranking them lower
     * @return acceptable candidates, best first
     */
    public static List<Cand> rank(List<Cand> in, String wantedKey, String wantedFull, List<String> artists,
                                  int expected, boolean strict) {
        final Map<Cand, Double> score = new HashMap<>();
        List<Cand> out = new ArrayList<>();
        String[] tokens = wantedKey.trim().split(" ");
        for (int pos = 0; pos < in.size(); pos++) {
            Cand c = in.get(pos);
            if (c.title.isEmpty()) continue;
            boolean compilation = false;
            for (String w : COMPILATIONS) if (word(c.title, w) && !word(wantedFull, w)) compilation = true;
            if (compilation) continue;

            String text = (c.title + " " + c.channel).trim();
            int hit = 0;
            for (String t : tokens) if (word(text, t)) hit++;
            double titleRatio = wantedKey.isEmpty() ? 0 : (double) hit / tokens.length;

            String compact = text.replace(" ", "");
            boolean artist = false, comparable = false;
            for (String a : artists) {
                if (a.isEmpty()) continue;
                if (compact.contains(a.replace(" ", ""))) artist = true;
                if (persian(a) == persian(text)) comparable = true;
            }
            boolean crossTitle = persian(wantedKey) != persian(c.title);
            boolean version = wrongVersion(wantedFull, c.title);
            int diff = (expected > 0 && c.duration > 0) ? Math.abs(expected - c.duration) : -1;

            if (strict) {
                if (version || !durationOk(expected, c.duration)) continue;
                // another singer with a song of the same name is a cover
                if (!artist && comparable) continue;
                if (titleRatio < 0.5) {
                    // Persian <-> Latin spelling cannot be compared: trust only a top result of exactly this length
                    if (!(crossTitle && diff >= 0 && diff <= 3 && pos < 5)) continue;
                }
            } else if (titleRatio == 0 && !artist && !crossTitle) continue;

            double s = 4 * titleRatio + (artist ? 3 : 0) - pos * 0.1;
            if (diff >= 0) s += diff <= 3 ? 3 : diff <= tolerance(expected) ? 2 : -3;
            if (version) s -= 4;
            if (word(c.channel, "topic")) s += 1.5;
            if (word(c.title, "official") || word(c.title, "رسمی")) s += 0.5;
            s += Math.min(1.5, Math.log10(c.views + 1.0) / 5);
            score.put(c, s);
            out.add(c);
        }
        out.sort((a, b) -> Double.compare(score.get(b), score.get(a)));
        return out;
    }
}
