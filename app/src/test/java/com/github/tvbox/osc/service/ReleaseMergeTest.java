package com.github.tvbox.osc.service;

import com.github.tvbox.osc.api.LiveSourceParser;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.player.PlaybackAttempts;
import com.github.tvbox.osc.player.PlaybackFailure;
import com.github.tvbox.osc.player.PlaybackRoute;
import com.github.tvbox.osc.util.StreamQualityScorer;
import com.github.tvbox.osc.util.StreamUrl;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;
import static org.junit.Assert.*;

public class ReleaseMergeTest {
    private static final String GROUP = "udp://239.12.0.1:1234";
    private static final String BASE = "http://192.168.1.1:4022";
    private static final String HTTP = "https://example.org/live";
    private static final long DAY = 86400000L;

    @Test public void sourceMetadataSurvivesNativeRelayHttpFailover() {
        String raw = GROUP + "|User-Agent=TVBox&catchup=append";
        LiveChannel c = new LiveChannel("News", "Local");
        c.addSourceUrl(HTTP);
        c.addSourceUrl(raw);
        PlaybackAttempts tried = new PlaybackAttempts();
        for (String expected : Arrays.asList(GROUP, BASE + "/udp/239.12.0.1:1234", HTTP)) {
            PlaybackRoute route = PlaybackRoute.choose(c.getSourceUrls(), null, false, true, BASE,
                    tried.excluded(null, 100), u -> false);
            assertNotNull(route);
            assertEquals(expected, route.url);
            LiveChannel refreshed = c.displayCopy();
            assertTrue(refreshed.syncSourceIndexTo(route.source));
            if (!HTTP.equals(expected)) {
                assertEquals(raw, refreshed.getCurrentSourceUrl());
                assertEquals("TVBox", StreamUrl.userAgent(route.source));
                assertEquals("append", StreamUrl.meta(route.source, "catchup"));
            }
            tried.tried(route.url, 100);
        }
    }

    @Test public void manualRtmptAndMixedCaseHttpAreStillPlayable() {
        for (String url : Arrays.asList("rtmpt://example.org/live", "HTTP://example.org/live")) {
            assertEquals(url, PlaybackRoute.choose(Collections.singletonList(url), url, true,
                    false, "", Collections.emptySet(), u -> false).url);
        }
    }

    @Test public void finiteClipIsNotAnAutomaticRetryCandidate() {
        PlaybackAttempts tried = new PlaybackAttempts();
        tried.recovered();
        tried.failed(HTTP, PlaybackFailure.ended(true), 90, true, 100);
        assertEquals(Integer.MIN_VALUE, tried.retryPriority(HTTP));
        assertFalse(PlaybackFailure.ended(false).permanent());
    }

    @Test public void revalidationDoesNotRejuvenateOldThroughput() {
        SpeedTestResult probe = new SpeedTestResult(HTTP, "News");
        probe.setAvailable(true);
        probe.setQualityScore(95);
        probe.setDetailed(true);
        probe.setTestTime(4 * DAY);
        probe.setMeasuredTime(DAY);
        PlaybackHistory history = new PlaybackHistory();
        assertTrue(history.rating("key", probe, true, 4 * DAY).score < 60);
        probe.setAvailable(false);
        probe.setFailureType(SpeedTestEngine.UNTESTABLE);
        assertEquals(50, history.rating("key", probe, true, 4 * DAY).score);
    }

    @Test public void hlsRealtimeHeadroomStillAffectsRating() {
        SpeedTestResult probe = new SpeedTestResult(HTTP, "News");
        probe.setAvailable(true);
        probe.setSpeed(800);
        probe.setHls(true);
        probe.setRealtime(0.5);
        int low = StreamQualityScorer.score(probe);
        probe.setRealtime(2.5);
        assertTrue(StreamQualityScorer.score(probe) > low);
    }

    @Test public void discoveryCopyPreservesProgramAndUserSettings() {
        LiveChannel c = new LiveSourceParser().parseTxt("News," + HTTP).get(0).getChannels().get(0);
        c.setEpgId("news-hd");
        c.setFavorite(true);
        c.setLogoUrl("https://example.org/logo.png");
        LiveChannel copy = c.displayCopy();
        copy.addSourceUrl(GROUP);
        assertEquals(c.getEpgId(), copy.getEpgId());
        assertTrue(copy.isFavorite());
        assertEquals(c.getLogoUrl(), copy.getLogoUrl());
        assertEquals(1, c.getSourceCount());
        assertEquals(2, copy.getSourceCount());
    }
}
