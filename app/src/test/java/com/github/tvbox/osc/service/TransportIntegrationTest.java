package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.player.*;
import com.github.tvbox.osc.util.StreamQualityScorer;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class TransportIntegrationTest {
    private static final String UDP = "udp://239.1.1.1:1234", BASE = "http://192.168.1.1:4022";
    private static final String HTTP = "https://example.org/live", WIFI = "上海移动-WIFI";
    private static final long NOW = 864000000L;

    private SpeedTestResult result(String url, boolean available, String net) {
        SpeedTestResult r = new SpeedTestResult(url, "News");
        r.setAvailable(available);
        r.setTestTime(NOW);
        r.setSpeed(available ? 820 : 0);
        r.setQualityScore(available ? 90 : 0);
        r.setDetailed(true);
        SpeedRound.record(r, null, net);
        return r;
    }

    @Test public void nativeAndProxyAreIndependentAcrossNetworks() {
        SpeedRound round = new SpeedRound(true, BASE, 3, 24);
        List<String> urls = round.targets(UDP);
        assertEquals(Arrays.asList(UDP, BASE + "/udp/239.1.1.1:1234"), urls);
        String[] net = {WIFI};
        ProbeCache cache = new ProbeCache(10, () -> net[0]);
        cache.put(UDP, result(UDP, false, WIFI));
        String proxy = urls.get(1);
        cache.put(proxy, result(proxy, true, WIFI));
        SourceHealth health = new SourceHealth();
        PlaybackRoute chosen = PlaybackRoute.choose(Collections.singletonList(UDP), null, false,
                true, BASE, Collections.emptySet(), url -> health.cooling(url, NOW, cache.get(url), true));
        assertEquals(proxy, chosen.url);
        assertTrue(PlaybackRoute.retained(chosen, proxy, Collections.singletonList(UDP), null));
        assertEquals(UDP, PlaybackRoute.logical(chosen, proxy));
        net[0] = "hotspot";
        assertNull(cache.get(UDP));
        assertNull(cache.get(proxy));
        cache.put(UDP, result(UDP, true, net[0]));
        net[0] = WIFI;
        assertFalse(cache.get(UDP).isAvailable());
        assertTrue(cache.get(proxy).isAvailable());
    }

    @Test public void lateResultsNeverLeakIntoNewNetwork() {
        ProbeCache cache = new ProbeCache(4, () -> "mobile");
        cache.put(HTTP, result(HTTP, false, WIFI));
        assertNull(cache.get(HTTP));
        assertNotNull(cache.lookup(WIFI, HTTP));
    }

    @Test public void successfulProfileResolutionKeepsMeasurementsAndWindow() {
        ProbeCache cache = new ProbeCache(4, () -> WIFI);
        cache.put(HTTP, result(HTTP, true, "session:boot"));
        cache.promote("session:boot", WIFI);
        assertNull(cache.lookup("session:boot", HTTP));
        assertEquals(WIFI, cache.get(HTTP).getMetricNetwork());
        PlaybackWindow next = PlaybackWindow.rebind(5000, true);
        next.playing(5001);
        PlaybackWindow.Sample sample = next.checkpoint(65000);
        assertEquals(-1, sample.startupMs);
        assertEquals(60000, sample.playingMs);
        PlaybackHistory history = new PlaybackHistory();
        history.record(WIFI, HTTP, sample, NOW);
        assertTrue(history.rating(SpeedTestEngine.key(WIFI, HTTP), cache.get(HTTP), true, NOW).playback >= 0);
    }

    @Test public void reuseDoesNotExtendExpiryOrFailureBackoff() {
        SpeedRound round = new SpeedRound(true, BASE, 2, 24);
        SpeedTestResult failed = result(HTTP, false, WIFI);
        assertEquals(1, failed.getFailureStreak());
        SpeedTestResult copy = failed.forRound(NOW + 899999);
        assertTrue(round.reusable(copy, NOW + 899999, false));
        assertFalse(round.reusable(copy, NOW + 900000, false));
        assertFalse(round.reusable(copy, NOW + 10, true));
        SpeedTestResult second = result(HTTP, false, WIFI);
        SpeedRound.record(second, copy, WIFI);
        assertEquals(2, second.getFailureStreak());
        assertEquals(1800000, SpeedPlan.ttl(second,24));
        assertFalse(new SourceHealth().cooling(HTTP, NOW + 899999, copy, true));
        SpeedTestResult ok = result(HTTP, true, WIFI);
        SpeedRound.record(ok, second, WIFI);
        assertEquals(0, ok.getFailureStreak());
        assertFalse(round.reusable(ok.forRound(NOW + 80000000), NOW + 86400000, false));
    }

    @Test public void protocolCoverageAndDedupKeepHeaders() {
        SpeedRound round = new SpeedRound(true, BASE, 1, 24);
        for (String url : Arrays.asList("rtsp://host/live","rtmpt://host/live","rtmp://host/live",HTTP))
            assertEquals(Collections.singletonList(url), round.targets(url));
        assertTrue(round.schedule(HTTP + "|catchup=append"));
        assertFalse(round.schedule(HTTP));
        assertTrue(round.schedule(HTTP + "|User-Agent=TV"));
        assertEquals(BASE + "/udp/239.1.1.1:1234|User-Agent=TV",round.targets(UDP + "|User-Agent=TV").get(1));
        assertEquals(1, new SpeedRound(false, BASE, 1, 24).targets(UDP).size());
    }

    @Test public void speedOrderingAndBlackFilterRespectSettings() {
        List<String> urls = Arrays.asList(HTTP, "https://slow.example.org/live");
        PlaybackRoute.Quality scores = url -> HTTP.equals(url) ? 40 : 90;
        for (boolean quality : Arrays.asList(false,true)) {
            PlaybackRoute selected = PlaybackRoute.choose(urls, null, false, true, "", Collections.emptySet(),
                    u -> PlaybackRoute.blacklisted(false,false,true), false,false,
                    PlaybackRoute.priority(false,quality,new PlaybackAttempts(),scores),null, PlaybackRoute.Mode.FALLBACK);
            assertEquals(urls.get(quality ? 1 : 0), selected.url);
        }
        assertFalse(PlaybackRoute.blacklisted(true,true,true));
        assertTrue(PlaybackRoute.blacklisted(true,false,true));
    }

    @Test public void hlsVariabilityAffectsRealtimeScore() {
        SpeedTestResult r = result(HTTP, true, WIFI);
        r.setHls(true);
        r.setRealtime(2.5);
        r.setSegments(3,3);
        int smooth = StreamQualityScorer.score(r);
        r.setSegments(3,2);
        r.setVariation(0.9);
        assertTrue(StreamQualityScorer.score(r) < smooth);
    }

    @Test public void oneHourRefreshOverridesLegacyReuseAndPreservesProxyHeaders() {
        SpeedRound round = new SpeedRound(true, BASE, 1, 1);
        SpeedTestResult prior = result(HTTP, true, WIFI);
        assertTrue(round.reusable(prior, NOW + 3599999, false));
        assertFalse(round.reusable(prior, NOW + 3600000, false));
        String source = UDP + "|User-Agent=TV";
        PlaybackRoute proxy = PlaybackRoute.choose(Collections.singletonList(source), null, false,
                true, BASE, Collections.singleton(UDP), u -> false);
        assertEquals(round.targets(source).get(1), PlaybackRoute.probeAddress(source, proxy.url));
    }

    @Test public void nativeVerificationClearsOnlyItsOwnProbe() {
        ProbeCache cache = new ProbeCache(4, () -> WIFI);
        String relay = SpeedRound.targets(UDP,true,BASE).get(1);
        cache.put(UDP,result(UDP,false,WIFI));
        cache.put(relay,result(relay,false,WIFI));
        cache.remove(UDP);
        assertNull(cache.get(UDP));
        assertFalse(cache.get(relay).isAvailable());
    }


    @Test public void explicitRelayWithHeadersPrecedesOrdinaryHttp() {
        String relay = BASE + "/udp/239.1.1.1:1234|User-Agent=TV";
        List<String> lines = Arrays.asList(HTTP, relay, UDP + "|User-Agent=TV");
        PlaybackRoute route = PlaybackRoute.choose(lines, null, false, true, "",
                Collections.singleton(UDP), u -> false);
        assertEquals(relay, route.url);
        assertEquals(Arrays.asList(lines.get(2), relay), PlaybackRoute.limit(lines, 2));
    }

    @Test public void ssmProxyRetainsDistinctRequestHeaders() {
        SpeedRound round = new SpeedRound(false, BASE, 1, 24);
        String ssm = "rtp://10.0.0.1@239.1.1.1:1234";
        for (String suffix : Arrays.asList("|Referer=one", "|Referer=two")) {
            String url = round.targets(ssm + suffix).get(0);
            assertEquals(BASE + "/rtp/239.1.1.1:1234" + suffix, url);
            assertTrue(round.schedule(url));
        }
    }

    @Test public void circuitSkipsDoNotExtendBackoff() {
        SpeedTestResult prev = null;
        for (int i = 0; i < 8; i++) {
            SpeedTestResult skip = result(UDP, false, WIFI);
            skip.setFailureType(SpeedTestEngine.UNTESTABLE);
            SpeedRound.record(skip, prev, WIFI);
            prev = skip;
        }
        SpeedTestResult failed = result(UDP, false, WIFI);
        SpeedRound.record(failed, prev, WIFI);
        assertEquals(900000L, SpeedPlan.ttl(failed, 24));
    }


    @Test public void cachedSuccessCannotMaskOfflineLiveProbes() throws Exception {
        SpeedTestResult cached = result(HTTP, true, WIFI).forRound(NOW + 1);
        SpeedTestResult timeout = result(HTTP + "2", false, WIFI);
        timeout.setFailureType("TIMEOUT");
        List<SpeedTestResult> all = Arrays.asList(cached, timeout);
        List<SpeedTestResult> fresh = Collections.singletonList(timeout);
        assertTrue(SpeedTestEngine.fullNetworkAbort(all, fresh, () -> false));
        assertFalse(SpeedTestEngine.fullNetworkAbort(all, fresh, () -> true));
        assertFalse(SpeedTestEngine.fullNetworkAbort(all, Collections.emptyList(),
                () -> { throw new AssertionError("cache-only round"); }));
        timeout.setFailureType("HTTP_ERROR");
        assertFalse(SpeedTestEngine.fullNetworkAbort(all, fresh, () -> false));
    }


    @Test public void rollbackSurvivesProfilePromotionAndPreservesNewerWrites() {
        ProbeCache cache = new ProbeCache(8, () -> WIFI);
        ProbeCache.Undo undo = new ProbeCache.Undo();
        SpeedTestResult prior = result(HTTP, true, WIFI);
        cache.put(HTTP, prior);
        cache.putTracked(HTTP, result(HTTP, false, "session:boot"), undo);
        cache.putTracked(UDP, result(UDP, false, "session:boot"), undo);
        cache.putTracked(BASE, result(BASE, false, "session:boot"), undo);
        cache.promote("session:boot", WIFI, undo);
        assertFalse(cache.get(HTTP).isAvailable());
        SpeedTestResult newer = result(UDP, true, WIFI);
        cache.put(UDP, newer);
        cache.rollback(undo);
        assertSame(prior, cache.get(HTTP));
        assertSame(newer, cache.get(UDP));
        assertNull(cache.get(BASE));
        assertNull(cache.lookup("session:boot", HTTP));
    }

}
