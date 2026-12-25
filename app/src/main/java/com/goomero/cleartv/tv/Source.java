package com.goomero.cleartv.tv;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A video service behind a native ClearTV screen: its sections, rows, search, playback and account. Every call
 * except the getters runs on a background thread.
 */
public abstract class Source {
    /** Sign-in styles: a code shown on the TV and entered on a phone, or none (the all-services search). */
    public static final int SIGNIN_CODE = 0, SIGNIN_NONE = 1;

    /** A section in the left rail. */
    public static final class Nav {
        public final String id, label;

        public Nav(String id, String label) {
            this.id = id;
            this.label = label;
        }
    }

    /** What to show while a code sign-in waits for the phone. */
    /** A sign-in failure after the code was approved: polling stops and the card shows the message. */
    public static class SignInError extends IOException {
        public SignInError(String m) {
            super(m);
        }
    }

    public static final class Code {
        public final String userCode, url, deviceCode;
        public final int intervalSec;
        public final long expiresAt;

        public Code(String userCode, String url, String deviceCode, int intervalSec, long expiresAt) {
            this.userCode = userCode;
            this.url = url;
            this.deviceCode = deviceCode;
            this.intervalSec = Math.max(2, intervalSec);
            this.expiresAt = expiresAt;
        }
    }

    /** How to play an item: an HLS stream in ClearTV's player, or a web page when the stream is DRM-protected. */
    public static final class Playback {
        /** The stream for ClearTV's own player: an HLS playlist, or a DASH manifest when {@link #dash} is set. */
        public String hls;
        /** {@link #hls} is a DASH manifest (MPD). */
        public boolean dash;
        /** {@link #hls} is a direct progressive video file (e.g. MP4 clip). */
        public boolean progressive;
        /** Widevine license URL for a protected stream, and the headers its license requests need (in memory only). */
        public String drmLicenseUrl;
        public Map<String, String> drmHeaders;
        public Map<String, String> headers;
        public String userAgent;
        public boolean live;
        /** Web player page, used when there is no clear stream (or as the fallback when the stream fails). */
        public String webUrl;
        public boolean webTvUa;
        public String title = "", subtitle = "";
        /** Where the account stopped this title on the service (ms), used when ClearTV has no saved position. */
        public long resumeMs;
        /** Skip-intro and next-episode markers when the service publishes them (ms into the video), else 0. */
        public long introStartMs, introEndMs, creditsMs;
        /** A caption file next to the stream (SRT or WebVTT) and its language name, when the service has one. */
        public String captionsUrl, captionsLabel;
    }

    protected final Context app;
    protected final SharedPreferences prefs;

    protected Source(Context c, String id) {
        app = c.getApplicationContext();
        prefs = app.getSharedPreferences("svc_" + id, Context.MODE_PRIVATE);
    }

    public static Source create(Context c, String id) {
        switch (id) {
            case "youtube":
                return new YouTubeSource(c);
            case "tubi":
                return new TubiSource(c);
            case "prime":
                return new PrimeSource(c);
            case "paramount":
                return new ParamountSource(c);
            case "twitch":
                return new TwitchSource(c);
            case "all":
                return new AllSource(c);
            default:
                throw new IllegalArgumentException("no native source for " + id);
        }
    }

    public abstract String id();

    public abstract String name();

    /** Brand accent (focus ring, progress, highlights) and a second brand colour for the backdrop wash. */
    public abstract int accent();

    public int accent2() {
        return accent();
    }

    /** Asset key of the logo in assets/icons. */
    public abstract String iconKey();

    /** Live and offline followed channels for the Twitch sidebar. Live items first. */
    public List<Item> sidebarFollowedChannels() {
        return sidebarFollowedLive();
    }

    /** Live channels the signed-in account follows, for the left sidebar. Empty when not supported. */
    public List<Item> sidebarFollowedLive() {
        return java.util.Collections.emptyList();
    }

    public abstract List<Nav> navs();

    public abstract Item.Page load(Nav nav) throws IOException;

    /** Next rows of a page (Item.Page.more), or null. */
    public Item.Page more(String token) throws IOException {
        return null;
    }

    /** The next tiles of a row (Item.Shelf.more): a shelf holding only the new tiles and the next token, or null. */
    public Item.Shelf moreRow(String token) throws IOException {
        return null;
    }

    public abstract Item.Page search(String query) throws IOException;

    /**
     * Whether "Go to channel" makes sense for a tile (no network: the menu opens at once). True when the tile knows
     * its channel, series or show, or the service can look it up in {@link #channelOf}.
     */
    public boolean hasChannel(Item it) {
        return it.channel != null;
    }

    /**
     * The title's chapters for the player's chapter bar and Skip sponsor, or null when it has none or the service
     * does not publish them (background thread; may ask the service). Only YouTube has chapters today.
     */
    public ChapterList chapters(Item it) throws IOException {
        return null;
    }

    /** The channel, creator, series or show page of a tile, or null (background thread; may ask the service). */
    public Item channelOf(Item it) throws IOException {
        return it.channel;
    }

    /**
     * Label of the tile menu action that stops the tile's channel (or show) being recommended to the account, or null
     * when the service, the account or the tile has none (no network: the menu opens at once).
     */
    public String hideLabel(Item it) {
        return null;
    }

    /**
     * True when the service has its own "similar titles" data for this tile ("More like this" in the tile and
     * player menus). Answers from the tile alone, never the network.
     */
    public boolean hasSimilar(Item it) {
        return false;
    }

    /**
     * A real playback position (every few seconds, and when leaving), never a hover preview. The default does
     * nothing; a service that learns from what you watch can record it here. Not the main thread.
     */
    public void noteWatch(Item it, long posMs, long durMs) {}

    // ------------------------------------------------------------------------- seen-history

    /** Each service's seen-history, shared by every Source object of that service in this process. */
    private static final Map<String, Seen> SEEN = new HashMap<>();

    /** This service's seen-history (loaded once from its preferences). */
    protected final Seen seen() {
        synchronized (SEEN) {
            Seen s = SEEN.get(id());
            if (s == null) {
                Seen.Tune t = new Seen.Tune();
                t.halfLifeHours = Config.d("seen.halfLifeHours", t.halfLifeHours);
                t.watched = Config.d("seen.watched", t.watched);
                t.max = Config.i("seen.max", t.max);
                s = Seen.parse(prefs.getString("seen_log", ""), t);
                SEEN.put(id(), s);
            }
            return s;
        }
    }

    /** Writes the seen-history back (after a row was built or a watch noted). */
    protected final void saveSeen() {
        prefs.edit().putString("seen_log", seen().serialize()).apply();
    }

    /** How many recommendation pages were built for this service: each one rotates seeds, searches and ties. */
    protected final int nextVisit(String key) {
        synchronized (SEEN) {
            int v = prefs.getInt(key, 0);
            prefs.edit().putInt(key, v + 1).apply();
            return v;
        }
    }

    /**
     * Seen-history keys of a tile: the title (one show's seasons count as one) and its show. YouTube uses the video
     * id and the channel instead.
     */
    protected String[] seenKeys(Item it) {
        if (it == null) return new String[0];
        String t = "t:" + Similar.titleKey(it.title);
        if (it.channel != null && !it.channel.title.isEmpty()) return new String[]{t, "t:" + Similar.titleKey(it.channel.title)};
        return new String[]{t};
    }

    /** A real watch of at least 30 s (the player's progress save): each {@link #seenKeys} entry counts as watched. */
    public final void markWatched(Item it, long posMs) {
        if (it == null || posMs < 30_000) return;
        String[] keys = seenKeys(it);
        if (keys.length == 0 || seen().wasWatched(keys[0])) return;
        long now = System.currentTimeMillis();
        for (String k : keys) seen().watched(k, now);
        saveSeen();
    }

    /** The service's own similar titles for the tile (background thread). */
    public Item.Page similar(Item it) throws IOException {
        throw new IOException(name() + " has no similar titles.");
    }

    /** Receives a first, partial "More like this" page while the rest is still being gathered (background thread). */
    public interface Progress {
        void partial(Item.Page p);
    }

    /**
     * {@link #similar(Item)} that may hand a first page to {@code progress} as soon as the title's own list is in,
     * before the slower second round; the page returned is the complete one.
     */
    public Item.Page similar(Item it, Progress progress) throws IOException {
        return similar(it);
    }

    /**
     * "More like this" for a title service, split in two: <b>More like this title</b> (the nearest titles of any
     * kind) and <b>Similar shows</b> (series, the closest thing these services have to a channel), then the rest
     * as a grid. {@code found} is best first. The source title, its show and repeats are left out (one tile per
     * title; the source's own show at most twice, last). Titles shown on earlier visits or watched are pushed down
     * by the seen-history and near-equal ones reshuffle each visit, so the rows change; the front of each row is
     * recorded as shown. An empty page says so.
     */
    protected Item.Page similarPage(Item of, List<Item> found) {
        String name = name();
        Item.Page p = new Item.Page();
        java.util.Set<String> ids = new java.util.HashSet<>();
        ids.add(of.id);
        String showId = of.channel != null && !of.channel.id.isEmpty() ? of.channel.id : null;
        if (showId != null) ids.add(showId);
        String self = Similar.titleKey(of.title);
        String show = of.channel != null && !of.channel.title.isEmpty() ? Similar.titleKey(of.channel.title) : null;
        java.util.Set<String> titles = new java.util.HashSet<>();
        final List<Item> fresh = new java.util.ArrayList<>();
        List<Item> same = new java.util.ArrayList<>();
        for (Item x : found) {
            if (x == null || !ids.add(x.id)) continue;
            String k = Similar.titleKey(x.title);
            if (k.equals(self) || k.equals(show)) {
                if (same.size() < 2) same.add(x);
            } else if (titles.add(k)) {
                fresh.add(x);
            }
        }
        if (fresh.isEmpty() && same.isEmpty()) {
            p.empty = name + " lists nothing similar for this title.";
            return p;
        }
        final long now = System.currentTimeMillis();
        int visit = nextVisit("similar_visit");
        final java.util.Map<Item, Integer> rank = new java.util.IdentityHashMap<>();
        for (int i = 0; i < fresh.size(); i++) rank.put(fresh.get(i), i);
        List<Item> ordered = seen().order(fresh, new Seen.Keyed<Item>() {
            @Override
            public String key(Item x) {
                return "t:" + Similar.titleKey(x.title);
            }

            @Override
            public double score(Item x) {
                return 1.0 / (1 + 0.08 * rank.get(x));
            }
        }, now, Config.d("seen.strength", 1.2), Config.d("seen.spread", 0.3), visit);
        int maxFirst = Config.i("similar.titleRow", 16);
        int series = countKind(ordered, Item.SERIES), other = ordered.size() - series;
        List<Item> first = new java.util.ArrayList<>(), shows = new java.util.ArrayList<>(), rest = new java.util.ArrayList<>();
        if (series >= 3 && other >= 3) {
            // films and episodes lead the first row, the shows get their own
            for (Item x : ordered) {
                if (x.kind == Item.SERIES) (shows.size() < 20 ? shows : rest).add(x);
                else (first.size() < maxFirst ? first : rest).add(x);
            }
        } else if (series >= 10) {
            // nearly all shows: the closest few lead, the next ones are the shows row
            for (Item x : ordered) {
                if (first.size() < 8) first.add(x);
                else if (shows.size() < 16) shows.add(x);
                else rest.add(x);
            }
        } else {
            for (Item x : ordered) (first.size() < maxFirst ? first : rest).add(x);
        }
        if (first.isEmpty()) {
            first.addAll(shows);
            shows.clear();
        }
        if (rest.isEmpty()) first.addAll(same);
        else rest.addAll(same);
        p.shelves.add(new Item.Shelf("More like this title", first));
        if (!shows.isEmpty()) p.shelves.add(new Item.Shelf("Similar shows", shows));
        if (!rest.isEmpty()) p.shelves.add(new Item.Shelf("More titles like " + (of.kind == Item.VIDEO && show != null ? of.channel.title : of.title), rest));
        p.grid = p.shelves.size() - 1;
        for (int i = 0; i < first.size() && i < 8; i++) seen().shown("t:" + Similar.titleKey(first.get(i).title), now);
        for (int i = 0; i < shows.size() && i < 6; i++) seen().shown("t:" + Similar.titleKey(shows.get(i).title), now);
        saveSeen();
        return p;
    }

    private static int countKind(List<Item> l, int kind) {
        int n = 0;
        for (Item x : l) if (x.kind == kind) n++;
        return n;
    }

    /**
     * {@code n} entries of {@code pool} starting at a place that moves with {@code visit}, so successive pages
     * widen from different titles; the first entry is always kept when {@code keepFirst}.
     */
    static <T> List<T> rotate(List<T> pool, int n, int visit, boolean keepFirst) {
        if (pool == null || pool.isEmpty() || n <= 0) return new java.util.ArrayList<T>();
        if (pool.size() <= n) return new java.util.ArrayList<T>(pool);
        return rotate(pool, n, visit, keepFirst ? 1 : 0);
    }

    /**
     * As {@link #rotate(List, int, int, boolean)}, keeping the first {@code keep} entries on every visit and
     * rotating only the rest. {@code keep} of 2 leaves the two strongest seeds in place.
     */
    static <T> List<T> rotate(List<T> pool, int n, int visit, int keep) {
        List<T> out = new java.util.ArrayList<>();
        if (pool == null || pool.isEmpty() || n <= 0) return out;
        int head = Math.max(0, Math.min(keep, Math.min(n, pool.size())));
        for (int i = 0; i < head; i++) out.add(pool.get(i));
        if (out.size() >= n || head >= pool.size()) return out;
        int span = pool.size() - head;
        int take = n - out.size();
        int start = Math.floorMod(visit * Math.max(1, take), span);
        for (int i = 0; out.size() < n && i < span; i++) out.add(pool.get(head + (start + i) % span));
        return out;
    }

    /**
     * Fetches a tile's menu when the service sends it only on request (background thread, when the menu opens);
     * true when {@link #hideLabel} now offers the action.
     */
    public boolean resolveHide(Item it) throws IOException {
        return false;
    }

    /** Sends that action for the account (background thread); returns the service's undo token, or null when it gives none. */
    public String hide(Item it) throws IOException {
        throw new IOException(name() + " can't do that.");
    }

    /** Takes a {@link #hide} back with its undo token (background thread). */
    public void undoHide(String undoToken) throws IOException {
        throw new IOException(name() + " can't undo that.");
    }

    /**
     * The channel a tile belongs to as {id, name} (either may be empty, not both), for ClearTV's own list of hidden
     * channels ({@link HiddenChannels}); null where the service has no channels or the tile shows none.
     */
    public String[] channelKey(Item x) {
        return null;
    }

    /** Label of the "Go to channel" action for this service ("Go to show" where the page is a show). */
    public String channelLabel() {
        return "Go to channel";
    }

    /** Contents of a PAGE, CHANNEL or SERIES tile. */
    public abstract Item.Page open(Item item) throws IOException;

    public abstract Playback play(Item item) throws IOException;

    /** Whether OK on this tile opens the shared title page (detail) rather than playing or browsing. */
    public boolean opensDetail(Item item) {
        return item.kind == Item.SERIES;
    }

    /**
     * The shared title page for a tile: header from the tile (artwork, synopsis, Play), seasons as a selector and
     * episodes as a grid. Services with richer title data (Prime Video) override it.
     */
    public Item.Page openDetail(Item item) throws IOException {
        Item.Page p;
        if (item.kind == Item.VIDEO) {
            p = new Item.Page();
        } else {
            p = open(item);
        }
        Item.Detail d = new Item.Detail();
        d.title = item.title;
        d.meta = item.subtitle;
        d.synopsis = item.description;
        d.image = item.image;
        p.detail = d;
        if (item.kind == Item.VIDEO) {
            d.play = item;
            return p;
        }
        List<Item.Shelf> eps = new java.util.ArrayList<>();
        for (Item.Shelf s : p.shelves) if (!s.items.isEmpty()) eps.add(s);
        if (eps.size() > 1) {
            // one shelf per season (Tubi): the selector switches between them without reloading
            for (Item.Shelf s : eps) p.seasons.add(new Item.Season(s.title, null, s));
            p.season = 0;
            p.shelves.clear();
            p.shelves.add(eps.get(0));
            p.grid = 0;
        } else if (eps.size() == 1) {
            p.grid = 0;
        }
        if (!eps.isEmpty()) {
            Item first = eps.get(0).items.get(0);
            d.play = first;
            d.playLabel = "Play " + shortEpisode(first.title);
        } else if (p.empty.isEmpty()) {
            p.empty = "Nothing to watch on this page.";
        }
        return p;
    }

    /** Adds or removes a title page's title from the account's watchlist; returns the new Detail.WL_ state. */
    public int toggleWatchlist(Item.Detail d) throws IOException {
        throw new IOException(name() + " has no watchlist here.");
    }

    /** "E1" from "E1 · Pilot", else "first episode". */
    static String shortEpisode(String title) {
        int dot = title.indexOf(" · ");
        return dot > 0 && dot <= 5 && title.startsWith("E") ? title.substring(0, dot) : "first episode";
    }

    /** Search suggestions shown before anything is typed, or null. */
    public String searchHint() {
        return "Search " + name();
    }

    // ------------------------------------------------------------------------------------- account

    public abstract int signInKind();

    public Code startCode() throws IOException {
        throw new IOException("no code sign-in");
    }

    /** True once the code was approved and the session is stored; false while still waiting. */
    public boolean pollCode(Code c) throws IOException {
        throw new IOException("no code sign-in");
    }

    /** Domains a service's web player may visit. */
    public String[] webDomains() {
        return new String[0];
    }

    public abstract boolean signedIn();

    /** Renews the stored session ahead of time (background thread at start-up); no-op when signed out. */
    public void refreshSession() throws IOException {}

    /**
     * The account's own history or "continue watching" row when signed in (background thread), for home's
     * Continue watching; empty when the service has none or nobody is signed in.
     */
    public List<Item> history() throws IOException {
        if (!signedIn()) return new java.util.ArrayList<>();
        // the account's own section ("My Stuff"), then home: the row titled continue/keep watching or history
        for (Nav n : navs()) {
            String l = n.label.toLowerCase(java.util.Locale.ROOT);
            if (l.contains("my stuff") || l.contains("history") || l.contains("continue")) {
                List<Item> r = historyRow(load(n));
                if (!r.isEmpty()) return r;
            }
        }
        return historyRow(load(navs().get(0)));
    }

    /** The account's saved list when signed in (background thread): the nav or row named watchlist / my list / watch later. */
    public List<Item> watchlist() throws IOException {
        List<Item> out = new java.util.ArrayList<>();
        if (!signedIn()) return out;
        for (Nav n : navs()) {
            String l = n.label.toLowerCase(java.util.Locale.ROOT) + " " + n.id.toLowerCase(java.util.Locale.ROOT);
            if (!(l.contains("watchlist") || l.contains("my list") || l.contains("watch later") || l.contains("my stuff") || l.contains("library"))) continue;
            Item.Page p = load(n);
            for (Item.Shelf s : p.shelves) {
                String t = s.title.toLowerCase(java.util.Locale.ROOT);
                if (t.contains("watchlist") || t.contains("my list") || t.contains("watch later")) return s.items;
            }
            if (l.contains("watchlist") || l.contains("my list") || l.contains("watch later")) {
                for (Item.Shelf s : p.shelves) for (Item it : s.items) if (it.kind != Item.PAGE && out.size() < 12) out.add(it);
                if (!out.isEmpty()) return out;
            }
        }
        return out;
    }

    static List<Item> historyRow(Item.Page p) {
        for (Item.Shelf s : p.shelves) {
            String t = s.title.toLowerCase(java.util.Locale.ROOT);
            if (!s.items.isEmpty() && (t.contains("continue watching") || t.contains("keep watching")
                    || t.contains("history") || t.contains("resume"))) return s.items;
        }
        return new java.util.ArrayList<>();
    }

    /** "Signed in as ..." detail, or empty. */
    public String accountLabel() {
        return prefs.getString("account", "");
    }

    public abstract void signOut();

    /**
     * What the sign-in QR code opens on the phone: the activation page from the config, with the code filled in
     * where the page accepts it ({code}), else the page shown on the card.
     */
    public String codeQrUrl(Code c) {
        String page = c.url.startsWith("http") ? c.url : "https://" + c.url;
        String t = Config.s(id() + ".activateQr", page);
        return t.replace("{code}", android.net.Uri.encode(c.userCode));
    }

    /** Small picture of the signed-in account (URL), or empty. */
    public String accountAvatar() {
        return prefs.getString("avatar", "");
    }

    // ------------------------------------------------------------------------------------ profiles

    /** A viewer profile of the signed-in account (Prime Video profiles, YouTube channels). */
    public static final class Profile {
        public final String id, name, avatar;
        public final boolean kids, active;
        /** Title of the PIN question when the profile is locked, else empty. */
        public final String pinTitle;
        /** Service data needed to switch to it (JSON). */
        public final String data;

        public Profile(String id, String name, String avatar, boolean kids, boolean active, String pinTitle, String data) {
            this.id = id;
            this.name = name == null || name.isEmpty() ? "Profile" : name;
            this.avatar = avatar == null ? "" : avatar;
            this.kids = kids;
            this.active = active;
            this.pinTitle = pinTitle == null ? "" : pinTitle;
            this.data = data == null ? "" : data;
        }

        public boolean locked() {
            return !pinTitle.isEmpty();
        }
    }

    /** Thrown by {@link #selectProfile} when the profile needs its PIN first. */
    public static final class PinNeeded extends IOException {
        public PinNeeded(String title) {
            super(title);
        }
    }

    /**
     * Whether a hover preview of this tile plays as muted video: true only where play() gives a clear HLS stream
     * ClearTV plays natively (no web player, no DRM). Every other tile gets the artwork preview.
     */
    public boolean previewVideo(Item item) {
        return false;
    }

    /**
     * When previewPlayback has no clear stream: an HTML page whose muted, ad-blocked web player previews the tile
     * (YouTube's embed), or null for the artwork card.
     */
    public String previewWebPage(Item item) {
        return null;
    }

    /** The stream a hover preview plays (no side effects: never records history). Defaults to play(). */
    public Playback previewPlayback(Item item) throws IOException {
        return play(item);
    }

    /** Whether the service has profiles to pick from once signed in. */
    public boolean hasProfiles() {
        return false;
    }

    /** The account's profiles, the active one marked (background thread); empty when signed out. */
    public List<Profile> profiles() throws IOException {
        return new java.util.ArrayList<>();
    }

    /**
     * Makes the profile the one used for rows, watchlist, history and playback (background thread). {@code pin}
     * is null on the first try; a locked profile then throws {@link PinNeeded}.
     */
    public void selectProfile(Profile p, String pin) throws IOException {
        throw new IOException(name() + " has no profiles.");
    }

    /** Name of the profile ClearTV uses, or empty (the account's default). */
    public String profileName() {
        return prefs.getString("profile_name", "");
    }

    public String profileId() {
        return prefs.getString("profile_id", "");
    }

    /** "Ask every time": the picker opens whenever the service screen opens. */
    public boolean askProfile() {
        return prefs.getBoolean("profile_ask", false);
    }

    public void setAskProfile(boolean ask) {
        prefs.edit().putBoolean("profile_ask", ask).apply();
    }

    protected void rememberProfile(Profile p) {
        prefs.edit().putString("profile_id", p.id).putString("profile_name", p.name).putString("profile_avatar", p.avatar).apply();
    }

    protected void forgetProfile() {
        prefs.edit().remove("profile_id").remove("profile_name").remove("profile_avatar").apply();
    }

    /** Instructions shown with the sign-in code. */
    public String codeHelp() {
        return "On your phone or computer, go to";
    }
}
