package com.github.tvbox.osc.player;

import com.github.tvbox.osc.api.LiveSourceParser;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class PlaybackRouteTest {
    private static final String HTTP = "https://example.org/live.m3u8";
    private static final String UDP = "udp://239.1.1.2:1234";
    private static final String RTP = "rtp://239.1.1.3:1234";
    private static final String BASE = "http://192.168.1.1:4022";
    private final Set<String> attempted = new HashSet<>();
    private final List<String> sources = Arrays.asList(HTTP, UDP, RTP);

    private PlaybackRoute next(boolean nativeEnabled, String base) {
        PlaybackRoute r = PlaybackRoute.choose(sources, null, false, nativeEnabled, base,
                attempted, url -> false);
        if (r != null) assertTrue(attempted.add(r.url));
        return r;
    }

    @Test public void feedbackBreaksTiesOnlyWithinSameTransportAndHealth() {
        String relay = BASE + "/udp/239.1.1.2:1234";
        PlaybackRoute.Quality quality = url -> HTTP.equals(url) ? 200 : RTP.equals(url) ? 90 : relay.equals(url) ? 80 : 10;
        assertEquals(RTP, PlaybackRoute.choose(sources, null, false, true, BASE, attempted,
                url -> false, false, false, quality).url);
        assertEquals(UDP, PlaybackRoute.choose(sources, UDP, false, true, BASE, attempted,
                url -> false, false, false, quality).url);
        assertEquals(UDP, PlaybackRoute.choose(sources, null, false, true, BASE, attempted,
                RTP::equals, false, false, quality).url);
        assertEquals(relay, PlaybackRoute.choose(sources, null, false, true, BASE, attempted,
                url -> false, true, false, quality).url);
        assertEquals(UDP, PlaybackRoute.choose(sources, UDP, true, true, BASE, attempted,
                url -> true, true, true, quality).url);
        attempted.add(UDP);
        attempted.add(RTP);
        assertEquals(relay, PlaybackRoute.choose(sources, null, false, true, BASE, attempted,
                url -> false, false, false, quality).url);
    }

    @Test public void stableUrlWinsSmallDifferencesOnlyAtSamePriority() {
        String other = HTTP + "?other";
        List<String> urls = Arrays.asList(other, HTTP);
        PlaybackRoute.Quality near = url -> url.equals(HTTP) ? 70 : 77;
        assertEquals(HTTP, PlaybackRoute.choose(urls, null, false, true, "", attempted,
                url -> false, false, false, near, HTTP).url);
        assertEquals(other, PlaybackRoute.choose(urls, null, false, true, "", attempted,
                url -> false, false, false, url -> url.equals(HTTP) ? 70 : 78, HTTP).url);
        assertEquals(other, PlaybackRoute.choose(urls, null, false, true, "", attempted,
                HTTP::equals, false, false, near, HTTP).url);
        assertEquals(other, PlaybackRoute.choose(urls, other, true, true, "", attempted,
                url -> false, false, false, near, HTTP).url);
        assertEquals(UDP, PlaybackRoute.choose(sources, null, false, true, "", attempted,
                url -> false, false, false, near, HTTP).url);
    }

    @Test public void fullFailoverPreservesLogicalSourceAndTerminates() {
        assertEquals(UDP, next(true, BASE).url);
        assertEquals(RTP, next(true, BASE).url);
        PlaybackRoute relay = next(true, BASE);
        assertEquals(UDP, relay.source);
        assertEquals(BASE + "/udp/239.1.1.2:1234", relay.url);
        assertEquals(BASE + "/rtp/239.1.1.3:1234", next(true, BASE).url);
        assertEquals(HTTP, next(true, BASE).url);
        assertNull(next(true, BASE));
    }

    @Test public void sameGroupWithTwoProtocolNamesJoinsOnlyOnce() {
        List<String> urls = Arrays.asList(UDP, "rtp://239.1.1.2:1234", HTTP);
        attempted.add(UDP);
        assertEquals(BASE + "/udp/239.1.1.2:1234",
                PlaybackRoute.choose(urls, null, false, true, BASE, attempted, url -> false).url);
        assertEquals(HTTP, PlaybackRoute.choose(urls, null, false, true, "", attempted, url -> false).url);
        attempted.clear();
        attempted.add("rtp://239.1.1.2:1234");
        assertEquals(HTTP, PlaybackRoute.choose(urls, null, false, true, "", attempted, url -> false).url);
    }

    @Test public void configuredModesAndMissingProxy() {
        assertEquals("udpxy", next(false, BASE).label);
        assertEquals(HTTP, next(false, "").url);
        assertEquals(UDP, next(true, "").url);
        assertEquals(RTP, next(true, "").url);
        assertNull(next(true, ""));
    }

    @Test public void manualAndPinnedOverrideAutomaticOrder() {
        assertEquals(HTTP, PlaybackRoute.choose(sources, HTTP, true, true, BASE,
                attempted, url -> true).url);
        assertEquals(HTTP, PlaybackRoute.choose(sources, HTTP, false, true, BASE,
                attempted, url -> false).url);
    }

    @Test public void cooldownIsPerTransportAndDirectRelayIsNotRetried() {
        String relay = BASE + "/udp/239.1.1.2:1234";
        List<String> urls = Arrays.asList(UDP, HTTP, relay);
        assertEquals(relay, PlaybackRoute.choose(urls, null, false, true, BASE,
                attempted, UDP::equals).url);
        attempted.add(UDP);
        attempted.add(relay);
        assertEquals(HTTP, PlaybackRoute.choose(urls, null, false, true, BASE,
                attempted, url -> false).url);
    }

    @Test public void limitsKeepBothTypes() {
        assertEquals(Arrays.asList(UDP, HTTP), PlaybackRoute.limit(sources, 2));
        assertEquals(Arrays.asList(UDP), PlaybackRoute.limit(sources, 1));
        assertSame(sources, PlaybackRoute.limit(sources, 0));
    }

    @Test public void addressValidation() {
        assertEquals(UDP, MulticastEndpoint.parse("udp://@239.1.1.2:1234$线路").nativeUrl());
        assertEquals(UDP, MulticastEndpoint.parse("igmp://239.1.1.2:1234").nativeUrl());
        assertNull(MulticastEndpoint.parse("udp://192.168.1.2:1234"));
        assertNull(MulticastEndpoint.parse("udp://239.1.1.256:1234"));
        assertNull(MulticastEndpoint.parse("rtp://239.1.1.2:65536"));
        assertNull(MulticastEndpoint.parse("udp://239.1.1.2:0"));
        assertEquals(BASE, MulticastEndpoint.proxyBase(BASE + "/"));
        assertEquals("", MulticastEndpoint.proxyBase("http://user@local:4022"));
        assertEquals("", MulticastEndpoint.proxyBase("http://local:90000"));
        assertEquals("", MulticastEndpoint.proxyBase("file:///tmp"));
    }

    @Test public void explicitRelayBeforeHttpWithoutConfiguredProxy() {
        String relay = BASE + "/udp/239.1.1.2:1234";
        List<String> urls = Arrays.asList(HTTP, UDP, relay);
        attempted.add(UDP);
        PlaybackRoute next = PlaybackRoute.choose(urls, null, false, true, "", attempted, url -> false);
        assertEquals(relay, next.url);
        assertEquals("udpxy", next.label);
        assertEquals(Arrays.asList(UDP, relay, HTTP),
                PlaybackRoute.limit(Arrays.asList(HTTP, UDP, RTP, relay), 3));
    }

    @Test public void inlineTxtPreservesUrlFragmentAndFallback() {
        String line = "测试," + UDP + "#" + HTTP + "#keep";
        assertEquals(Arrays.asList(UDP, HTTP + "#keep"), new LiveSourceParser()
                .parseTxt(line).get(0).getChannels().get(0).getSourceUrls());
    }

    @Test public void subscriptionsAcceptUdpRtpAndIgmp() {
        LiveSourceParser parser = new LiveSourceParser();
        assertEquals(Arrays.asList(UDP, RTP),
                parser.parseTxt("央视,#genre#\n测试,udp://@239.1.1.2:1234\n测试," + RTP)
                        .get(0).getChannels().get(0).getSourceUrls());
        assertEquals(UDP, parser.parseM3U("#EXTM3U\n#EXTINF:-1,测试\nigmp://239.1.1.2:1234")
                .get(0).getChannels().get(0).getCurrentSourceUrl());
    }

    @Test public void resumeRevalidatesTransportWithoutRerankingProxy() {
        List<String> urls = Arrays.asList(UDP);
        PlaybackRoute nativeRoute = PlaybackRoute.choose(urls,null,false,true,BASE,attempted,u->false);
        attempted.add(nativeRoute.url);
        PlaybackRoute relay = PlaybackRoute.choose(urls,null,false,true,BASE,attempted,u->false);
        assertTrue(relay.canResume(true,BASE,false));
        assertTrue(relay.canResume(true,BASE,true));
        assertFalse(relay.canResume(true,BASE + "/changed",false));
        assertFalse(relay.canResume(true,"",false));
        assertFalse(nativeRoute.canResume(true,BASE,true));
        assertFalse(nativeRoute.canResume(false,BASE,false));
        assertTrue(nativeRoute.canResume(true,BASE,false));
    }
}
