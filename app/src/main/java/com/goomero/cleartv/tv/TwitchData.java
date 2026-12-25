package com.goomero.cleartv.tv;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java parsers and helpers for Twitch device-code OAuth, token lifecycle,
 * authenticated GQL responses (currentUser, followedLiveUsers, VODs, Clips),
 * playback URL builders, and auth-vs-adblock routing. Zero Android imports.
 */
public final class TwitchData {
    private TwitchData() {}

    /** Refresh tokens when within 5 minutes of expiry. */
    public static final long REFRESH_MARGIN_MS = 5 * 60 * 1000L;

    // ----------------------------------------------------------------------------- OAuth models

    public static final class DeviceCode {
        public final String deviceCode;
        public final String userCode;
        public final String verificationUri;
        public final int expiresInSec;
        public final int intervalSec;

        public DeviceCode(String deviceCode, String userCode, String verificationUri, int expiresInSec, int intervalSec) {
            this.deviceCode = deviceCode;
            this.userCode = userCode;
            this.verificationUri = verificationUri;
            this.expiresInSec = expiresInSec;
            this.intervalSec = Math.max(2, intervalSec);
        }
    }

    public static final class TokenResponse {
        public final String accessToken;
        public final String refreshToken;
        public final int expiresInSec;
        public final boolean pending;
        public final boolean slowDown;
        public final boolean expired;
        public final String errorMessage;

        public TokenResponse(String accessToken, String refreshToken, int expiresInSec,
                             boolean pending, boolean slowDown, boolean expired, String errorMessage) {
            this.accessToken = accessToken == null ? "" : accessToken;
            this.refreshToken = refreshToken == null ? "" : refreshToken;
            this.expiresInSec = expiresInSec;
            this.pending = pending;
            this.slowDown = slowDown;
            this.expired = expired;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
        }

        public boolean isSuccess() {
            return !accessToken.isEmpty() && !pending && !expired && errorMessage.isEmpty();
        }
    }

    public static final class UserProfile {
        public final String id;
        public final String login;
        public final String displayName;
        public final String avatar;

        public UserProfile(String id, String login, String displayName, String avatar) {
            this.id = id;
            this.login = login;
            this.displayName = displayName;
            this.avatar = avatar;
        }
    }

    public static final class StreamInfo {
        public final String userId;
        public final String login;
        public final String displayName;
        public final String title;
        public final String gameName;
        public final String thumbnail;
        public final int viewers;

        public StreamInfo(String userId, String login, String displayName, String title,
                          String gameName, String thumbnail, int viewers) {
            this.userId = userId;
            this.login = login;
            this.displayName = displayName;
            this.title = title;
            this.gameName = gameName;
            this.thumbnail = thumbnail;
            this.viewers = viewers;
        }
    }

    public static final class VodInfo {
        public final String id;
        public final String login;
        public final String displayName;
        public final String title;
        public final String gameName;
        public final String thumbnail;
        public final String publishedAt;
        public final int lengthSeconds;
        public final int viewCount;

        public VodInfo(String id, String login, String displayName, String title, String gameName,
                       String thumbnail, String publishedAt, int lengthSeconds, int viewCount) {
            this.id = id;
            this.login = login;
            this.displayName = displayName;
            this.title = title;
            this.gameName = gameName;
            this.thumbnail = thumbnail;
            this.publishedAt = publishedAt;
            this.lengthSeconds = lengthSeconds;
            this.viewCount = viewCount;
        }
    }

    public static final class ClipInfo {
        public final String id;
        public final String slug;
        public final String login;
        public final String displayName;
        public final String title;
        public final String gameName;
        public final String thumbnail;
        public final String createdAt;
        public final int durationSeconds;
        public final int viewCount;
        public final String bestSourceUrl;

        public ClipInfo(String id, String slug, String login, String displayName, String title,
                        String gameName, String thumbnail, String createdAt, int durationSeconds,
                        int viewCount, String bestSourceUrl) {
            this.id = id;
            this.slug = slug;
            this.login = login;
            this.displayName = displayName;
            this.title = title;
            this.gameName = gameName;
            this.thumbnail = thumbnail;
            this.createdAt = createdAt;
            this.durationSeconds = durationSeconds;
            this.viewCount = viewCount;
            this.bestSourceUrl = bestSourceUrl;
        }
    }

    // ----------------------------------------------------------------------------- OAuth parsers

    public static DeviceCode parseDeviceCode(String json) {
        Map<String, Object> m = asObj(parseJson(json));
        if (m == null) return null;
        String dc = str(m, "device_code");
        String uc = str(m, "user_code");
        String uri = str(m, "verification_uri");
        if (dc.isEmpty() || uc.isEmpty()) return null;
        if (uri.isEmpty()) uri = "https://www.twitch.tv/activate";
        int exp = num(m, "expires_in", 1800);
        int iv = num(m, "interval", 5);
        return new DeviceCode(dc, uc, uri, exp, iv);
    }

    public static TokenResponse parseTokenResponse(int httpStatus, String json) {
        Map<String, Object> m = asObj(parseJson(json));
        if (m == null) {
            return new TokenResponse("", "", 0, false, false, false, "HTTP " + httpStatus);
        }
        String access = str(m, "access_token");
        if (!access.isEmpty() && httpStatus >= 200 && httpStatus < 300) {
            return new TokenResponse(access, str(m, "refresh_token"), num(m, "expires_in", 14400),
                    false, false, false, "");
        }
        String msg = nonEmpty(str(m, "message"), str(m, "error"));
        String low = msg.toLowerCase(Locale.ROOT);
        if (low.contains("authorization_pending") || low.contains("pending")) {
            return new TokenResponse("", "", 0, true, false, false, "");
        }
        if (low.contains("slow_down")) {
            return new TokenResponse("", "", 0, true, true, false, "");
        }
        if (low.contains("expired") || low.contains("invalid device code")) {
            return new TokenResponse("", "", 0, false, false, true, msg);
        }
        return new TokenResponse("", "", 0, false, false, false, msg.isEmpty() ? ("HTTP " + httpStatus) : msg);
    }

    /** True when the stored access token is missing or within {@link #REFRESH_MARGIN_MS} of expiry. */
    public static boolean needsRefresh(String accessToken, long expiresAtMs, long nowMs) {
        if (accessToken == null || accessToken.isEmpty()) return true;
        if (expiresAtMs <= 0) return false;
        return nowMs >= (expiresAtMs - REFRESH_MARGIN_MS);
    }

    /**
     * Auth routing policy for {@link TwitchAdBlockProxy}:
     * - Main stream (site@web): send user OAuth token when signed in (unlocks sub-only & Turbo/sub ad-free).
     * - Backup ad-bypass candidates (site@ps4, embed@web, etc.): stay anonymous on public channels so
     *   ad-blocking never regresses when signed in; only send OAuth on sub-only streams.
     */
    public static boolean shouldUseAuthForPlayback(boolean hasAuthToken, boolean isBackupCandidate, boolean isSubOnly) {
        if (!hasAuthToken) return false;
        if (!isBackupCandidate) return true;
        return isSubOnly;
    }

    /** True when a GQL PlaybackAccessToken JSON indicates a subscriber-only / restricted stream. */
    public static boolean isSubOnlyTokenValue(String tokenValueJson) {
        if (tokenValueJson == null || tokenValueJson.isEmpty()) return false;
        String low = tokenValueJson.toLowerCase(Locale.ROOT);
        return low.contains("subscriber_only") || low.contains("sub_only")
                || (low.contains("\"forbidden\":true") && low.contains("sub"));
    }

    // ----------------------------------------------------------------------------- GQL parsers

    public static UserProfile parseCurrentUser(String gqlJson) {
        Map<String, Object> root = asObj(parseJson(gqlJson));
        Map<String, Object> data = root == null ? null : asObj(root.get("data"));
        Map<String, Object> u = data == null ? null : asObj(data.get("currentUser"));
        if (u == null) return null;
        String login = str(u, "login").toLowerCase(Locale.ROOT);
        if (login.isEmpty()) return null;
        return new UserProfile(str(u, "id"), login, nonEmpty(str(u, "displayName"), login), str(u, "profileImageURL"));
    }

    public static List<StreamInfo> parseFollowedLive(String gqlJson) {
        List<StreamInfo> out = new ArrayList<>();
        Map<String, Object> root = asObj(parseJson(gqlJson));
        Map<String, Object> data = root == null ? null : asObj(root.get("data"));
        Map<String, Object> cu = data == null ? null : asObj(data.get("currentUser"));
        Map<String, Object> fl = cu == null ? null : asObj(cu.get("followedLiveUsers"));
        List<Object> edges = fl == null ? null : asList(fl.get("edges"));
        if (edges == null) return out;
        for (Object e : edges) {
            Map<String, Object> edge = asObj(e);
            Map<String, Object> node = edge == null ? null : asObj(edge.get("node"));
            if (node == null) continue;
            String login = str(node, "login").toLowerCase(Locale.ROOT);
            if (login.isEmpty()) continue;
            Map<String, Object> st = asObj(node.get("stream"));
            if (st == null) continue;
            String uid = str(node, "id");
            String dn = nonEmpty(str(node, "displayName"), login);
            String title = str(st, "title");
            int viewers = num(st, "viewersCount", 0);
            String thumb = nonEmpty(str(st, "previewImageURL"), str(node, "profileImageURL"));
            Map<String, Object> g = asObj(st.get("game"));
            String game = g == null ? "" : nonEmpty(str(g, "displayName"), str(g, "name"));
            out.add(new StreamInfo(uid, login, dn, title, game, thumb, viewers));
        }
        return out;
    }

    /** One followed channel from Helix {@code GET /helix/channels/followed}. */
    public static final class FollowedChannel {
        public final String userId, login, displayName;
        public FollowedChannel(String userId, String login, String displayName) {
            this.userId = userId;
            this.login = login;
            this.displayName = displayName;
        }
    }

    /** Parses Helix followed channels, keeping Twitch's follow order. */
    public static List<FollowedChannel> parseHelixFollowedChannels(String json) {
        List<FollowedChannel> out = new ArrayList<>();
        Map<String, Object> root = asObj(parseJson(json));
        List<Object> data = root == null ? null : asList(root.get("data"));
        if (data == null) return out;
        for (Object o : data) {
            Map<String, Object> n = asObj(o);
            if (n == null) continue;
            String login = str(n, "broadcaster_login").toLowerCase(Locale.ROOT);
            if (login.isEmpty()) continue;
            out.add(new FollowedChannel(str(n, "broadcaster_id"), login, nonEmpty(str(n, "broadcaster_name"), login)));
        }
        return out;
    }

    /** Twitch profile images come as 300x300; the 70x70 variant is plenty for a 28dp sidebar avatar. */
    public static String smallAvatar(String url) {
        if (url == null) return "";
        return url.replace("-300x300.", "-70x70.");
    }

    /** Parses Helix {@code GET /helix/users} into user id -> profile image URL. */
    public static Map<String, String> parseHelixAvatars(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, Object> root = asObj(parseJson(json));
        List<Object> data = root == null ? null : asList(root.get("data"));
        if (data == null) return out;
        for (Object o : data) {
            Map<String, Object> n = asObj(o);
            if (n == null) continue;
            String id = str(n, "id");
            String img = str(n, "profile_image_url");
            if (!id.isEmpty() && !img.isEmpty()) out.put(id, img);
        }
        return out;
    }

    /** Followed channels that are not currently live, alphabetical by display name. */
    public static List<FollowedChannel> offlineFollowed(List<FollowedChannel> all, List<StreamInfo> live) {
        java.util.Set<String> liveLogins = new java.util.HashSet<>();
        if (live != null) for (StreamInfo s : live) liveLogins.add(s.login.toLowerCase(Locale.ROOT));
        List<FollowedChannel> out = new ArrayList<>();
        if (all != null) for (FollowedChannel f : all) {
            if (!liveLogins.contains(f.login.toLowerCase(Locale.ROOT))) out.add(f);
        }
        Collections.sort(out, new java.util.Comparator<FollowedChannel>() {
            @Override
            public int compare(FollowedChannel a, FollowedChannel b) {
                return a.displayName.compareToIgnoreCase(b.displayName);
            }
        });
        return out;
    }

    /** Parses Helix {@code GET /helix/users} and returns the first user's id, or "" . */
    public static String parseHelixUserId(String json) {
        Map<String, Object> root = asObj(parseJson(json));
        List<Object> data = root == null ? null : asList(root.get("data"));
        if (data == null || data.isEmpty()) return "";
        Map<String, Object> u = asObj(data.get(0));
        return u == null ? "" : str(u, "id");
    }

    /**
     * Parses Helix {@code GET /helix/streams/followed}. Only live streams are kept, sorted by viewer count
     * (highest first). Offline channels are not in this response; an empty or error body gives an empty list.
     */
    public static List<StreamInfo> parseHelixFollowedStreams(String json) {
        List<StreamInfo> out = new ArrayList<>();
        Map<String, Object> root = asObj(parseJson(json));
        List<Object> data = root == null ? null : asList(root.get("data"));
        if (data == null) return out;
        for (Object o : data) {
            Map<String, Object> n = asObj(o);
            if (n == null) continue;
            String type = str(n, "type");
            if (!type.isEmpty() && !"live".equals(type)) continue;
            String login = str(n, "user_login").toLowerCase(Locale.ROOT);
            if (login.isEmpty()) continue;
            String thumb = str(n, "thumbnail_url").replace("{width}", "640").replace("{height}", "360");
            out.add(new StreamInfo(str(n, "user_id"), login, nonEmpty(str(n, "user_name"), login),
                    str(n, "title"), str(n, "game_name"), thumb, num(n, "viewer_count", 0)));
        }
        sortByViewers(out);
        return out;
    }

    /** Highest viewer count first; ties keep their original order. */
    public static void sortByViewers(List<StreamInfo> list) {
        java.util.Collections.sort(list, new java.util.Comparator<StreamInfo>() {
            @Override
            public int compare(StreamInfo a, StreamInfo b) {
                return Integer.compare(b.viewers, a.viewers);
            }
        });
    }

    /** Sidebar viewer label, e.g. {@code 12.4K}. */
    public static String sidebarViewers(int viewers) {
        return formatCount(viewers);
    }

    /**
     * A broadcast that is still being processed (or was just archived) has Twitch's placeholder
     * thumbnail {@code https://vod-secure.twitch.tv/_404/404_processing_<w>x<h>.png}, which the CDN
     * refuses (HTTP 403), so the card would be blank. Use the channel's live preview instead.
     */
    public static String vodThumbnail(String thumb, String login) {
        String t = thumb == null ? "" : thumb.trim();
        boolean broken = t.isEmpty() || t.contains("/_404/") || t.contains("404_processing");
        if (!broken) return t;
        String l = login == null ? "" : login.trim().toLowerCase(Locale.ROOT);
        if (l.isEmpty()) return "";
        return "https://static-cdn.jtvnw.net/previews-ttv/live_user_" + l + "-640x360.jpg";
    }

    public static List<VodInfo> parseUserVods(String gqlJson) {
        List<VodInfo> out = new ArrayList<>();
        Map<String, Object> root = asObj(parseJson(gqlJson));
        Map<String, Object> data = root == null ? null : asObj(root.get("data"));
        Map<String, Object> user = data == null ? null : asObj(data.get("user"));
        if (user == null) return out;
        String login = str(user, "login").toLowerCase(Locale.ROOT);
        String dn = nonEmpty(str(user, "displayName"), login);
        Map<String, Object> videos = asObj(user.get("videos"));
        List<Object> edges = videos == null ? null : asList(videos.get("edges"));
        if (edges == null) return out;
        for (Object e : edges) {
            Map<String, Object> edge = asObj(e);
            Map<String, Object> n = edge == null ? null : asObj(edge.get("node"));
            if (n == null) continue;
            String id = str(n, "id");
            if (id.isEmpty()) continue;
            Map<String, Object> g = asObj(n.get("game"));
            String game = g == null ? "" : nonEmpty(str(g, "displayName"), str(g, "name"));
            String thumb = vodThumbnail(str(n, "previewThumbnailURL"), login);
            out.add(new VodInfo(
                    id, login, dn, str(n, "title"), game, thumb,
                    str(n, "publishedAt"), num(n, "lengthSeconds", 0), num(n, "viewCount", 0)
            ));
        }
        return out;
    }

    public static List<ClipInfo> parseUserClips(String gqlJson) {
        List<ClipInfo> out = new ArrayList<>();
        Map<String, Object> root = asObj(parseJson(gqlJson));
        Map<String, Object> data = root == null ? null : asObj(root.get("data"));
        Map<String, Object> user = data == null ? null : asObj(data.get("user"));
        if (user == null) return out;
        String uLogin = str(user, "login").toLowerCase(Locale.ROOT);
        String uDn = nonEmpty(str(user, "displayName"), uLogin);
        Map<String, Object> clips = asObj(user.get("clips"));
        List<Object> edges = clips == null ? null : asList(clips.get("edges"));
        if (edges == null) return out;
        for (Object e : edges) {
            Map<String, Object> edge = asObj(e);
            Map<String, Object> n = edge == null ? null : asObj(edge.get("node"));
            if (n == null) continue;
            String slug = str(n, "slug");
            if (slug.isEmpty()) continue;
            Map<String, Object> bc = asObj(n.get("broadcaster"));
            String login = bc != null && !str(bc, "login").isEmpty() ? str(bc, "login").toLowerCase(Locale.ROOT) : uLogin;
            String dn = bc != null && !str(bc, "displayName").isEmpty() ? str(bc, "displayName") : uDn;
            Map<String, Object> g = asObj(n.get("game"));
            String game = g == null ? "" : nonEmpty(str(g, "displayName"), str(g, "name"));
            String bestSrc = pickBestClipSource(asList(n.get("videoQualities")));
            out.add(new ClipInfo(
                    str(n, "id"), slug, login, dn, str(n, "title"), game,
                    str(n, "thumbnailURL"), str(n, "createdAt"),
                    num(n, "durationSeconds", 0), num(n, "viewCount", 0), bestSrc
            ));
        }
        return out;
    }

    public static String pickBestClipSource(List<Object> qualities) {
        if (qualities == null || qualities.isEmpty()) return "";
        String bestUrl = "";
        int bestScore = -1;
        for (Object qObj : qualities) {
            Map<String, Object> q = asObj(qObj);
            if (q == null) continue;
            String url = str(q, "sourceURL");
            if (url.isEmpty()) continue;
            int res = parseLeadingInt(str(q, "quality"));
            int fps = num(q, "frameRate", 30);
            int score = res * 100 + fps;
            if (score > bestScore) {
                bestScore = score;
                bestUrl = url;
            }
        }
        return bestUrl;
    }

    public static String buildVodUsherUrl(String vodId, String signature, String tokenValue) {
        return "https://usher.ttvnw.net/vod/" + urlEnc(vodId) + ".m3u8"
                + "?sig=" + urlEnc(signature)
                + "&token=" + urlEnc(tokenValue)
                + "&allow_source=true&allow_audio_only=true&player=twitchweb";
    }

    public static String buildClipPlaybackUrl(String sourceUrl, String signature, String tokenValue) {
        if (sourceUrl == null || sourceUrl.isEmpty()) return "";
        String sep = sourceUrl.contains("?") ? "&" : "?";
        return sourceUrl + sep + "sig=" + urlEnc(signature) + "&token=" + urlEnc(tokenValue);
    }

    public static String formatDuration(int seconds) {
        if (seconds < 0) seconds = 0;
        int h = seconds / 3600;
        int m = (seconds % 3600) / 60;
        int s = seconds % 60;
        if (h > 0) return String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.ROOT, "%d:%02d", m, s);
    }

    public static String formatCount(int count) {
        if (count >= 1_000_000) return String.format(Locale.ROOT, "%.1fM", count / 1_000_000.0);
        if (count >= 1_000) return String.format(Locale.ROOT, "%.1fK", count / 1_000.0);
        return String.valueOf(Math.max(0, count));
    }

    // ----------------------------------------------------------------------------- Minimal JSON reader

    public static Object parseJson(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            return new JsonReader(raw).readValue();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObj(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object o) {
        return o instanceof List ? (List<Object>) o : null;
    }

    public static String str(Map<String, Object> m, String key) {
        if (m == null) return "";
        Object v = m.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    public static int num(Map<String, Object> m, String key, int def) {
        if (m == null) return def;
        Object v = m.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return (int) Double.parseDouble((String) v); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static int parseLeadingInt(String s) {
        int val = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') val = val * 10 + (c - '0');
            else break;
        }
        return val;
    }

    private static String nonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : (b == null ? "" : b);
    }

    private static String urlEnc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s == null ? "" : s;
        }
    }

    private static final class JsonReader {
        private final String s;
        private int i;

        JsonReader(String s) { this.s = s; }

        Object readValue() {
            ws();
            if (i >= s.length()) return null;
            char c = s.charAt(i);
            if (c == '{') return readObject();
            if (c == '[') return readArray();
            if (c == '"') return readString();
            if (c == 't' && s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (c == 'f' && s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (c == 'n' && s.startsWith("null", i)) { i += 4; return null; }
            if (c == '-' || (c >= '0' && c <= '9')) return readNumber();
            throw new IllegalArgumentException("Unexpected char at " + i);
        }

        private Map<String, Object> readObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            i++; // '{'
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return map; }
            while (i < s.length()) {
                ws();
                String key = readString();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw new IllegalArgumentException("Expected ':'");
                i++;
                Object val = readValue();
                map.put(key, val);
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == '}') { i++; return map; }
                throw new IllegalArgumentException("Expected ',' or '}'");
            }
            return Collections.emptyMap();
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            i++; // '['
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return list; }
            while (i < s.length()) {
                list.add(readValue());
                ws();
                if (i < s.length() && s.charAt(i) == ',') { i++; continue; }
                if (i < s.length() && s.charAt(i) == ']') { i++; return list; }
                throw new IllegalArgumentException("Expected ',' or ']'");
            }
            return list;
        }

        private String readString() {
            if (i >= s.length() || s.charAt(i) != '"') throw new IllegalArgumentException("Expected '\"'");
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (i + 4 <= s.length()) {
                                sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            }
                            break;
                        default: sb.append(e); break;
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private Number readNumber() {
            int start = i;
            if (s.charAt(i) == '-') i++;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            boolean isFloat = false;
            if (i < s.length() && s.charAt(i) == '.') {
                isFloat = true;
                i++;
                while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                isFloat = true;
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            }
            String tok = s.substring(start, i);
            return isFloat ? Double.valueOf(Double.parseDouble(tok)) : Long.valueOf(Long.parseLong(tok));
        }

        private void ws() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') i++;
                else break;
            }
        }
    }
}
