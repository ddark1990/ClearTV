package com.goomero.cleartv.tv;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Native Twitch service backed by Twitch's GQL API, device-code OAuth (QR + twitch.tv/activate),
 * synced Following (Live), Follow/Unfollow, channel Past Broadcasts (VODs) & Clips, local Favorites,
 * live IRC chat, and {@link TwitchAdBlockProxy} for ad-free native ExoPlayer playback.
 */
public final class TwitchSource extends Source {
    private static final String TAG = "CTV.Twitch";
    private static final String GQL = "https://gql.twitch.tv/gql";
    private static final String OAUTH_DEVICE = "https://id.twitch.tv/oauth2/device";
    private static final String OAUTH_TOKEN = "https://id.twitch.tv/oauth2/token";
    private static final String OAUTH_SCOPES = "user:read:follows user:edit:follows chat:read chat:edit";
    private static final String CLIENT_ID = TwitchAdBlockProxy.CLIENT_ID;
    private static final String CLIENT_ID_TV = TwitchAdBlockProxy.CLIENT_ID_TV;
    private static final String[] DOMAINS = {"twitch.tv", "ttvnw.net", "jtvnw.net"};

    private static final String PREF_ACCESS = "access_token";
    private static final String PREF_REFRESH = "refresh_token";
    private static final String PREF_EXPIRES = "token_expires_at";
    private static final String PREF_USER_ID = "account_id";
    private static final String PREF_LOGIN = "account_login";
    private static final String PREF_DISPLAY = "account_name";

    public TwitchSource(Context c) {
        super(c, "twitch");
    }

    @Override public String id() { return "twitch"; }
    @Override public String name() { return "Twitch"; }
    @Override public int accent() { return 0xFF9146FF; }
    @Override public int accent2() { return 0xFF6441A5; }
    @Override public String iconKey() { return "www.twitch.tv"; }
    @Override public int signInKind() { return SIGNIN_CODE; }
    @Override public String[] webDomains() { return DOMAINS; }

    @Override
    public boolean signedIn() {
        return !prefs.getString(PREF_ACCESS, "").isEmpty();
    }

    @Override
    public String accountLabel() {
        String login = prefs.getString(PREF_LOGIN, "");
        if (!login.isEmpty()) return "@" + login;
        return prefs.getString(PREF_DISPLAY, "");
    }

    public String accountLogin() {
        return prefs.getString(PREF_LOGIN, "");
    }

    @Override
    public void signOut() {
        prefs.edit()
                .remove(PREF_ACCESS)
                .remove(PREF_REFRESH)
                .remove(PREF_EXPIRES)
                .remove(PREF_USER_ID)
                .remove(PREF_LOGIN)
                .remove(PREF_DISPLAY)
                .remove("avatar")
                .apply();
    }

    @Override
    public Code startCode() throws IOException {
        String form = "client_id=" + enc(CLIENT_ID_TV) + "&scopes=" + enc(OAUTH_SCOPES);
        HttpResp r = postForm(OAUTH_DEVICE, form);
        if (r.code < 200 || r.code >= 300) {
            throw new IOException("HTTP " + r.code);
        }
        TwitchData.DeviceCode dc = TwitchData.parseDeviceCode(r.body);
        if (dc == null) {
            throw new IOException("Invalid device code response");
        }
        long expiresAt = System.currentTimeMillis() + dc.expiresInSec * 1000L;
        return new Code(dc.userCode, dc.verificationUri, dc.deviceCode, dc.intervalSec, expiresAt);
    }

    @Override
    public String codeQrUrl(Code c) {
        if (c == null || c.userCode == null || c.userCode.isEmpty()) {
            return "https://www.twitch.tv/activate";
        }
        return "https://www.twitch.tv/activate?device-code=" + enc(c.userCode);
    }

    @Override
    public boolean pollCode(Code c) throws IOException {
        String form = "client_id=" + enc(CLIENT_ID_TV)
                + "&scopes=" + enc(OAUTH_SCOPES)
                + "&device_code=" + enc(c.deviceCode)
                + "&grant_type=" + enc("urn:ietf:params:oauth:grant-type:device_code");
        HttpResp r = postForm(OAUTH_TOKEN, form);
        TwitchData.TokenResponse tr = TwitchData.parseTokenResponse(r.code, r.body);
        if (tr.pending) return false;
        if (tr.expired) throw new IOException("expired");
        if (!tr.isSuccess()) {
            throw new SignInError(tr.errorMessage.isEmpty() ? "Twitch sign-in failed" : tr.errorMessage);
        }
        long expiresAt = System.currentTimeMillis() + Math.max(60, tr.expiresInSec) * 1000L;
        prefs.edit()
                .putString(PREF_ACCESS, tr.accessToken)
                .putString(PREF_REFRESH, tr.refreshToken)
                .putLong(PREF_EXPIRES, expiresAt)
                .apply();
        // Fetch profile (login, displayName, avatar) without ever logging tokens
        try {
            String raw = gqlRaw("query { currentUser { id login displayName profileImageURL(width: 150) } }", null, tr.accessToken);
            TwitchData.UserProfile prof = TwitchData.parseCurrentUser(raw);
            if (prof != null) {
                prefs.edit()
                        .putString(PREF_USER_ID, prof.id)
                        .putString(PREF_LOGIN, prof.login)
                        .putString(PREF_DISPLAY, prof.displayName)
                        .putString("avatar", prof.avatar)
                        .apply();
            }
        } catch (IOException e) {
            Log.w(TAG, "profile fetch after sign-in: " + e.getMessage());
        }
        return true;
    }

    /** Returns a valid OAuth token, refreshing automatically when near expiry. Never logs tokens. */
    public synchronized String getValidAccessToken() {
        String access = prefs.getString(PREF_ACCESS, "");
        if (access.isEmpty()) return "";
        long exp = prefs.getLong(PREF_EXPIRES, 0L);
        if (!TwitchData.needsRefresh(access, exp, System.currentTimeMillis())) {
            return access;
        }
        String refresh = prefs.getString(PREF_REFRESH, "");
        if (refresh.isEmpty()) return access;
        try {
            String form = "grant_type=refresh_token"
                    + "&refresh_token=" + enc(refresh)
                    + "&client_id=" + enc(CLIENT_ID_TV);
            HttpResp r = postForm(OAUTH_TOKEN, form);
            TwitchData.TokenResponse tr = TwitchData.parseTokenResponse(r.code, r.body);
            if (tr.isSuccess()) {
                long nextExp = System.currentTimeMillis() + Math.max(60, tr.expiresInSec) * 1000L;
                prefs.edit()
                        .putString(PREF_ACCESS, tr.accessToken)
                        .putString(PREF_REFRESH, tr.refreshToken.isEmpty() ? refresh : tr.refreshToken)
                        .putLong(PREF_EXPIRES, nextExp)
                        .apply();
                return tr.accessToken;
            }
            Log.w(TAG, "token refresh rejected: HTTP " + r.code);
        } catch (IOException e) {
            Log.w(TAG, "token refresh io: " + e.getMessage());
        }
        return access;
    }

    @Override
    public List<Nav> navs() {
        return Arrays.asList(
                new Nav("home", "Home"),
                new Nav("categories", "Categories"),
                new Nav("vods", "VODs & Clips"),
                new Nav("favorites", "Favorites")
        );
    }

    @Override
    public boolean hasChannel(Item it) {
        if (it == null || it.extra == null) return false;
        return it.extra.startsWith("ch:") || it.extra.startsWith("vod:") || it.extra.startsWith("clip:");
    }

    @Override
    public String channelLabel() {
        return "Channel · VODs & Clips";
    }

    @Override
    public Item channelOf(Item it) {
        String login = channelLogin(it);
        if (login.isEmpty()) return null;
        String title = it.channel != null && !it.channel.title.isEmpty() ? it.channel.title
                : (it.extra != null && it.extra.startsWith("ch:") && !it.title.isEmpty() ? it.title : login);
        return new Item(Item.CHANNEL, login, title, "Past Broadcasts & Clips", it.image, "", "ch:" + login);
    }

    // -------------------------------------------------------------------------------------- browse

    @Override
    public Item.Page load(Nav nav) throws IOException {
        if ("categories".equals(nav.id)) {
            return loadCategoriesPage(36);
        }
        if ("vods".equals(nav.id)) {
            return loadVodsAndClipsBrowse();
        }
        if ("favorites".equals(nav.id)) {
            return loadFavoritesPage();
        }
        return loadHome();
    }

    private Item.Page loadHome() throws IOException {
        Item.Page page = new Item.Page();

        // 1. Synced Following (Live) shelf at the very top when signed in
        if (signedIn()) {
            try {
                List<Item> followed = fetchFollowedLive();
                if (!followed.isEmpty()) {
                    page.shelves.add(new Item.Shelf("Following (Live)", followed));
                }
            } catch (IOException e) {
                Log.w(TAG, "followed live fetch failed: " + e.getMessage());
            }
        }

        // 2. Local Favorites row (preserved intact)
        List<Item> favItems = resolveFavoriteChannels(false);
        if (!favItems.isEmpty()) {
            Item.Shelf favShelf = new Item.Shelf("Favorites", favItems);
            favShelf.mixed = true;
            page.shelves.add(favShelf);
        }

        // 3. Top live channels + top categories in a single GQL request
        String q = "{"
                + "streams(first: 24, options: {sort: VIEWER_COUNT}) {"
                + "  edges { node { id title viewersCount previewImageURL(width: 640, height: 360) "
                + "    broadcaster { id login displayName profileImageURL(width: 150) } "
                + "    game { id name displayName } } }"
                + "} "
                + "games(first: 20, options: {sort: VIEWER_COUNT}) {"
                + "  edges { node { id name displayName viewersCount boxArtURL(width: 285, height: 380) } }"
                + "}"
                + "}";
        JSONObject data = gql(q, null);

        List<Item> topStreams = parseStreams(data.optJSONObject("streams"));
        if (!topStreams.isEmpty()) {
            page.shelves.add(new Item.Shelf("Top Live Channels", topStreams));
        }

        List<Item> topGames = parseGames(data.optJSONObject("games"));
        if (!topGames.isEmpty()) {
            page.shelves.add(new Item.Shelf("Top Categories", topGames));
        }

        // 4. Featured category row
        if (!topGames.isEmpty()) {
            Item cat = topGames.size() > 1 ? topGames.get(1) : topGames.get(0);
            String catName = cat.extra.startsWith("cat:") ? cat.extra.substring(4) : cat.title;
            try {
                List<Item> catStreams = fetchCategoryStreams(catName, 16);
                if (!catStreams.isEmpty()) {
                    page.shelves.add(new Item.Shelf(cat.title, catStreams));
                }
            } catch (IOException e) {
                Log.w(TAG, "featured category " + catName + ": " + e.getMessage());
            }
        }

        if (page.isEmpty()) {
            page.empty = "Could not load Twitch streams right now.";
        }
        return page;
    }

    /** Dedicated VODs & Clips browse tab pulling recent Past Broadcasts and Top Clips from top channels. */
    private Item.Page loadVodsAndClipsBrowse() throws IOException {
        Item.Page page = new Item.Page();
        String topQ = "{ streams(first: 8, options: {sort: VIEWER_COUNT}) {"
                + "  edges { node { broadcaster { login displayName } } } } }";
        JSONObject topData = gql(topQ, null);
        List<String> logins = new ArrayList<>();
        JSONObject st = topData.optJSONObject("streams");
        JSONArray edges = st == null ? null : st.optJSONArray("edges");
        if (edges != null) {
            for (int i = 0; i < edges.length() && logins.size() < 4; i++) {
                JSONObject node = edges.optJSONObject(i) == null ? null : edges.optJSONObject(i).optJSONObject("node");
                JSONObject bc = node == null ? null : node.optJSONObject("broadcaster");
                String l = bc == null ? "" : bc.optString("login", "").toLowerCase(Locale.ROOT);
                if (!l.isEmpty() && !logins.contains(l)) logins.add(l);
            }
        }
        List<Item> allVods = new ArrayList<>();
        List<Item> allClips = new ArrayList<>();
        for (String login : logins) {
            try {
                String raw = fetchChannelVodsClipsRaw(login, 5, 5);
                for (TwitchData.VodInfo v : TwitchData.parseUserVods(raw)) allVods.add(vodToItem(v));
                for (TwitchData.ClipInfo c : TwitchData.parseUserClips(raw)) allClips.add(clipToItem(c));
            } catch (IOException e) {
                Log.w(TAG, "vods/clips for " + login + ": " + e.getMessage());
            }
        }
        if (!allVods.isEmpty()) page.shelves.add(new Item.Shelf("Recent Past Broadcasts (VODs)", allVods));
        if (!allClips.isEmpty()) page.shelves.add(new Item.Shelf("Trending Clips", allClips));
        if (page.isEmpty()) page.empty = "No VODs or Clips available right now.";
        return page;
    }

    private Item.Page loadCategoriesPage(int count) throws IOException {
        String q = "{ games(first: " + count + ", options: {sort: VIEWER_COUNT}) {"
                + "  edges { node { id name displayName viewersCount boxArtURL(width: 285, height: 380) } }"
                + "} }";
        JSONObject data = gql(q, null);
        List<Item> games = parseGames(data.optJSONObject("games"));
        Item.Page page = new Item.Page();
        if (!games.isEmpty()) {
            page.shelves.add(new Item.Shelf("Top Categories", games));
            page.grid = 0;
        } else {
            page.empty = "No categories returned.";
        }
        return page;
    }

    private Item.Page loadFavoritesPage() throws IOException {
        Item.Page page = new Item.Page();
        List<Item> live = new ArrayList<>();
        List<Item> offline = new ArrayList<>();
        for (Item it : resolveFavoriteChannels(true)) {
            if (it.kind == Item.LIVE) live.add(it);
            else offline.add(it);
        }
        if (!live.isEmpty()) {
            Item.Shelf s = new Item.Shelf("Live Favorites", live);
            s.mixed = true;
            page.shelves.add(s);
        }
        if (!offline.isEmpty()) {
            Item.Shelf s = new Item.Shelf("Offline Favorites", offline);
            s.mixed = true;
            page.shelves.add(s);
        }
        if (page.isEmpty()) {
            page.empty = "No favorite Twitch channels yet. Hold OK on any channel, or press Up while watching, to add it.";
        }
        return page;
    }

    @Override
    public Item.Page open(Item it) throws IOException {
        if (it.extra != null && it.extra.startsWith("cat:")) {
            String catName = it.extra.substring(4);
            List<Item> streams = fetchCategoryStreams(catName, 30);
            Item.Page page = new Item.Page();
            if (!streams.isEmpty()) {
                page.shelves.add(new Item.Shelf(it.title, streams));
                page.grid = 0;
            } else {
                page.empty = "No live streams in " + it.title + " right now.";
            }
            return page;
        }
        // Channel page: Live Now (if live) + Past Broadcasts (VODs) + Top Clips
        String login = channelLogin(it);
        Item.Page page = new Item.Page();
        Item liveItem = fetchSingleChannel(login);
        String who = liveItem != null && !liveItem.title.isEmpty() ? liveItem.title : (it.title.isEmpty() ? login : it.title);
        if (liveItem != null && liveItem.kind == Item.LIVE) {
            List<Item> one = new ArrayList<>();
            one.add(liveItem);
            page.shelves.add(new Item.Shelf(who + " · Live Now", one));
        }
        try {
            String raw = fetchChannelVodsClipsRaw(login, 12, 12);
            List<Item> vods = new ArrayList<>();
            for (TwitchData.VodInfo v : TwitchData.parseUserVods(raw)) vods.add(vodToItem(v));
            if (!vods.isEmpty()) page.shelves.add(new Item.Shelf("Past Broadcasts (VODs)", vods));

            List<Item> clips = new ArrayList<>();
            for (TwitchData.ClipInfo c : TwitchData.parseUserClips(raw)) clips.add(clipToItem(c));
            if (!clips.isEmpty()) page.shelves.add(new Item.Shelf("Top Clips", clips));
        } catch (IOException e) {
            Log.w(TAG, "channel VODs/Clips for " + login + ": " + e.getMessage());
        }
        if (page.isEmpty()) {
            page.empty = who + " is offline and has no public VODs or Clips.";
        }
        return page;
    }

    // -------------------------------------------------------------------------------------- search

    @Override
    public Item.Page search(String query) throws IOException {
        String q = query == null ? "" : query.trim();
        Item.Page page = new Item.Page();
        if (q.isEmpty()) {
            page.empty = "Type a channel or game name to search Twitch.";
            return page;
        }
        String gqlQuery = "query($q: String!) {"
                + "  searchUsers(userQuery: $q, first: 18) {"
                + "    edges { node { id login displayName profileImageURL(width: 150) "
                + "      stream { id title viewersCount previewImageURL(width: 640, height: 360) game { id name displayName } } } }"
                + "  }"
                + "  searchCategories(query: $q, first: 12) {"
                + "    edges { node { id name displayName viewersCount boxArtURL(width: 285, height: 380) } }"
                + "  }"
                + "}";
        JSONObject vars = new JSONObject();
        try { vars.put("q", q); } catch (JSONException ignored) {}
        JSONObject data = gql(gqlQuery, vars);

        List<Item> liveChannels = new ArrayList<>();
        List<Item> offlineChannels = new ArrayList<>();
        JSONObject users = data.optJSONObject("searchUsers");
        JSONArray uEdges = users == null ? null : users.optJSONArray("edges");
        if (uEdges != null) {
            for (int i = 0; i < uEdges.length(); i++) {
                JSONObject edge = uEdges.optJSONObject(i);
                JSONObject node = edge == null ? null : edge.optJSONObject("node");
                if (node == null) continue;
                Item item = userNodeToItem(node);
                if (item == null) continue;
                if (item.kind == Item.LIVE) liveChannels.add(item);
                else offlineChannels.add(item);
            }
        }
        List<Item> cats = parseGames(data.optJSONObject("searchCategories"));

        if (!liveChannels.isEmpty()) page.shelves.add(new Item.Shelf("Live Channels", liveChannels));
        if (!cats.isEmpty()) page.shelves.add(new Item.Shelf("Categories", cats));
        if (!offlineChannels.isEmpty()) page.shelves.add(new Item.Shelf("Offline Channels", offlineChannels));
        if (page.isEmpty()) page.empty = "No Twitch channels or categories found for \"" + q + "\".";
        return page;
    }

    // ------------------------------------------------------------------------------------ playback

    @Override
    public Playback play(Item it) throws IOException {
        if (it != null && it.extra != null) {
            if (it.extra.startsWith("vod:")) {
                return playVod(it, it.extra.substring(4));
            }
            if (it.extra.startsWith("clip:")) {
                return playClip(it, it.extra.substring(5));
            }
        }
        return playLive(it);
    }

    private Playback playLive(Item it) throws IOException {
        String login = channelLogin(it);
        if (login.isEmpty()) throw new IOException("Missing Twitch channel name.");

        String token = getValidAccessToken();
        String proxyUrl = TwitchAdBlockProxy.start(login, token);

        String displayName = it.title;
        String streamTitle = it.description;
        String gameName = "";
        int viewers = -1;
        try {
            String q = "query($l: String!) { user(login: $l) { displayName stream { title viewersCount game { name displayName } } } }";
            JSONObject vars = new JSONObject();
            vars.put("l", login);
            JSONObject data = gql(q, vars);
            JSONObject u = data.optJSONObject("user");
            if (u != null) {
                String dn = u.optString("displayName", "");
                if (!dn.isEmpty()) displayName = dn;
                JSONObject st = u.optJSONObject("stream");
                if (st != null) {
                    String t = st.optString("title", "");
                    if (!t.isEmpty()) streamTitle = t;
                    viewers = st.optInt("viewersCount", -1);
                    JSONObject g = st.optJSONObject("game");
                    if (g != null) gameName = nonEmpty(g.optString("displayName", ""), g.optString("name", ""));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "metadata refresh for " + login + ": " + e.getMessage());
        }

        Playback p = new Playback();
        p.hls = proxyUrl;
        p.live = true;
        p.userAgent = Http.DESKTOP_UA;
        p.title = !streamTitle.isEmpty() ? streamTitle : displayName;
        StringBuilder sub = new StringBuilder();
        if (!displayName.isEmpty()) sub.append(displayName);
        if (!gameName.isEmpty()) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(gameName);
        }
        if (viewers >= 0) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(TwitchData.formatCount(viewers)).append(" viewers");
        }
        p.subtitle = sub.length() > 0 ? sub.toString() : it.subtitle;
        return p;
    }

    private Playback playVod(Item it, String vodId) throws IOException {
        if (vodId.isEmpty()) throw new IOException("Missing VOD ID.");
        String q = "query($vodID: ID!) {"
                + " videoPlaybackAccessToken(id: $vodID, params: { platform: \"web\", playerBackend: \"mediaplayer\", playerType: \"site\" }) {"
                + "   value signature"
                + " } }";
        JSONObject vars = new JSONObject();
        try { vars.put("vodID", vodId); } catch (JSONException ignored) {}
        String token = getValidAccessToken();
        JSONObject data;
        try {
            data = gqlWithAuth(q, vars, token);
        } catch (IOException e) {
            data = gql(q, vars);
        }
        JSONObject pat = data.optJSONObject("videoPlaybackAccessToken");
        if (pat == null) throw new IOException("Could not unlock this Twitch VOD.");
        String sig = pat.optString("signature", "");
        String val = pat.optString("value", "");
        if (sig.isEmpty() || val.isEmpty()) throw new IOException("Empty VOD playback token.");

        Playback p = new Playback();
        p.hls = TwitchData.buildVodUsherUrl(vodId, sig, val);
        p.live = false;
        p.userAgent = Http.DESKTOP_UA;
        p.title = it.title;
        p.subtitle = it.subtitle;
        return p;
    }

    private Playback playClip(Item it, String slug) throws IOException {
        if (slug.isEmpty()) throw new IOException("Missing Clip slug.");
        String q = "query($slug: ID!) {"
                + " clip(slug: $slug) {"
                + "   title"
                + "   playbackAccessToken(params: { platform: \"web\", playerType: \"site\" }) { value signature }"
                + "   videoQualities { frameRate quality sourceURL }"
                + " } }";
        JSONObject vars = new JSONObject();
        try { vars.put("slug", slug); } catch (JSONException ignored) {}
        JSONObject data = gql(q, vars);
        JSONObject clip = data.optJSONObject("clip");
        if (clip == null) throw new IOException("Clip is unavailable.");
        JSONObject pat = clip.optJSONObject("playbackAccessToken");
        if (pat == null) throw new IOException("Missing clip access token.");
        String sig = pat.optString("signature", "");
        String val = pat.optString("value", "");

        JSONArray quals = clip.optJSONArray("videoQualities");
        String bestUrl = "";
        int bestScore = -1;
        if (quals != null) {
            for (int i = 0; i < quals.length(); i++) {
                JSONObject qo = quals.optJSONObject(i);
                if (qo == null) continue;
                String u = qo.optString("sourceURL", "");
                if (u.isEmpty()) continue;
                int res = 0;
                String qs = qo.optString("quality", "");
                for (int j = 0; j < qs.length() && Character.isDigit(qs.charAt(j)); j++) {
                    res = res * 10 + (qs.charAt(j) - '0');
                }
                int fps = qo.optInt("frameRate", 30);
                int score = res * 100 + fps;
                if (score > bestScore) {
                    bestScore = score;
                    bestUrl = u;
                }
            }
        }
        if (bestUrl.isEmpty() || sig.isEmpty() || val.isEmpty()) {
            throw new IOException("No playable clip video found.");
        }

        Playback p = new Playback();
        p.hls = TwitchData.buildClipPlaybackUrl(bestUrl, sig, val);
        p.progressive = true;
        p.live = false;
        p.userAgent = Http.DESKTOP_UA;
        p.title = nonEmpty(clip.optString("title", ""), it.title);
        p.subtitle = it.subtitle;
        return p;
    }

    // ----------------------------------------------------------------------------- follow / unfollow

    /** Checks whether the signed-in user currently follows {@code login}. */
    public boolean isFollowingChannel(String login) throws IOException {
        String token = getValidAccessToken();
        if (token.isEmpty() || login == null || login.isEmpty()) return false;
        String q = "query($l: String!) { user(login: $l) { id self { follower { followedAt } } } }";
        JSONObject vars = new JSONObject();
        try { vars.put("l", login.toLowerCase(Locale.ROOT)); } catch (JSONException ignored) {}
        JSONObject data = gqlWithAuth(q, vars, token);
        JSONObject u = data.optJSONObject("user");
        JSONObject self = u == null ? null : u.optJSONObject("self");
        return self != null && !self.isNull("follower") && self.optJSONObject("follower") != null;
    }

    /** Follows or unfollows {@code login}; returns the resulting follow state. */
    public boolean setFollowingChannel(String login, boolean follow) throws IOException {
        String token = getValidAccessToken();
        if (token.isEmpty()) throw new IOException("Sign in to Twitch to follow channels.");
        String qId = "query($l: String!) { user(login: $l) { id } }";
        JSONObject varsId = new JSONObject();
        try { varsId.put("l", login.toLowerCase(Locale.ROOT)); } catch (JSONException ignored) {}
        JSONObject uData = gqlWithAuth(qId, varsId, token);
        JSONObject u = uData.optJSONObject("user");
        String targetId = u == null ? "" : u.optString("id", "");
        if (targetId.isEmpty()) throw new IOException("Channel not found.");

        if (follow) {
            String mut = "mutation($input: FollowUserInput!) { followUser(input: $input) { follow { user { id } } error { code } } }";
            JSONObject input = new JSONObject();
            JSONObject vars = new JSONObject();
            try {
                input.put("targetID", targetId);
                input.put("disableNotifications", true);
                vars.put("input", input);
            } catch (JSONException ignored) {}
            gqlWithAuth(mut, vars, token);
            return true;
        } else {
            String mut = "mutation($input: UnfollowUserInput!) { unfollowUser(input: $input) { follow { user { id } } } }";
            JSONObject input = new JSONObject();
            JSONObject vars = new JSONObject();
            try {
                input.put("targetID", targetId);
                vars.put("input", input);
            } catch (JSONException ignored) {}
            gqlWithAuth(mut, vars, token);
            return false;
        }
    }

    // ------------------------------------------------------------------------------------- helpers

    @Override
    public List<Item> sidebarFollowedChannels() {
        List<Item> live = sidebarFollowedLive();
        List<Item> out = new ArrayList<>(live);
        if (!signedIn()) return out;
        try {
            String token = getValidAccessToken();
            if (token.isEmpty()) return out;
            String uid = prefs.getString(PREF_USER_ID, "");
            if (uid.isEmpty()) {
                uid = TwitchData.parseHelixUserId(helixGet("https://api.twitch.tv/helix/users", token));
                if (!uid.isEmpty()) prefs.edit().putString(PREF_USER_ID, uid).apply();
            }
            if (uid.isEmpty()) return out;
            String raw;
            try {
                raw = helixGet("https://api.twitch.tv/helix/channels/followed?user_id="
                        + URLEncoder.encode(uid, "UTF-8") + "&first=100", token);
            } catch (IOException e) {
                Log.w(TAG, "Helix followed channels failed: " + e.getMessage());
                raw = null;
            }
            List<TwitchData.FollowedChannel> all = raw == null ? new ArrayList<TwitchData.FollowedChannel>()
                    : TwitchData.parseHelixFollowedChannels(raw);
            if (all.isEmpty()) all = fetchFollowedChannelsGql(token);
            List<TwitchData.StreamInfo> liveInfo = new ArrayList<>();
            java.util.Set<String> liveLogins = new java.util.HashSet<>();
            for (Item it : live) liveLogins.add(it.id.toLowerCase(Locale.ROOT));
            List<TwitchData.FollowedChannel> offline = new ArrayList<>();
            for (TwitchData.FollowedChannel f : all) {
                if (!liveLogins.contains(f.login)) offline.add(f);
            }
            java.util.Collections.sort(offline, new java.util.Comparator<TwitchData.FollowedChannel>() {
                @Override
                public int compare(TwitchData.FollowedChannel a, TwitchData.FollowedChannel b) {
                    return a.displayName.compareToIgnoreCase(b.displayName);
                }
            });
            Map<String, String> avatars = fetchAvatars(token, live, all);
            for (Item it : out) {
                String url = avatars.get(it.id.toLowerCase(Locale.ROOT));
                if (url != null) it.avatar = TwitchData.smallAvatar(url);
            }
            for (TwitchData.FollowedChannel f : offline) {
                Item it = new Item(Item.CHANNEL, f.login, f.displayName, "Offline", "", "Offline", "ch:" + f.login);
                String url = avatars.get(f.login);
                if (url == null) url = avatars.get(f.userId);
                if (url != null) it.avatar = TwitchData.smallAvatar(url);
                out.add(it);
            }
            Log.i(TAG, "sidebar followed: " + live.size() + " live, " + offline.size() + " offline");
        } catch (IOException e) {
            Log.w(TAG, "sidebar followed channels failed: " + e.getMessage());
        }
        return out;
    }

    private List<TwitchData.FollowedChannel> fetchFollowedChannelsGql(String token) {
        List<TwitchData.FollowedChannel> out = new ArrayList<>();
        try {
            String q = "query { currentUser { follows(first: 100) { edges { node { id login displayName } } } } }";
            String raw = gqlRaw(q, null, token);
            JSONObject root = new JSONObject(raw);
            JSONObject data = root.optJSONObject("data");
            JSONObject cu = data == null ? null : data.optJSONObject("currentUser");
            JSONObject follows = cu == null ? null : cu.optJSONObject("follows");
            org.json.JSONArray edges = follows == null ? null : follows.optJSONArray("edges");
            if (edges == null) return out;
            for (int i = 0; i < edges.length(); i++) {
                JSONObject node = edges.optJSONObject(i) == null ? null : edges.optJSONObject(i).optJSONObject("node");
                if (node == null) continue;
                String login = node.optString("login", "").toLowerCase(Locale.ROOT);
                if (login.isEmpty()) continue;
                out.add(new TwitchData.FollowedChannel(node.optString("id", ""), login,
                        node.optString("displayName", login)));
            }
        } catch (Exception e) {
            Log.w(TAG, "GQL followed channels failed: " + e.getMessage());
        }
        return out;
    }

    /** Avatar URLs keyed by lowercase login and by user id. */
    private Map<String, String> fetchAvatars(String token, List<Item> live, List<TwitchData.FollowedChannel> all) {
        Map<String, String> out = new HashMap<>();
        List<String> ids = new ArrayList<>();
        Map<String, String> idToLogin = new HashMap<>();
        for (TwitchData.FollowedChannel f : all) {
            if (!f.userId.isEmpty() && !ids.contains(f.userId)) {
                ids.add(f.userId);
                idToLogin.put(f.userId, f.login);
            }
        }
        List<String> logins = new ArrayList<>();
        for (Item it : live) {
            boolean known = false;
            for (TwitchData.FollowedChannel f : all) if (f.login.equals(it.id.toLowerCase(Locale.ROOT)) && !f.userId.isEmpty()) known = true;
            if (!known) logins.add(it.id.toLowerCase(Locale.ROOT));
        }
        fetchAvatarChunk(token, ids, "id", idToLogin, out);
        fetchAvatarChunk(token, logins, "login", null, out);
        return out;
    }


    private void fetchAvatarChunk(String token, List<String> keys, String param, Map<String, String> idToLogin, Map<String, String> out) {
        for (int from = 0; from < keys.size(); from += 100) {
            StringBuilder q = new StringBuilder("https://api.twitch.tv/helix/users?");
            int to = Math.min(keys.size(), from + 100);
            for (int i = from; i < to; i++) {
                if (i > from) q.append('&');
                try {
                    q.append(param).append('=').append(URLEncoder.encode(keys.get(i), "UTF-8"));
                } catch (java.io.UnsupportedEncodingException ignored) {
                }
            }
            try {
                String raw = helixGet(q.toString(), token);
                Map<String, String> got = TwitchData.parseHelixAvatars(raw);
                for (Map.Entry<String, String> e : got.entrySet()) {
                    out.put(e.getKey(), e.getValue());
                    if (idToLogin != null) {
                        String login = idToLogin.get(e.getKey());
                        if (login != null) out.put(login, e.getValue());
                    }
                }
                if ("login".equals(param)) {
                    // map login -> avatar from the same payload
                    try {
                        JSONObject root = new JSONObject(raw);
                        org.json.JSONArray data = root.optJSONArray("data");
                        if (data != null) for (int i = 0; i < data.length(); i++) {
                            JSONObject u = data.optJSONObject(i);
                            if (u == null) continue;
                            String login = u.optString("login", "").toLowerCase(Locale.ROOT);
                            String img = u.optString("profile_image_url", "");
                            if (!login.isEmpty() && !img.isEmpty()) out.put(login, img);
                        }
                    } catch (org.json.JSONException ignored) {
                    }
                }
            } catch (IOException e) {
                Log.w(TAG, "avatar fetch failed: " + e.getMessage());
            }
        }
    }

    /** Starts a second ad-block proxy for split view, leaving the primary stream's proxy running. */
    public String splitStreamUrl(String login) throws IOException {
        return TwitchAdBlockProxy.startAdditional(login, getValidAccessToken());
    }

    /**
     * Live channels for the split-view picker: followed channels that are live first, then top live channels,
     * without {@code excludeLogin} and without duplicates.
     */
    public List<Item> splitCandidates(String excludeLogin) {
        String exclude = excludeLogin == null ? "" : excludeLogin.toLowerCase(Locale.ROOT);
        List<Item> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        seen.add(exclude);
        for (Item it : sidebarFollowedLive()) {
            String login = channelLogin(it);
            if (login.isEmpty() || !seen.add(login)) continue;
            it.description = "FOLLOWING";
            out.add(it);
        }
        try {
            String q = "{ streams(first: 24, options: {sort: VIEWER_COUNT}) { edges { node { id title viewersCount "
                    + "previewImageURL(width: 640, height: 360) broadcaster { id login displayName } "
                    + "game { id name displayName } } } } }";
            for (Item it : parseStreams(gql(q, null).optJSONObject("streams"))) {
                String login = channelLogin(it);
                if (login.isEmpty() || !seen.add(login)) continue;
                out.add(it);
            }
        } catch (Exception e) {
            Log.w(TAG, "split picker top live failed: " + e.getMessage());
        }
        return out;
    }

    /** Live followed channels for the sidebar. Empty when signed out or when the fetch fails. */
    public List<Item> sidebarFollowedLive() {
        if (!signedIn()) return new ArrayList<>();
        try {
            return fetchFollowedLive();
        } catch (IOException e) {
            Log.w(TAG, "sidebar followed live failed: " + e.getMessage());
            return new ArrayList<>();
        }
    }

    private String helixGet(String url, String token) throws IOException {
        Map<String, String> h = new HashMap<>();
        h.put("Client-Id", CLIENT_ID_TV);
        h.put("Authorization", "Bearer " + token);
        h.put("User-Agent", Http.DESKTOP_UA);
        return new String(Http.get(url, h), java.nio.charset.StandardCharsets.UTF_8);
    }

    private List<TwitchData.StreamInfo> fetchFollowedLiveHelix(String token) throws IOException {
        String uid = prefs.getString(PREF_USER_ID, "");
        if (uid.isEmpty()) {
            uid = TwitchData.parseHelixUserId(helixGet("https://api.twitch.tv/helix/users", token));
            if (!uid.isEmpty()) prefs.edit().putString(PREF_USER_ID, uid).apply();
        }
        if (uid.isEmpty()) throw new IOException("no Twitch user id");
        String raw = helixGet("https://api.twitch.tv/helix/streams/followed?user_id="
                + URLEncoder.encode(uid, "UTF-8") + "&first=50", token);
        return TwitchData.parseHelixFollowedStreams(raw);
    }

    private List<Item> fetchFollowedLive() throws IOException {
        String token = getValidAccessToken();
        if (token.isEmpty()) return new ArrayList<>();
        List<TwitchData.StreamInfo> streams = null;
        try {
            streams = fetchFollowedLiveHelix(token);
            Log.i(TAG, "followed live via Helix: " + streams.size());
        } catch (IOException e) {
            Log.w(TAG, "Helix followed live failed: " + e.getMessage());
        }
        if (streams != null && !streams.isEmpty()) return toFollowedItems(streams);

        String q = "query { currentUser { followedLiveUsers(first: 24) {"
                + "  edges { node { id login displayName profileImageURL(width: 150) "
                + "    stream { id title viewersCount previewImageURL(width: 640, height: 360) game { id name displayName } } } }"
                + "} } }";
        String raw = gqlRaw(q, null, token);
        List<TwitchData.StreamInfo> gql = TwitchData.parseFollowedLive(raw);
        TwitchData.sortByViewers(gql);
        Log.i(TAG, "followed live via GQL: " + gql.size());
        if (gql.isEmpty() && streams != null) return toFollowedItems(streams);
        return toFollowedItems(gql);
    }

    private static List<Item> toFollowedItems(List<TwitchData.StreamInfo> streams) {
        List<Item> out = new ArrayList<>();
        for (TwitchData.StreamInfo s : streams) {
            String sub = s.gameName.isEmpty() ? s.title : (s.gameName + (s.title.isEmpty() ? "" : " · " + s.title));
            Item it = new Item(Item.LIVE, s.login, s.displayName, sub, s.thumbnail,
                    "LIVE · " + TwitchData.formatCount(s.viewers), "ch:" + s.login);
            it.description = s.title;
            out.add(it);
        }
        return out;
    }

    private String fetchChannelVodsClipsRaw(String login, int vodCount, int clipCount) throws IOException {
        String q = "query($l: String!) {"
                + " user(login: $l) {"
                + "   id login displayName"
                + "   videos(first: " + vodCount + ", type: ARCHIVE, sort: TIME) {"
                + "     edges { node { id title lengthSeconds viewCount publishedAt previewThumbnailURL(width: 640, height: 360) game { displayName } } }"
                + "   }"
                + "   clips(first: " + clipCount + ", criteria: { period: LAST_WEEK }) {"
                + "     edges { node { id slug title durationSeconds viewCount createdAt thumbnailURL broadcaster { login displayName } game { displayName } videoQualities { frameRate quality sourceURL } } }"
                + "   }"
                + " } }";
        JSONObject vars = new JSONObject();
        try { vars.put("l", login); } catch (JSONException ignored) {}
        return gqlRaw(q, vars, null);
    }

    private Item vodToItem(TwitchData.VodInfo v) {
        StringBuilder sub = new StringBuilder();
        sub.append(v.displayName);
        if (!v.gameName.isEmpty()) sub.append(" · ").append(v.gameName);
        if (v.viewCount > 0) sub.append(" · ").append(TwitchData.formatCount(v.viewCount)).append(" views");
        String badge = "VOD · " + TwitchData.formatDuration(v.lengthSeconds);
        Item it = new Item(Item.VIDEO, "vod:" + v.id, v.title.isEmpty() ? (v.displayName + " Broadcast") : v.title,
                sub.toString(), v.thumbnail, badge, "vod:" + v.id);
        it.description = sub.toString();
        it.channel = new Item(Item.CHANNEL, v.login, v.displayName, "", "", "", "ch:" + v.login);
        return it;
    }

    private Item clipToItem(TwitchData.ClipInfo c) {
        StringBuilder sub = new StringBuilder();
        sub.append(c.displayName);
        if (!c.gameName.isEmpty()) sub.append(" · ").append(c.gameName);
        if (c.viewCount > 0) sub.append(" · ").append(TwitchData.formatCount(c.viewCount)).append(" views");
        String badge = "CLIP · " + TwitchData.formatDuration(c.durationSeconds);
        Item it = new Item(Item.VIDEO, "clip:" + c.slug, c.title.isEmpty() ? (c.displayName + " Clip") : c.title,
                sub.toString(), c.thumbnail, badge, "clip:" + c.slug);
        it.description = sub.toString();
        it.channel = new Item(Item.CHANNEL, c.login, c.displayName, "", "", "", "ch:" + c.login);
        return it;
    }

    private List<Item> fetchCategoryStreams(String categoryName, int count) throws IOException {
        String q = "query($n: String!) { game(name: $n) {"
                + "  streams(first: " + count + ", options: {sort: VIEWER_COUNT}) {"
                + "    edges { node { id title viewersCount previewImageURL(width: 640, height: 360) "
                + "      broadcaster { id login displayName profileImageURL(width: 150) } "
                + "      game { id name displayName } } }"
                + "  }"
                + "} }";
        JSONObject vars = new JSONObject();
        try { vars.put("n", categoryName); } catch (JSONException ignored) {}
        JSONObject data = gql(q, vars);
        JSONObject game = data.optJSONObject("game");
        return parseStreams(game == null ? null : game.optJSONObject("streams"));
    }

    private Item fetchSingleChannel(String login) throws IOException {
        if (login.isEmpty()) return null;
        String q = "query($l: String!) { user(login: $l) {"
                + "  id login displayName profileImageURL(width: 150) "
                + "  stream { id title viewersCount previewImageURL(width: 640, height: 360) game { id name displayName } }"
                + "} }";
        JSONObject vars = new JSONObject();
        try { vars.put("l", login); } catch (JSONException ignored) {}
        JSONObject data = gql(q, vars);
        return userNodeToItem(data.optJSONObject("user"));
    }

    private List<Item> resolveFavoriteChannels(boolean includeOffline) {
        List<Item> saved = new ArrayList<>();
        for (Library.Entry e : Library.favorites(app)) {
            if ("twitch".equals(e.service) && e.item != null) {
                String login = channelLogin(e.item);
                if (!login.isEmpty()) saved.add(e.item);
            }
        }
        if (saved.isEmpty()) return saved;

        StringBuilder q = new StringBuilder("{");
        int n = Math.min(saved.size(), 25);
        for (int i = 0; i < n; i++) {
            String login = channelLogin(saved.get(i));
            q.append("u").append(i).append(": user(login: \"").append(jsonEsc(login)).append("\") {")
                    .append(" id login displayName profileImageURL(width: 150)")
                    .append(" stream { id title viewersCount previewImageURL(width: 640, height: 360) game { id name displayName } }")
                    .append(" } ");
        }
        q.append("}");

        List<Item> live = new ArrayList<>();
        List<Item> offline = new ArrayList<>();
        try {
            JSONObject data = gql(q.toString(), null);
            for (int i = 0; i < n; i++) {
                JSONObject u = data.optJSONObject("u" + i);
                Item it = userNodeToItem(u);
                if (it == null) continue;
                if (it.kind == Item.LIVE) live.add(it);
                else if (includeOffline) offline.add(it);
                else offline.add(it);
            }
        } catch (IOException e) {
            Log.w(TAG, "favorites live check failed: " + e.getMessage());
            return saved;
        }
        List<Item> out = new ArrayList<>(live.size() + offline.size());
        out.addAll(live);
        out.addAll(offline);
        return out;
    }

    private List<Item> parseStreams(JSONObject streamsObj) {
        List<Item> out = new ArrayList<>();
        if (streamsObj == null) return out;
        JSONArray edges = streamsObj.optJSONArray("edges");
        if (edges == null) return out;
        for (int i = 0; i < edges.length(); i++) {
            JSONObject edge = edges.optJSONObject(i);
            JSONObject node = edge == null ? null : edge.optJSONObject("node");
            if (node == null) continue;
            JSONObject bc = node.optJSONObject("broadcaster");
            if (bc == null) continue;
            String login = bc.optString("login", "").toLowerCase(Locale.ROOT);
            if (login.isEmpty()) continue;
            String displayName = nonEmpty(bc.optString("displayName", ""), login);
            String title = node.optString("title", "");
            int viewers = node.optInt("viewersCount", 0);
            String preview = node.optString("previewImageURL", "");
            if (preview.isEmpty()) preview = bc.optString("profileImageURL", "");
            JSONObject g = node.optJSONObject("game");
            String gameName = g == null ? "" : nonEmpty(g.optString("displayName", ""), g.optString("name", ""));
            String sub = gameName.isEmpty() ? title : (gameName + (title.isEmpty() ? "" : " · " + title));
            String badge = "LIVE · " + TwitchData.formatCount(viewers);
            Item it = new Item(Item.LIVE, login, displayName, sub, preview, badge, "ch:" + login);
            it.description = title;
            out.add(it);
        }
        return out;
    }

    private List<Item> parseGames(JSONObject gamesObj) {
        List<Item> out = new ArrayList<>();
        if (gamesObj == null) return out;
        JSONArray edges = gamesObj.optJSONArray("edges");
        if (edges == null) return out;
        for (int i = 0; i < edges.length(); i++) {
            JSONObject edge = edges.optJSONObject(i);
            JSONObject node = edge == null ? null : edge.optJSONObject("node");
            if (node == null) continue;
            String id = node.optString("id", "");
            String name = node.optString("name", "");
            String displayName = nonEmpty(node.optString("displayName", ""), name);
            if (name.isEmpty()) continue;
            int viewers = node.optInt("viewersCount", 0);
            String box = node.optString("boxArtURL", "");
            String sub = viewers > 0 ? (TwitchData.formatCount(viewers) + " viewers") : "Category";
            out.add(new Item(Item.PAGE, "cat:" + id, displayName, sub, box,
                    viewers > 0 ? TwitchData.formatCount(viewers) : "", "cat:" + name));
        }
        return out;
    }

    private Item userNodeToItem(JSONObject u) {
        if (u == null) return null;
        String login = u.optString("login", "").toLowerCase(Locale.ROOT);
        if (login.isEmpty()) return null;
        String displayName = nonEmpty(u.optString("displayName", ""), login);
        String avatar = u.optString("profileImageURL", "");
        JSONObject st = u.optJSONObject("stream");
        if (st != null && !st.isNull("id")) {
            String title = st.optString("title", "");
            int viewers = st.optInt("viewersCount", 0);
            String preview = nonEmpty(st.optString("previewImageURL", ""), avatar);
            JSONObject g = st.optJSONObject("game");
            String gameName = g == null ? "" : nonEmpty(g.optString("displayName", ""), g.optString("name", ""));
            String sub = gameName.isEmpty() ? title : (gameName + (title.isEmpty() ? "" : " · " + title));
            Item it = new Item(Item.LIVE, login, displayName, sub, preview, "LIVE · " + TwitchData.formatCount(viewers), "ch:" + login);
            it.description = title;
            return it;
        }
        return new Item(Item.CHANNEL, login, displayName, "Offline · VODs & Clips", avatar, "Offline", "ch:" + login);
    }

    private JSONObject gql(String query, JSONObject variables) throws IOException {
        return gqlWithAuth(query, variables, null);
    }

    private JSONObject gqlWithAuth(String query, JSONObject variables, String oauthToken) throws IOException {
        String resp = gqlRaw(query, variables, oauthToken);
        try {
            JSONObject root = new JSONObject(resp);
            JSONObject data = root.optJSONObject("data");
            return data != null ? data : new JSONObject();
        } catch (JSONException e) {
            throw new IOException("Bad Twitch response: " + e.getMessage());
        }
    }

    private String gqlRaw(String query, JSONObject variables, String oauthToken) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("query", query);
            if (variables != null) body.put("variables", variables);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        Map<String, String> h = new HashMap<>();
        boolean auth = oauthToken != null && !oauthToken.isEmpty();
        h.put("Client-ID", auth ? CLIENT_ID_TV : CLIENT_ID);
        if (auth) h.put("Authorization", "OAuth " + oauthToken);
        h.put("User-Agent", Http.DESKTOP_UA);
        h.put("Content-Type", "application/json");
        return Http.postJson(GQL, h, body.toString());
    }

    private static final class HttpResp {
        final int code;
        final String body;
        HttpResp(int code, String body) { this.code = code; this.body = body; }
    }

    private static HttpResp postForm(String url, String formBody) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(8_000);
        c.setReadTimeout(10_000);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        c.setRequestProperty("User-Agent", Http.DESKTOP_UA);
        byte[] bytes = formBody.getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(bytes);
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream baos = new ByteArrayOutputStream(1024);
        if (is != null) {
            byte[] buf = new byte[2048];
            int n;
            while ((n = is.read(buf)) >= 0) baos.write(buf, 0, n);
            is.close();
        }
        c.disconnect();
        return new HttpResp(code, new String(baos.toByteArray(), StandardCharsets.UTF_8));
    }

    public static String channelLogin(Item it) {
        if (it == null) return "";
        if (it.extra != null && it.extra.startsWith("ch:")) return it.extra.substring(3).toLowerCase(Locale.ROOT).trim();
        if (it.channel != null && it.channel.id != null && !it.channel.id.isEmpty()) {
            return it.channel.id.toLowerCase(Locale.ROOT).trim();
        }
        return it.id == null ? "" : it.id.toLowerCase(Locale.ROOT).trim();
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    private static String nonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : (b == null ? "" : b);
    }

    private static String jsonEsc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
