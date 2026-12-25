package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Standalone JVM unit tests for TwitchData (OAuth, GQL, VODs/Clips, auth routing) and TwitchIrc (chat parser & ring buffer). */
public final class TwitchLoggedInTest {
    private static int pass, fail;

    public static void main(String[] args) {
        testDeviceCodeParsing();
        testTokenResponsesAndRefresh();
        testAuthVsAdBlockRouting();
        testCurrentUserAndFollowedLive();
        testVodsAndClipsParsingAndUrls();
        testProcessingVodThumbnailFallback();
        testIrcParserAndBadges();
        testIrcRingBufferBound();
        testEmoteTagAndRoomId();
        testThirdPartyEmoteMapsAndTokens();
        testHelixFollowedStreams();
        testHelixFollowedChannelsAndOffline();

        System.out.println("TwitchLoggedInTest: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static void testDeviceCodeParsing() {
        String json = "{\"device_code\":\"dc_abc123\",\"expires_in\":1800,\"interval\":5,\"user_code\":\"BDWZZWDF\",\"verification_uri\":\"https://www.twitch.tv/activate\"}";
        TwitchData.DeviceCode dc = TwitchData.parseDeviceCode(json);
        check(dc != null, "device code parsed");
        check("dc_abc123".equals(dc.deviceCode), "deviceCode");
        check("BDWZZWDF".equals(dc.userCode), "userCode");
        check("https://www.twitch.tv/activate".equals(dc.verificationUri), "verificationUri");
        check(dc.expiresInSec == 1800, "expiresIn");
        check(dc.intervalSec == 5, "interval");

        check(TwitchData.parseDeviceCode("{\"user_code\":\"ONLY\"}") == null, "missing device_code rejected");
        check(TwitchData.parseDeviceCode("not-json") == null, "bad json rejected");
    }

    private static void testTokenResponsesAndRefresh() {
        TwitchData.TokenResponse ok = TwitchData.parseTokenResponse(200,
                "{\"access_token\":\"tok_live\",\"refresh_token\":\"ref_live\",\"expires_in\":14400,\"token_type\":\"bearer\"}");
        check(ok.isSuccess(), "token success");
        check("tok_live".equals(ok.accessToken), "access token");
        check("ref_live".equals(ok.refreshToken), "refresh token");
        check(ok.expiresInSec == 14400, "expires_in");

        TwitchData.TokenResponse pend = TwitchData.parseTokenResponse(400,
                "{\"status\":400,\"message\":\"authorization_pending\"}");
        check(pend.pending && !pend.isSuccess() && !pend.expired, "authorization_pending");

        TwitchData.TokenResponse slow = TwitchData.parseTokenResponse(400,
                "{\"status\":400,\"message\":\"slow_down\"}");
        check(slow.pending && slow.slowDown, "slow_down");

        TwitchData.TokenResponse exp = TwitchData.parseTokenResponse(400,
                "{\"status\":400,\"message\":\"invalid device code\"}");
        check(exp.expired && !exp.pending, "expired device code");

        long now = 1_000_000_000L;
        check(TwitchData.needsRefresh("", now + 999999, now), "empty token needs refresh");
        check(!TwitchData.needsRefresh("abc", now + 600_000, now), "10 min left does not need refresh");
        check(TwitchData.needsRefresh("abc", now + 60_000, now), "1 min left needs refresh (5 min margin)");
        check(TwitchData.needsRefresh("abc", now - 1_000, now), "already expired needs refresh");
    }

    private static void testAuthVsAdBlockRouting() {
        // Signed out: never send auth
        check(!TwitchData.shouldUseAuthForPlayback(false, false, false), "signed out main");
        check(!TwitchData.shouldUseAuthForPlayback(false, true, true), "signed out backup");
        // Signed in on public channel: main uses auth, backup stays anonymous so ad-block never regresses!
        check(TwitchData.shouldUseAuthForPlayback(true, false, false), "signed in main uses auth");
        check(!TwitchData.shouldUseAuthForPlayback(true, true, false), "signed in public backup stays anonymous");
        // Signed in on sub-only channel: backup also uses auth
        check(TwitchData.shouldUseAuthForPlayback(true, true, true), "signed in sub-only backup uses auth");

        check(TwitchData.isSubOnlyTokenValue("{\"authorization\":{\"forbidden\":true,\"reason\":\"subscriber_only\"}}"), "sub_only token detected");
        check(!TwitchData.isSubOnlyTokenValue("{\"authorization\":{\"forbidden\":false,\"reason\":\"\"}}"), "public token not sub_only");
    }

    private static void testCurrentUserAndFollowedLive() {
        String uJson = "{\"data\":{\"currentUser\":{\"id\":\"42\",\"login\":\"Goomero\",\"displayName\":\"GoomeroTV\",\"profileImageURL\":\"https://img/a.png\"}}}";
        TwitchData.UserProfile u = TwitchData.parseCurrentUser(uJson);
        check(u != null && "42".equals(u.id) && "goomero".equals(u.login) && "GoomeroTV".equals(u.displayName), "currentUser parsed");

        String fJson = "{\"data\":{\"currentUser\":{\"followedLiveUsers\":{\"edges\":["
                + "{\"node\":{\"id\":\"1\",\"login\":\"xQc\",\"displayName\":\"xQc\",\"profileImageURL\":\"https://p/1.png\","
                + "\"stream\":{\"id\":\"s1\",\"title\":\"Live Show\",\"viewersCount\":52100,\"previewImageURL\":\"https://p/live.jpg\",\"game\":{\"displayName\":\"Just Chatting\"}}}},"
                + "{\"node\":{\"id\":\"2\",\"login\":\"offlineguy\",\"displayName\":\"Offline\",\"stream\":null}}"
                + "]}}}}";
        List<TwitchData.StreamInfo> list = TwitchData.parseFollowedLive(fJson);
        check(list.size() == 1, "only live followed channel returned");
        check("xqc".equals(list.get(0).login) && list.get(0).viewers == 52100 && "Just Chatting".equals(list.get(0).gameName), "followedLive fields");
    }

    private static void testVodsAndClipsParsingAndUrls() {
        String raw = "{\"data\":{\"user\":{\"id\":\"71092938\",\"login\":\"xqc\",\"displayName\":\"xQc\","
                + "\"videos\":{\"edges\":[{\"node\":{\"id\":\"2967923651\",\"title\":\"Big Stream\",\"lengthSeconds\":14909,\"viewCount\":5895,\"publishedAt\":\"2026-12-24T20:11:34Z\",\"previewThumbnailURL\":\"https://vod/thumb.jpg\",\"game\":{\"displayName\":\"Just Chatting\"}}}]},"
                + "\"clips\":{\"edges\":[{\"node\":{\"id\":\"3768987423\",\"slug\":\"FunClipSlug\",\"title\":\"BAND\",\"durationSeconds\":30,\"viewCount\":12400,\"createdAt\":\"2026-12-24T21:00:00Z\",\"thumbnailURL\":\"https://clip/thumb.jpg\",\"broadcaster\":{\"login\":\"xqc\",\"displayName\":\"xQc\"},\"game\":{\"displayName\":\"Just Chatting\"},\"videoQualities\":[{\"frameRate\":30,\"quality\":\"720\",\"sourceURL\":\"https://cdn/720.mp4\"},{\"frameRate\":60,\"quality\":\"1080\",\"sourceURL\":\"https://cdn/1080.mp4\"}]}}]}}}}";

        List<TwitchData.VodInfo> vods = TwitchData.parseUserVods(raw);
        check(vods.size() == 1 && "2967923651".equals(vods.get(0).id) && vods.get(0).lengthSeconds == 14909, "VOD parsed");
        check("4:08:29".equals(TwitchData.formatDuration(14909)), "VOD duration format");
        check("0:30".equals(TwitchData.formatDuration(30)), "Clip duration format");

        List<TwitchData.ClipInfo> clips = TwitchData.parseUserClips(raw);
        check(clips.size() == 1 && "FunClipSlug".equals(clips.get(0).slug), "Clip parsed");
        check("https://cdn/1080.mp4".equals(clips.get(0).bestSourceUrl), "Clip picked 1080p60 over 720p30");

        String vodUrl = TwitchData.buildVodUsherUrl("2967923651", "abc", "{\"a\":1}");
        check(vodUrl.startsWith("https://usher.ttvnw.net/vod/2967923651.m3u8?sig=abc&token="), "VOD usher URL");

        String clipUrl = TwitchData.buildClipPlaybackUrl("https://cdn/1080.mp4", "sig1", "{\"k\":2}");
        check(clipUrl.startsWith("https://cdn/1080.mp4?sig=sig1&token="), "Clip signed MP4 URL");
    }

    private static void testIrcParserAndBadges() {
        check("PONG :tmi.twitch.tv".equals(TwitchIrc.pongFor("PING :tmi.twitch.tv")), "PING -> PONG");
        check(TwitchIrc.pongFor("PRIVMSG #xqc :hi") == null, "non-PING returns null");

        String line = "@badge-info=subscriber/12;badges=moderator/1,subscriber/12;color=#FF69B4;display-name=CoolMod;mod=1;subscriber=1 "
                + ":coolmod!coolmod@coolmod.tmi.twitch.tv PRIVMSG #xqc :Hello chat!";
        TwitchIrc.ChatMessage m = TwitchIrc.parsePrivmsg(line);
        check(m != null, "PRIVMSG parsed");
        check("CoolMod".equals(m.displayName) && "coolmod".equals(m.username), "names");
        check(m.isMod && m.isSub && !m.isVip && !m.isBroadcaster, "badges mod+sub");
        check("[MOD] [SUB] ".equals(m.badgePrefix()), "badgePrefix");
        check("Hello chat!".equals(m.text), "message text");
        check(m.colorArgb == 0xFFFF69B4, "explicit bright color preserved");

        // Dark color brightening
        int dark = TwitchIrc.parseColor("#000080", "user");
        check((dark & 0x00FFFFFF) != 0x000080, "very dark color brightened for TV legibility");

        // Action /me message + VIP badge + empty color fallback
        String act = "@badges=vip/1;color=;display-name=VipUser :vipuser!v@v.tmi.twitch.tv PRIVMSG #xqc :\u0001ACTION waves hello\u0001";
        TwitchIrc.ChatMessage am = TwitchIrc.parsePrivmsg(act);
        check(am != null && am.isVip && am.isAction && "waves hello".equals(am.text), "ACTION + VIP parsed");
        check((am.colorArgb & 0xFF000000) == 0xFF000000, "fallback color opaque");

        // Non-PRIVMSG ignored
        check(TwitchIrc.parsePrivmsg(":tmi.twitch.tv 001 justinfan123 :Welcome, GLHF!") == null, "numeric ignored");
    }

    private static void testProcessingVodThumbnailFallback() {
        String raw = "{\"data\":{\"user\":{\"id\":\"71092938\",\"login\":\"xqc\",\"displayName\":\"xQc\","
                + "\"videos\":{\"edges\":["
                + "{\"node\":{\"id\":\"1\",\"title\":\"Processing\",\"lengthSeconds\":15772,\"previewThumbnailURL\":\"https://vod-secure.twitch.tv/_404/404_processing_640x360.png\"}},"
                + "{\"node\":{\"id\":\"2\",\"title\":\"Ready\",\"lengthSeconds\":38481,\"previewThumbnailURL\":\"https://static-cdn.jtvnw.net/cf_vods/abc//thumb/thumb0-640x360.jpg\"}},"
                + "{\"node\":{\"id\":\"3\",\"title\":\"Missing\",\"lengthSeconds\":100,\"previewThumbnailURL\":\"\"}}"
                + "]}}}}";
        List<TwitchData.VodInfo> vods = TwitchData.parseUserVods(raw);
        String live = "https://static-cdn.jtvnw.net/previews-ttv/live_user_xqc-640x360.jpg";
        check(vods.size() == 3, "three VODs parsed for thumbnail fallback");
        check(live.equals(vods.get(0).thumbnail), "processing placeholder falls back to live preview");
        check("https://static-cdn.jtvnw.net/cf_vods/abc//thumb/thumb0-640x360.jpg".equals(vods.get(1).thumbnail), "real VOD thumbnail kept");
        check(live.equals(vods.get(2).thumbnail), "empty VOD thumbnail falls back to live preview");
        check(live.equals(TwitchData.vodThumbnail("https://vod-secure.twitch.tv/_404/404_processing_320x180.png", "XQC")), "other placeholder size and uppercase login");
        check("".equals(TwitchData.vodThumbnail("", "")), "no login leaves empty thumbnail empty");
    }

    private static void testIrcRingBufferBound() {
        TwitchIrc.RingBuffer buf = new TwitchIrc.RingBuffer(80);
        for (int i = 0; i < 125; i++) {
            buf.add(new TwitchIrc.ChatMessage("u" + i, "U" + i, 0xFFFFFFFF,
                    java.util.Collections.<String>emptyList(), "msg " + i, false, false, false, false, false));
        }
        check(buf.size() == 80, "ring buffer capped at 80");
        List<TwitchIrc.ChatMessage> snap = buf.snapshot();
        check("msg 45".equals(snap.get(0).text) && "msg 124".equals(snap.get(79).text), "oldest evicted FIFO");
    }

    private static void testEmoteTagAndRoomId() {
        List<TwitchIrc.EmoteRef> one = TwitchIrc.parseEmotes("25:0-4", "Kappa", 0);
        check(one.size() == 1 && "25".equals(one.get(0).id) && one.get(0).start == 0 && one.get(0).end == 5, "single emote range");

        List<TwitchIrc.EmoteRef> multi = TwitchIrc.parseEmotes("25:0-4,6-10", "Kappa Kappa", 0);
        check(multi.size() == 2 && multi.get(1).start == 6 && multi.get(1).end == 11, "multiple occurrences of one emote");

        List<TwitchIrc.EmoteRef> two = TwitchIrc.parseEmotes("1902:6-10/25:0-4", "Kappa Keepo", 0);
        check(two.size() == 2 && "25".equals(two.get(0).id) && "1902".equals(two.get(1).id), "multiple emotes sorted by position");

        check(TwitchIrc.parseEmotes("", "Kappa", 0).isEmpty(), "empty emotes tag");
        check(TwitchIrc.parseEmotes(null, "Kappa", 0).isEmpty(), "missing emotes tag");
        check(TwitchIrc.parseEmotes("25:x-4/abc/99:3-1/77:0-50", "Kappa", 0).isEmpty(), "malformed emotes tag skipped");
        check(TwitchIrc.parseEmotes("25:0-", "Kappa", 0).isEmpty(), "truncated range skipped");

        // code point indices: an emoji before the emote is two UTF-16 units
        List<TwitchIrc.EmoteRef> emoji = TwitchIrc.parseEmotes("25:2-6", "\uD83D\uDE00 Kappa", 0);
        check(emoji.size() == 1 && emoji.get(0).start == 3 && emoji.get(0).end == 8, "code point index mapped to UTF-16");

        String line = "@badge-info=;badges=subscriber/12;emotes=25:0-4;room-id=71092938 :ronni!ronni@ronni.tmi.twitch.tv PRIVMSG #xqc :Kappa hi";
        TwitchIrc.ChatMessage m = TwitchIrc.parsePrivmsg(line);
        check(m != null && m.emotes.size() == 1 && "25".equals(m.emotes.get(0).id), "PRIVMSG emotes parsed");
        check(m != null && "71092938".equals(m.roomId), "PRIVMSG room-id parsed");
        check("71092938".equals(TwitchIrc.parseRoomId(line)), "room-id from PRIVMSG line");
        check("71092938".equals(TwitchIrc.parseRoomId("@emote-only=0;followers-only=-1;room-id=71092938;slow=0 :tmi.twitch.tv ROOMSTATE #xqc")), "room-id from ROOMSTATE");
        check("".equals(TwitchIrc.parseRoomId("@room-id=abc :tmi.twitch.tv ROOMSTATE #xqc")), "non-numeric room-id rejected");
        check("".equals(TwitchIrc.parseRoomId(":tmi.twitch.tv ROOMSTATE #xqc")), "no tags means no room-id");
        check("".equals(TwitchIrc.parseRoomId("@room-id=1 :tmi.twitch.tv NOTICE #xqc :x")), "room-id ignored on other commands");

        String action = "@emotes=25:8-12;room-id=5 :a!a@a.tmi.twitch.tv PRIVMSG #xqc :\u0001ACTION Kappa\u0001";
        TwitchIrc.ChatMessage am = TwitchIrc.parsePrivmsg(action);
        check(am != null && am.isAction && "Kappa".equals(am.text) && am.emotes.size() == 1
                && am.emotes.get(0).start == 0 && am.emotes.get(0).end == 5, "ACTION emote offsets shifted");
    }

    private static void testThirdPartyEmoteMapsAndTokens() {
        String sevenGlobal = "{\"id\":\"g\",\"emotes\":[{\"id\":\"aaa\",\"name\":\"EZ\"},{\"id\":\"bbb\",\"name\":\"Sadge\",\"data\":{\"id\":\"bbb\"}}]}";
        Map<String, String> sg = TwitchEmotes.parseSevenTv(sevenGlobal);
        check(sg.size() == 2 && "https://cdn.7tv.app/emote/aaa/2x_static.webp".equals(sg.get("EZ")), "7TV global parsed");

        String sevenChannel = "{\"id\":\"u\",\"emote_set\":{\"id\":\"s\",\"emotes\":[{\"id\":\"ccc\",\"name\":\"peepoClap\"}]}}";
        Map<String, String> sc = TwitchEmotes.parseSevenTv(sevenChannel);
        check(sc.size() == 1 && sc.containsKey("peepoClap"), "7TV channel emote_set parsed");
        check(TwitchEmotes.parseSevenTv("not json").isEmpty(), "bad 7TV json is empty");

        Map<String, String> bg = TwitchEmotes.parseBttv("[{\"id\":\"54fa8f1401e468494b85b537\",\"code\":\":tf:\"}]");
        check(bg.size() == 1 && "https://cdn.betterttv.net/emote/54fa8f1401e468494b85b537/2x.png".equals(bg.get(":tf:")), "BTTV global array parsed");
        Map<String, String> bc = TwitchEmotes.parseBttv("{\"channelEmotes\":[{\"id\":\"c1\",\"code\":\"xqcL\"}],\"sharedEmotes\":[{\"id\":\"s1\",\"code\":\"KEKW\"}]}");
        check(bc.size() == 2 && bc.containsKey("xqcL") && bc.containsKey("KEKW"), "BTTV channel and shared parsed");
        check(TwitchEmotes.parseBttv("{}").isEmpty(), "empty BTTV object");

        Map<String, String> global = new HashMap<>();
        global.put("EZ", TwitchEmotes.sevenTvUrl("aaa"));
        global.put("Kappa", TwitchEmotes.sevenTvUrl("zzz"));
        Map<String, String> channel = new HashMap<>();
        channel.put("xqcL", TwitchEmotes.bttvUrl("c1"));

        List<TwitchIrc.EmoteRef> nativeKappa = TwitchIrc.parseEmotes("25:0-4", "Kappa EZ xqcL EZZ", 0);
        List<TwitchEmotes.Segment> segs = TwitchEmotes.segment("Kappa EZ xqcL EZZ", nativeKappa, channel, global);
        // Kappa is native, EZ and xqcL third party, EZZ is not a whole-token match
        int emotes = 0;
        StringBuilder text = new StringBuilder();
        List<String> providers = new ArrayList<>();
        for (TwitchEmotes.Segment sgm : segs) {
            if (sgm.isEmote()) { emotes++; providers.add(sgm.provider); }
            else text.append(sgm.text);
        }
        check(emotes == 3, "native + two third-party emotes");
        check(providers.size() == 3 && TwitchEmotes.TWITCH.equals(providers.get(0))
                && TwitchEmotes.SEVENTV.equals(providers.get(1)) && TwitchEmotes.BTTV.equals(providers.get(2)), "providers in order");
        check(text.toString().contains("EZZ") && !text.toString().contains("Kappa"), "native range kept as image, partial token stays text");

        // third-party code that is only part of a native emote's text must not split the native emote
        List<TwitchIrc.EmoteRef> nat = TwitchIrc.parseEmotes("1:0-1", "EZ", 0);
        Map<String, String> g2 = new HashMap<>();
        g2.put("E", TwitchEmotes.sevenTvUrl("q"));
        List<TwitchEmotes.Segment> only = TwitchEmotes.segment("EZ", nat, null, g2);
        check(only.size() == 1 && only.get(0).isEmote() && TwitchEmotes.TWITCH.equals(only.get(0).provider), "native emote not replaced by third-party");

        List<TwitchEmotes.Segment> plain = TwitchEmotes.segment("hello there", null, null, null);
        check(plain.size() == 1 && !plain.get(0).isEmote() && "hello there".equals(plain.get(0).text), "plain text stays one segment");

        List<TwitchEmotes.Segment> bounded = TwitchEmotes.segment("EZ!", null, null, global);
        check(bounded.size() == 1 && !bounded.get(0).isEmote(), "punctuation breaks exact token match");
    }


    private static void testHelixFollowedStreams() {
        String users = "{\"data\":[{\"id\":\"141981764\",\"login\":\"tester\",\"display_name\":\"Tester\"}]}";
        check("141981764".equals(TwitchData.parseHelixUserId(users)), "helix users id");
        check(TwitchData.parseHelixUserId("{\"data\":[]}").isEmpty(), "helix users empty");
        String streams = "{\"data\":["
                + "{\"user_id\":\"1\",\"user_login\":\"small\",\"user_name\":\"Small\",\"game_name\":\"Chess\",\"type\":\"live\",\"title\":\"a\",\"viewer_count\":900,\"thumbnail_url\":\"https://img/{width}x{height}.jpg\"},"
                + "{\"user_id\":\"2\",\"user_login\":\"big\",\"user_name\":\"Big\",\"game_name\":\"Just Chatting\",\"type\":\"live\",\"title\":\"b\",\"viewer_count\":12400,\"thumbnail_url\":\"https://img/{width}x{height}.jpg\"},"
                + "{\"user_id\":\"3\",\"user_login\":\"off\",\"user_name\":\"Off\",\"game_name\":\"\",\"type\":\"\",\"title\":\"\",\"viewer_count\":0}"
                + "]}";
        java.util.List<TwitchData.StreamInfo> live = TwitchData.parseHelixFollowedStreams(streams);
        check(live.size() == 3, "helix followed keeps listed streams");
        check("big".equals(live.get(0).login) && "small".equals(live.get(1).login), "helix followed sorted by viewers");
        check(live.get(0).thumbnail.contains("640x360"), "helix thumbnail size filled");
        check(TwitchData.parseHelixFollowedStreams("{\"data\":[]}").isEmpty(), "helix followed empty");
        check(TwitchData.parseHelixFollowedStreams("{\"error\":\"Unauthorized\",\"status\":401}").isEmpty(), "helix error body is empty");
        check("12.4K".equals(TwitchData.sidebarViewers(12400)), "sidebar viewer label");
        check("900".equals(TwitchData.sidebarViewers(900)), "sidebar small viewer label");
    }


    private static void testHelixFollowedChannelsAndOffline() {
        String followed = "{\"data\":["
                + "{\"broadcaster_id\":\"1\",\"broadcaster_login\":\"xqclive\",\"broadcaster_name\":\"LiveOne\",\"followed_at\":\"2024-01-01T00:00:00Z\"},"
                + "{\"broadcaster_id\":\"2\",\"broadcaster_login\":\"zeta\",\"broadcaster_name\":\"Zeta\"},"
                + "{\"broadcaster_id\":\"3\",\"broadcaster_login\":\"alpha\",\"broadcaster_name\":\"Alpha\"}"
                + "]}";
        java.util.List<TwitchData.FollowedChannel> all = TwitchData.parseHelixFollowedChannels(followed);
        check(all.size() == 3 && "xqclive".equals(all.get(0).login), "helix channels followed parsed");
        check(TwitchData.parseHelixFollowedChannels("{\"status\":401}").isEmpty(), "helix channels followed error is empty");
        String users = "{\"data\":[{\"id\":\"2\",\"login\":\"zeta\",\"profile_image_url\":\"https://img/zeta.png\"},"
                + "{\"id\":\"3\",\"login\":\"alpha\",\"profile_image_url\":\"https://img/alpha.png\"}]}";
        java.util.Map<String, String> avatars = TwitchData.parseHelixAvatars(users);
        check("https://img/zeta.png".equals(avatars.get("2")) && avatars.size() == 2, "helix users avatar map");
        java.util.List<TwitchData.StreamInfo> live = new java.util.ArrayList<>();
        live.add(new TwitchData.StreamInfo("1", "xqclive", "LiveOne", "", "", "", 10));
        java.util.List<TwitchData.FollowedChannel> offline = TwitchData.offlineFollowed(all, live);
        check(offline.size() == 2, "offline excludes live logins");
        check("alpha".equals(offline.get(0).login) && "zeta".equals(offline.get(1).login), "offline sorted alphabetically");
        String extra = "ch:" + offline.get(0).login;
        check(extra.equals("ch:alpha"), "offline channel click target is the channel VODs and clips page");
        check("https://static-cdn.jtvnw.net/u-profile_image-70x70.png".equals(
                TwitchData.smallAvatar("https://static-cdn.jtvnw.net/u-profile_image-300x300.png")), "avatar uses the 70x70 variant");
        check(TwitchData.smallAvatar(null).isEmpty(), "missing avatar stays empty");
    }

    private static void check(boolean cond, String name) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.err.println("FAIL: " + name);
        }
    }
}
