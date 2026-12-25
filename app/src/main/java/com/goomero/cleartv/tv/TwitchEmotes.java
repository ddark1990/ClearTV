package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java third-party emote maps (7TV and BetterTTV) and word-boundary token matching for Twitch chat.
 * Native Twitch emote ranges from the IRCv3 {@code emotes=} tag always win: a token overlapping one is never
 * replaced by a 7TV/BTTV emote. Zero Android imports so it can be unit-tested on the JVM.
 */
public final class TwitchEmotes {
    private TwitchEmotes() {}

    public static final String TWITCH = "twitch";
    public static final String SEVENTV = "7tv";
    public static final String BTTV = "bttv";

    /** A drawable piece of a chat message: plain text, or an emote image with its text fallback. */
    public static final class Segment {
        public final String text;
        /** {@link #TWITCH}, {@link #SEVENTV}, {@link #BTTV}, or null for plain text. */
        public final String provider;
        public final String url;

        Segment(String text, String provider, String url) {
            this.text = text;
            this.provider = provider;
            this.url = url;
        }

        public boolean isEmote() {
            return url != null;
        }
    }

    public static String twitchEmoteUrl(String id) {
        return "https://static-cdn.jtvnw.net/emoticons/v2/" + id + "/static/dark/2.0";
    }

    /** Static 2x WebP; Android's BitmapFactory decodes WebP since API 14. 7TV serves no PNG. */
    public static String sevenTvUrl(String id) {
        return "https://cdn.7tv.app/emote/" + id + "/2x_static.webp";
    }

    public static String bttvUrl(String id) {
        return "https://cdn.betterttv.net/emote/" + id + "/2x.png";
    }

    /** 7TV emote set JSON ({@code /v3/emote-sets/global} or {@code emote_set} of {@code /v3/users/twitch/<id>}). */
    public static Map<String, String> parseSevenTv(String json) {
        Map<String, String> out = new HashMap<>();
        Map<String, Object> root = TwitchData.asObj(TwitchData.parseJson(json));
        if (root == null) return out;
        List<Object> emotes = TwitchData.asList(root.get("emotes"));
        if (emotes == null) {
            Map<String, Object> set = TwitchData.asObj(root.get("emote_set"));
            if (set != null) emotes = TwitchData.asList(set.get("emotes"));
        }
        if (emotes == null) return out;
        for (Object o : emotes) {
            Map<String, Object> e = TwitchData.asObj(o);
            if (e == null) continue;
            String name = TwitchData.str(e, "name");
            String id = TwitchData.str(e, "id");
            if (id.isEmpty()) {
                Map<String, Object> data = TwitchData.asObj(e.get("data"));
                id = TwitchData.str(data, "id");
            }
            if (name.isEmpty() || id.isEmpty()) continue;
            out.put(name, sevenTvUrl(id));
        }
        return out;
    }

    /** BTTV JSON: a bare array (global) or an object with {@code channelEmotes} and {@code sharedEmotes}. */
    public static Map<String, String> parseBttv(String json) {
        Map<String, String> out = new HashMap<>();
        Object root = TwitchData.parseJson(json);
        List<Object> arr = TwitchData.asList(root);
        if (arr != null) {
            addBttv(out, arr);
            return out;
        }
        Map<String, Object> obj = TwitchData.asObj(root);
        if (obj == null) return out;
        addBttv(out, TwitchData.asList(obj.get("sharedEmotes")));
        addBttv(out, TwitchData.asList(obj.get("channelEmotes")));
        return out;
    }

    private static void addBttv(Map<String, String> out, List<Object> arr) {
        if (arr == null) return;
        for (Object o : arr) {
            Map<String, Object> e = TwitchData.asObj(o);
            if (e == null) continue;
            String code = TwitchData.str(e, "code");
            String id = TwitchData.str(e, "id");
            if (code.isEmpty() || id.isEmpty()) continue;
            out.put(code, bttvUrl(id));
        }
    }

    /**
     * Splits {@code text} into plain-text and emote segments.
     * Native ranges are applied first. Remaining whitespace-delimited tokens that exactly equal a third-party
     * code become emotes; channel codes win over global codes.
     */
    public static List<Segment> segment(String text, List<TwitchIrc.EmoteRef> nativeEmotes,
                                        Map<String, String> channelThirdParty, Map<String, String> globalThirdParty) {
        List<Segment> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        List<TwitchIrc.EmoteRef> natives = nativeEmotes == null
                ? Collections.<TwitchIrc.EmoteRef>emptyList() : nativeEmotes;
        int pos = 0;
        for (TwitchIrc.EmoteRef r : natives) {
            if (r.start < pos || r.end > text.length() || r.start >= r.end) continue;
            if (r.start > pos) addThirdParty(out, text, pos, r.start, channelThirdParty, globalThirdParty);
            out.add(new Segment(text.substring(r.start, r.end), TWITCH, twitchEmoteUrl(r.id)));
            pos = r.end;
        }
        if (pos < text.length()) addThirdParty(out, text, pos, text.length(), channelThirdParty, globalThirdParty);
        return out;
    }

    private static void addThirdParty(List<Segment> out, String text, int from, int to,
                                      Map<String, String> channel, Map<String, String> global) {
        boolean any = (channel != null && !channel.isEmpty()) || (global != null && !global.isEmpty());
        if (!any) {
            appendText(out, text.substring(from, to));
            return;
        }
        int i = from;
        while (i < to) {
            // whitespace run
            int ws = i;
            while (ws < to && Character.isWhitespace(text.charAt(ws))) ws++;
            if (ws > i) appendText(out, text.substring(i, ws));
            i = ws;
            if (i >= to) break;
            int end = i;
            while (end < to && !Character.isWhitespace(text.charAt(end))) end++;
            String token = text.substring(i, end);
            String url = channel == null ? null : channel.get(token);
            String provider = SEVENTV;
            if (url == null && global != null) url = global.get(token);
            if (url != null) {
                provider = url.contains("betterttv") ? BTTV : SEVENTV;
                out.add(new Segment(token, provider, url));
            } else {
                appendText(out, token);
            }
            i = end;
        }
    }

    private static void appendText(List<Segment> out, String s) {
        if (s.isEmpty()) return;
        if (!out.isEmpty()) {
            Segment last = out.get(out.size() - 1);
            if (!last.isEmote()) {
                out.set(out.size() - 1, new Segment(last.text + s, null, null));
                return;
            }
        }
        out.add(new Segment(s, null, null));
    }
}
