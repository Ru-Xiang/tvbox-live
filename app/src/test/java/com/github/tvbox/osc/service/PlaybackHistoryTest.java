package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.SpeedTestResult;
import com.github.tvbox.osc.cache.LiveChannelDatabase.LiveChannelDao;
import com.github.tvbox.osc.cache.LiveChannelDatabase.PlaybackStat;
import com.github.tvbox.osc.player.PlaybackRoute;
import com.github.tvbox.osc.player.PlaybackAttempts;
import com.github.tvbox.osc.player.PlaybackFailure;
import com.github.tvbox.osc.player.PlaybackWindow;
import java.lang.reflect.Proxy;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class PlaybackHistoryTest {
    private static final String A = "https://a.test/live", B = "https://b.test/live", NET = "wifi";
    private static final long NOW = 10_000_000_000L;
    private final PlaybackHistory history = new PlaybackHistory();
    private final Map<String, PlaybackStat> rows = new HashMap<>();

    private static PlaybackWindow.Sample sample(boolean smooth) {
        PlaybackWindow w = new PlaybackWindow(0);
        if (smooth) w.playing(500);
        return w.finish(45_000, smooth ? PlaybackWindow.End.NORMAL : PlaybackWindow.End.TIMEOUT);
    }

    private static SpeedTestResult test(String url, int score) {
        SpeedTestResult r = new SpeedTestResult(url, "频道");
        r.setTestTime(NOW);
        r.setQualityScore(score);
        r.setAvailable(true);
        r.setDetailed(true);
        return r;
    }

    private PlaybackHistory.Rating rating(String url, long now) {
        return history.rating(SpeedTestEngine.key(NET, url), test(url, A.equals(url) ? 95 : 65), true, now);
    }

    private String select() {
        return PlaybackRoute.choose(Arrays.asList(A, B), null, false, true, "", Collections.emptySet(),
                url -> false, false, false, url -> rating(url, NOW).priority()).url;
    }

    @Test public void slowerStableSourceWinsAndFailedLineCanRecover() {
        assertEquals(A, select());
        history.record(NET, A, sample(false), NOW);
        history.record(NET, B, sample(true), NOW);
        assertEquals(B, select());
        for (int i = 0; i < 10; i++) history.record(NET, A, sample(true), NOW);
        assertEquals(A, select());
    }

    @Test public void feedbackDecaysAndRespectsNetworkTransportAndOptOut() {
        history.record(NET, A, sample(false), NOW);
        int failed = rating(A, NOW).score;
        assertTrue(failed < 50);
        assertTrue(rating(A, NOW + PlaybackHistory.HALF_LIFE).score > failed);
        assertEquals(50, rating(A, NOW + PlaybackHistory.EXPIRY).score);
        assertEquals(50, rating(A, NOW - 1).score);
        SpeedTestResult r = test(A, 95);
        assertEquals(86, history.rating(SpeedTestEngine.key(NET, A), r, false, NOW).score);
        assertEquals(86, history.rating(SpeedTestEngine.key("vpn", A), r, true, NOW).score);
        assertEquals(-1, rating(B, NOW).playback);
        assertEquals(95, r.getQualityScore());
    }

    @Test public void failedWeakSourceDoesNotBounceBackOneMillisecondLater() {
        history.record(NET, B, sample(false), NOW);
        assertTrue(rating(B, NOW).priority() < 50);
        assertEquals(rating(B, NOW).priority(), rating(B, NOW + 1).priority());
        assertEquals(50, rating(B, NOW + PlaybackHistory.EXPIRY).priority());
    }

    @Test public void unseenSourcesCanBePromotedAndFailuresDoNotBeatUnknown() {
        history.record(NET, A, sample(false), NOW);
        String a = SpeedTestEngine.key(NET, A), b = SpeedTestEngine.key(NET, B);
        assertTrue(history.rating(a, null, true, NOW).priority() < history.rating(b, null, true, NOW).priority());
        history.record(NET, B, sample(true), NOW);
        assertTrue(history.rating(b, null, true, NOW).priority() > 50);
    }

    @Test public void priorityIsContinuousAtHalfLifeAndRetainedUntilExpiry() {
        history.record(NET, A, sample(false), NOW);
        String key = SpeedTestEngine.key(NET, A);
        SpeedTestResult r = test(A, 50);
        long half = NOW + PlaybackHistory.HALF_LIFE;
        int before = history.rating(key, r, true, half).priority();
        int after = history.rating(key, r, true, half + 1).priority();
        assertTrue(Math.abs(after - before) <= 1);
        assertTrue(rating(A, NOW + PlaybackHistory.EXPIRY - 1).playback >= 0);
        assertEquals(-1, rating(A, NOW + PlaybackHistory.EXPIRY).playback);
    }

    private PlaybackHistory.Rating nearCheckpoint(int delta, int prior) {
        PlaybackHistory h = new PlaybackHistory();
        for (int i = 0; i < prior; i++) h.record(NET, A, sample(true), NOW);
        PlaybackWindow w = new PlaybackWindow(0);
        w.playing(500);
        if (delta > 0) h.record(NET, A, w.checkpoint(60000), NOW + 60000);
        long end = 60000 + delta;
        h.record(NET, A, w.finish(end, PlaybackWindow.End.FAILURE), NOW + end);
        return h.rating(SpeedTestEngine.key(NET, A), test(A, 80), true, NOW + end);
    }

    @Test public void disconnectBeforeAndAfterCheckpointPreservesWatchTime() {
        PlaybackHistory.Rating before = nearCheckpoint(-1, 0), after = nearCheckpoint(1, 0);
        assertTrue(before.playback > 0);
        assertTrue(Math.abs(before.playback - after.playback) <= 1);
        assertTrue(Math.abs(before.score - after.score) <= 1);
        assertTrue(before.score < 80);
    }

    @Test public void checkpointAndExpiryRemainSmoothWithSaturatedHistory() {
        PlaybackHistory.Rating before = nearCheckpoint(-1, 15), after = nearCheckpoint(1, 15);
        assertTrue(Math.abs(before.playback - after.playback) <= 1);
        assertTrue(Math.abs(before.score - after.score) <= 1);
        String key = SpeedTestEngine.key(NET, A);
        for (int i = 0; i < 15; i++) history.record(NET, A, sample(true), NOW);
        assertEquals(90, history.rating(key, null, true, NOW).score);
        assertEquals(50, history.rating(key, null, true, NOW + PlaybackHistory.EXPIRY - 1).score);
    }

    @Test public void aliasStatsPersistAndProxyKeepsItsOwnHistory() {
        String udp = "udp://239.1.2.3:5000", rtp = "rtp://239.1.2.3:5000";
        LiveChannelDao dao = dao();
        history.persist(dao, history.record(NET, rtp, sample(false), NOW));
        history.persist(dao, history.record(NET, udp, sample(false), NOW + 1));
        assertEquals(1, rows.size());
        String relay = "http://router/udp/239.1.2.3:5000";
        history.persist(dao, history.record(NET, relay, sample(true), NOW + 1));
        assertEquals(2, rows.size());
        assertEquals(100, history.rating(SpeedTestEngine.key(NET, relay), null, true, NOW + 1).playback);
        assertEquals(0, history.rating(SpeedTestEngine.key(NET, udp), null, true, NOW + 1).playback);
    }

    @Test public void staleProbeLosesInfluenceAndRecentFailureCanDefeatQuickProbe() {
        assertTrue(rating(A, NOW + 86400000L).score < rating(A, NOW).score);
        history.record(NET, A, sample(false), NOW);
        SpeedTestResult quick = test(B, 82);
        quick.setDetailed(false);
        long later = NOW + 600001;
        assertTrue(rating(A, later).priority() < history.rating("b", quick, true, later).priority());
    }

    @Test public void stableChoiceIsScopedAndResettable() {
        history.remember(NET, "news", A);
        assertNull(history.lastStable("vpn", "news"));
        assertNull(history.lastStable(NET, "sports"));
        assertEquals(A, history.lastStable(NET, "news"));
        history.clearNetwork(dao(), NET);
        assertNull(history.lastStable(NET, "news"));
    }

    @Test public void failurePenaltyHalvesAfterThirtyMinutesAndSurvivesReload() {
        LiveChannelDao dao = dao();
        PlaybackStat stat = history.record(NET, A, sample(false), NOW);
        history.persist(dao, stat);
        PlaybackHistory restored = new PlaybackHistory();
        restored.load(dao, NOW);
        String key = SpeedTestEngine.key(NET, A);
        assertEquals(rating(A, NOW).score, restored.rating(key, test(A,95), true, NOW).score);
        long later = NOW + 30 * 60_000L;
        assertEquals(11, restored.rating(key, test(A,95), true, later).score - rating(A, NOW).score, 1);
    }

    private PlaybackHistory.Rating stallAt(long start) {
        PlaybackHistory h = new PlaybackHistory();
        PlaybackWindow w = new PlaybackWindow(0);
        w.playing(500);
        if (start > 60000) h.record(NET, A, w.checkpoint(60000), NOW + 60000);
        w.buffering(start);
        if (start < 60000) assertNull(w.checkpoint(60000));
        w.playing(start + 7000);
        h.record(NET, A, w.finish(69000, PlaybackWindow.End.NORMAL), NOW + 69000);
        return h.rating(SpeedTestEngine.key(NET, A), test(A, 70), true, NOW + 69000);
    }

    @Test public void stallCrossingCheckpointHasSameCost() {
        PlaybackHistory.Rating left = stallAt(59999), right = stallAt(60001);
        assertTrue(Math.abs(left.playback - right.playback) <= 1);
        assertTrue(Math.abs(left.score - right.score) <= 1);
    }

    @Test public void staleHealthyEvidenceCannotGainPoints() {
        PlaybackWindow w = new PlaybackWindow(0);
        w.playing(500);
        history.record(NET, A, w.finish(60500, PlaybackWindow.End.NORMAL), NOW);
        int previous = 100;
        for (long age = 0; age <= PlaybackHistory.EXPIRY; age += 3600000L) {
            int score = history.rating(SpeedTestEngine.key(NET,A), test(A,50), true, NOW + age).score;
            assertTrue(score <= previous);
            previous = score;
        }
        assertEquals(50, previous);
    }

    @Test public void automaticRetriesHaveOneCappedFailureCost() {
        PlaybackAttempts round = new PlaybackAttempts();
        for (int i = 0; i < 5; i++) history.record(NET, A, sample(true), NOW);
        PlaybackStat row = null;
        long[] delays = {0, 2000, 6000, 14000};
        int first = 0;
        for (int i = 0; i < delays.length; i++) {
            long t = NOW + delays[i];
            double impact = round.failed(A, PlaybackFailure.NETWORK, 95, true, delays[i]);
            row = history.record(NET, A, sample(false).withImpact(impact), t);
            if (i == 0) first = rating(A, t).score;
        }
        assertTrue(row.penalty <= 26.4 && row.penalty > 25);
        assertTrue(row.failureMass <= 0.60);
        assertTrue(first - rating(A, NOW + 14000).score < 10);
        assertEquals(0, round.failed(A, PlaybackFailure.NETWORK, 95, true, 15000), 0);
        round.recovered();
        assertEquals(1, round.failed(A, PlaybackFailure.NETWORK, 95, true, 16000), 0);
    }

    @Test public void migratingLegacyScoreDoesNotInventPlayTime() {
        PlaybackStat old = new PlaybackStat();
        old.network = NET;
        old.url = A;
        old.quality = 70;
        old.weight = old.legacyMass = 2;
        old.legacyPoints = 140;
        old.updatedAt = NOW;
        rows.put(SpeedTestEngine.key(NET, A), old);
        history.load(dao(), NOW);
        assertEquals(70, rating(A, NOW).playback);
        PlaybackStat updated = history.record(NET, A, sample(true), NOW);
        assertEquals(44500, updated.playedMs, 0);
        assertEquals(1, updated.startupCount, 0);
        assertEquals(0, updated.stallCount, 0);
        assertTrue(updated.quality > 70 && updated.quality < 100);
    }

    @Test public void sameDurationStallsAreInvariantAcrossMultipleCheckpointsAndReload() {
        PlaybackWindow w = new PlaybackWindow(0);
        w.playing(500);
        w.buffering(55000);
        w.playing(58000);
        PlaybackStat first = history.record(NET, A, w.checkpoint(60000), NOW + 60000);
        LiveChannelDao dao = dao();
        history.persist(dao, first);
        PlaybackHistory restored = new PlaybackHistory();
        restored.load(dao, NOW + 61000);
        w.buffering(80000);
        w.playing(81000);
        PlaybackStat second = restored.record(NET, A, w.checkpoint(120000), NOW + 120000);
        assertEquals(2, second.stallCount, 0.001);
        assertEquals(4000, second.stalledMs, 2);
        assertEquals(115500, second.playedMs, 20);
        double full = PlaybackWindow.watchQuality(115500,4000,2,500,1);
        assertEquals(full, second.quality, 0.01);
    }

    @SuppressWarnings("unchecked")
    private LiveChannelDao dao() {
        return (LiveChannelDao) Proxy.newProxyInstance(LiveChannelDao.class.getClassLoader(),
                new Class<?>[]{LiveChannelDao.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "savePlayback":
                            PlaybackStat row = (PlaybackStat) args[0];
                            rows.put(SpeedTestEngine.key(row.network, row.url), row);
                            break;
                        case "readPlayback": return new ArrayList<>(rows.values());
                        case "removePlayback":
                            for (PlaybackStat r : (List<PlaybackStat>) args[0])
                                rows.remove(SpeedTestEngine.key(r.network, r.url));
                            break;
                        default: throw new AssertionError(method.getName());
                    }
                    return null;
                });
    }

    @Test public void reloadClearAndQueuedWritesStayIsolated() {
        LiveChannelDao dao = dao();
        history.persist(dao, history.record("vpn", A, sample(true), NOW));
        history.persist(dao, history.record("session:unknown", B, sample(true), NOW));
        PlaybackStat old = history.record(NET, A, sample(false), NOW);
        history.persist(dao, old);
        assertEquals(2, rows.size());
        PlaybackHistory restored = new PlaybackHistory();
        restored.load(dao, NOW);
        assertEquals(0, restored.rating(SpeedTestEngine.key(NET, A), null, true, NOW).playback);
        restored.clearNetwork(dao, NET);
        restored.persist(dao, old);
        assertEquals(1, rows.size());
        assertEquals(100, restored.rating(SpeedTestEngine.key("vpn", A), null, true, NOW).playback);
        new PlaybackHistory().load(dao, NOW + PlaybackHistory.EXPIRY);
        assertTrue(rows.isEmpty());
    }
}
