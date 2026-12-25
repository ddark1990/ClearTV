package com.goomero.cleartv.tv;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java Twitch IRCv3 message parser and bounded ring buffer for live TV chat.
 * Zero Android imports so it can be unit-tested directly on the JVM.
 */
public final class TwitchIrc {
    private TwitchIrc() {}

    /** Readable bright colors on dark TV backgrounds when a chatter has no custom color set. */
    private static final int[] DEFAULT_COLORS = {
            0xFFFF6B6B, 0xFF4ECDC4, 0xFFFFD93D, 0xFF6BCB77,
            0xFF4D96FF, 0xFFC77DFF, 0xFFFF9F1C, 0xFF2EC4B6,
            0xFFFF70A6, 0xFF70D6FF, 0xFFB5E48C, 0xFFF4A261
    };

    /** One native Twitch emote occurrence: {@code start} inclusive, {@code end} exclusive, UTF-16 offsets. */
    public static final class EmoteRef {
        public final String id;
        public final int start;
        public final int end;

        public EmoteRef(String id, int start, int end) {
            this.id = id;
            this.start = start;
            this.end = end;
        }
    }

    public static final class ChatMessage {
        public final String username;
        public final String displayName;
        public final int colorArgb;
        public final List<String> badges;
        public final String text;
        public final boolean isMod;
        public final boolean isVip;
        public final boolean isSub;
        public final boolean isBroadcaster;
        public final boolean isAction;
        /** Native Twitch emote occurrences from the {@code emotes=} tag, sorted, offsets into {@link #text}. */
        public final List<EmoteRef> emotes;
        /** Twitch numeric channel id from the {@code room-id=} tag, or "". */
        public final String roomId;

        public ChatMessage(String username, String displayName, int colorArgb, List<String> badges,
                           String text, boolean isMod, boolean isVip, boolean isSub,
                           boolean isBroadcaster, boolean isAction) {
            this(username, displayName, colorArgb, badges, text, isMod, isVip, isSub, isBroadcaster, isAction,
                    Collections.<EmoteRef>emptyList(), "");
        }

        public ChatMessage(String username, String displayName, int colorArgb, List<String> badges,
                           String text, boolean isMod, boolean isVip, boolean isSub,
                           boolean isBroadcaster, boolean isAction, List<EmoteRef> emotes, String roomId) {
            this.username = username;
            this.displayName = displayName;
            this.colorArgb = colorArgb;
            this.badges = badges;
            this.text = text;
            this.isMod = isMod;
            this.isVip = isVip;
            this.isSub = isSub;
            this.isBroadcaster = isBroadcaster;
            this.isAction = isAction;
            this.emotes = emotes == null ? Collections.<EmoteRef>emptyList() : emotes;
            this.roomId = roomId == null ? "" : roomId;
        }

        /** Short badge prefix string like "[MOD] [SUB]" or "" if none. */
        public String badgePrefix() {
            StringBuilder sb = new StringBuilder();
            if (isBroadcaster) sb.append("[LIVE] ");
            if (isMod) sb.append("[MOD] ");
            if (isVip) sb.append("[VIP] ");
            if (isSub) sb.append("[SUB] ");
            return sb.toString();
        }
    }

    /** If {@code line} is a Twitch IRC PING, returns the exact PONG response; otherwise null. */
    public static String pongFor(String rawLine) {
        if (rawLine == null) return null;
        String line = rawLine.trim();
        if (line.startsWith("PING")) {
            String arg = line.length() > 4 ? line.substring(4).trim() : ":tmi.twitch.tv";
            if (arg.isEmpty()) arg = ":tmi.twitch.tv";
            return "PONG " + arg;
        }
        return null;
    }

    /** Parses a Twitch IRCv3 PRIVMSG line into a {@link ChatMessage}, or null for non-chat lines. */
    public static ChatMessage parsePrivmsg(String rawLine) {
        if (rawLine == null || rawLine.isEmpty()) return null;
        String s = rawLine;
        while (!s.isEmpty() && (s.charAt(s.length() - 1) == '\r' || s.charAt(s.length() - 1) == '\n')) {
            s = s.substring(0, s.length() - 1);
        }
        while (!s.isEmpty() && s.charAt(0) == ' ') {
            s = s.substring(1);
        }
        Map<String, String> tags = Collections.emptyMap();
        int idx = 0;

        if (s.startsWith("@")) {
            int sp = s.indexOf(' ');
            if (sp < 0) return null;
            tags = parseTags(s.substring(1, sp));
            idx = sp + 1;
            while (idx < s.length() && s.charAt(idx) == ' ') idx++;
        }

        String prefix = "";
        if (idx < s.length() && s.charAt(idx) == ':') {
            int sp = s.indexOf(' ', idx);
            if (sp < 0) return null;
            prefix = s.substring(idx + 1, sp);
            idx = sp + 1;
            while (idx < s.length() && s.charAt(idx) == ' ') idx++;
        }

        if (!s.startsWith("PRIVMSG ", idx)) return null;
        int colon = s.indexOf(" :", idx);
        if (colon < 0) return null;
        String text = s.substring(colon + 2);
        if (text.isEmpty()) return null;

        boolean isAction = false;
        if (text.startsWith("\u0001ACTION ") && text.endsWith("\u0001") && text.length() > 9) {
            text = text.substring(8, text.length() - 1);
            isAction = true;
        }

        String username = "";
        int bang = prefix.indexOf('!');
        if (bang > 0) username = prefix.substring(0, bang).toLowerCase(Locale.ROOT);
        String displayName = tags.get("display-name");
        if (displayName == null || displayName.isEmpty()) displayName = username;
        if (username.isEmpty()) username = displayName.toLowerCase(Locale.ROOT);
        if (displayName.isEmpty()) return null;

        int color = parseColor(tags.get("color"), username);

        List<String> badges = new ArrayList<>();
        boolean isBroadcaster = false;
        boolean isMod = "1".equals(tags.get("mod"));
        boolean isVip = false;
        boolean isSub = "1".equals(tags.get("subscriber"));
        String badgeTag = tags.get("badges");
        if (badgeTag != null && !badgeTag.isEmpty()) {
            for (String part : badgeTag.split(",")) {
                int slash = part.indexOf('/');
                String name = (slash > 0 ? part.substring(0, slash) : part).trim().toLowerCase(Locale.ROOT);
                if (name.isEmpty()) continue;
                badges.add(name);
                if ("broadcaster".equals(name)) isBroadcaster = true;
                else if ("moderator".equals(name)) isMod = true;
                else if ("vip".equals(name)) isVip = true;
                else if ("subscriber".equals(name) || "founder".equals(name)) isSub = true;
            }
        }

        // Twitch emote indices count Unicode code points of the raw message body (ACTION wrapper included).
        int shift = isAction ? 8 : 0;
        List<EmoteRef> emotes = parseEmotes(tags.get("emotes"), text, shift);
        String roomId = tags.get("room-id");
        if (roomId == null) roomId = "";

        return new ChatMessage(username, displayName, color, badges, text, isMod, isVip, isSub, isBroadcaster, isAction,
                emotes, roomId.trim());
    }

    /**
     * Parses an IRCv3 {@code emotes=} tag such as {@code 25:0-4,12-16/1902:6-10}.
     * Returned ranges are sorted by start, clamped to {@code text}, converted from code-point indices to
     * UTF-16 offsets, and shifted left by {@code shift} code points (8 when an ACTION wrapper was removed).
     * Malformed pieces are skipped.
     */
    public static List<EmoteRef> parseEmotes(String tag, String text, int shift) {
        List<EmoteRef> out = new ArrayList<>();
        if (tag == null || tag.isEmpty() || text == null) return out;
        int cpLen = text.codePointCount(0, text.length());
        for (String group : tag.split("/")) {
            int colon = group.indexOf(':');
            if (colon <= 0) continue;
            String id = group.substring(0, colon).trim();
            if (id.isEmpty() || !id.matches("[A-Za-z0-9_]+")) continue;
            for (String range : group.substring(colon + 1).split(",")) {
                int dash = range.indexOf('-');
                if (dash <= 0) continue;
                try {
                    int a = Integer.parseInt(range.substring(0, dash).trim()) - shift;
                    int b = Integer.parseInt(range.substring(dash + 1).trim()) - shift;
                    if (a < 0 || b < a || b >= cpLen) continue;
                    int s16 = text.offsetByCodePoints(0, a);
                    int e16 = text.offsetByCodePoints(0, b + 1);
                    out.add(new EmoteRef(id, s16, e16));
                } catch (RuntimeException ignored) {
                    // malformed index
                }
            }
        }
        Collections.sort(out, new java.util.Comparator<EmoteRef>() {
            @Override public int compare(EmoteRef x, EmoteRef y) {
                return Integer.compare(x.start, y.start);
            }
        });
        // drop overlaps
        List<EmoteRef> clean = new ArrayList<>();
        int lastEnd = -1;
        for (EmoteRef r : out) {
            if (r.start < lastEnd) continue;
            clean.add(r);
            lastEnd = r.end;
        }
        return clean;
    }

    /**
     * Returns the {@code room-id=} tag of a ROOMSTATE or PRIVMSG line, or "" when absent.
     */
    public static String parseRoomId(String rawLine) {
        if (rawLine == null) return "";
        String s = rawLine.trim();
        if (!s.startsWith("@")) return "";
        int sp = s.indexOf(' ');
        if (sp < 0) return "";
        String rest = s.substring(sp + 1);
        boolean room = rest.contains(" ROOMSTATE ") || rest.startsWith("ROOMSTATE ")
                || rest.contains(" PRIVMSG ") || rest.startsWith("PRIVMSG ");
        if (!room) {
            // prefix form ":tmi.twitch.tv ROOMSTATE #chan"
            if (!(rest.contains("ROOMSTATE") || rest.contains("PRIVMSG"))) return "";
        }
        String id = parseTags(s.substring(1, sp)).get("room-id");
        if (id == null) return "";
        id = id.trim();
        return id.matches("[0-9]+") ? id : "";
    }

    public static Map<String, String> parseTags(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null || raw.isEmpty()) return map;
        for (String pair : raw.split(";")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq);
            String v = unescapeTag(pair.substring(eq + 1));
            map.put(k, v);
        }
        return map;
    }

    static String unescapeTag(String v) {
        if (v == null || v.indexOf('\\') < 0) return v == null ? "" : v;
        StringBuilder sb = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '\\' && i + 1 < v.length()) {
                char n = v.charAt(++i);
                switch (n) {
                    case 's': sb.append(' '); break;
                    case ':': sb.append(';'); break;
                    case '\\': sb.append('\\'); break;
                    case 'r': sb.append('\r'); break;
                    case 'n': sb.append('\n'); break;
                    default: sb.append(n); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public static int parseColor(String hex, String fallbackKey) {
        if (hex != null && hex.length() == 7 && hex.charAt(0) == '#') {
            try {
                int rgb = Integer.parseInt(hex.substring(1), 16);
                // Brighten very dark colors so usernames stay legible on dark TV chat background
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int luma = (r * 299 + g * 587 + b * 114) / 1000;
                if (luma < 85) {
                    r = Math.min(255, r + 95);
                    g = Math.min(255, g + 95);
                    b = Math.min(255, b + 95);
                    rgb = (r << 16) | (g << 8) | b;
                }
                return 0xFF000000 | rgb;
            } catch (NumberFormatException ignored) {
            }
        }
        int h = fallbackKey == null ? 0 : Math.abs(fallbackKey.hashCode());
        return DEFAULT_COLORS[h % DEFAULT_COLORS.length];
    }

    /** Thread-safe bounded ring buffer (default 80 messages) to cap memory on 1.8 GB TVs. */
    public static final class RingBuffer {
        private final int capacity;
        private final Deque<ChatMessage> deque;

        public RingBuffer(int capacity) {
            this.capacity = Math.max(1, capacity);
            this.deque = new ArrayDeque<>(this.capacity);
        }

        public synchronized void add(ChatMessage msg) {
            if (msg == null) return;
            while (deque.size() >= capacity) {
                deque.removeFirst();
            }
            deque.addLast(msg);
        }

        public synchronized int size() {
            return deque.size();
        }

        public synchronized List<ChatMessage> snapshot() {
            return new ArrayList<>(deque);
        }

        public synchronized void clear() {
            deque.clear();
        }
    }
}
