package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.LiveChannel;
import com.github.tvbox.osc.discovery.Candidate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

public class SpeedCoverageIntegrationTest {
    private static LiveChannel channel(int id, int count) {
        LiveChannel row = new LiveChannel("News" + id, "G");
        for (int i = 0; i < count; i++) row.addSourceUrl("http://tv.example/" + id + "/" + i);
        return row;
    }

    private static SpeedRound.Stats plan(List<LiveChannel> rows, int budget) {
        Set<String> seen = new HashSet<>();
        SpeedRound.Stats stats = new SpeedRound(true, "", 1, 12).plan(rows, budget,
                (row, source, url, index) -> {
                    assertEquals(source, row.getSourceUrls().get(index));
                    assertTrue(seen.add(url));
                });
        assertEquals(stats.queued, seen.size());
        return stats;
    }

    @Test public void repeatedOfflineSnapshotsDoNotShrinkTo177SelectedLines() {
        ChannelGroup group = new ChannelGroup("G");
        for (int i = 0; i < 35; i++) group.addChannelRef(channel(i, 80));
        group.addChannelRef(channel(35, 2));
        for (int n = 0; n < 3; n++) {
            List<LiveChannel> copy = Candidate.speedSnapshot(Collections.singletonList(group),
                    Collections.emptyList(), Collections.emptyMap(), 1000);
            assertEquals(2802, plan(copy, 0).queued);
            for (LiveChannel row : copy) {
                row.trimDisplay(5, null);
            }
            assertEquals(177, plan(copy, 0).queued);
        }
    }

    @Test public void sparseChannelsReturnUnusedQuotaToBusyChannels() {
        List<LiveChannel> rows = Arrays.asList(channel(0, 100), channel(1, 1), channel(2, 2));
        assertEquals(80, plan(rows, 80).queued);
        assertEquals(103, plan(rows, 0).queued);
        assertEquals(3, plan(rows, 1).queued);
    }

    @Test public void fullRoundGoesBeyondBothOldBudgetAndCacheSize() {
        List<LiveChannel> rows = new ArrayList<>();
        for (int i = 0; i < 50; i++) rows.add(channel(i, 100));
        assertEquals(5000, plan(rows, 0).queued);
        assertEquals(2000, plan(rows, 2000).queued);
    }

    @Test public void multicastPairStaysTogetherAtQuotaBoundary() {
        LiveChannel row = channel(1,0);
        row.addSourceUrl("udp://239.1.1.1:1234");
        row.addSourceUrl("http://tv.example/spare");
        SpeedRound round = new SpeedRound(true, "http://relay:4022", 1, 12);
        List<String> tasks = new ArrayList<>();
        SpeedRound.Stats stats = round.plan(Collections.singletonList(row), 1,
                (owner, source, url, index) -> tasks.add(url));
        assertEquals(3, stats.candidates);
        assertEquals(Arrays.asList("udp://239.1.1.1:1234", "http://relay:4022/udp/239.1.1.1:1234"), tasks);
    }

    @Test public void sharedAddressesAreVerifiedOnceButDistinctHeadersSurvive() {
        LiveChannel first = channel(0, 1), second = channel(1, 1);
        second.addSourceUrl(first.getCurrentSourceUrl());
        SpeedRound.Stats stats = plan(Arrays.asList(first,second), 0);
        assertEquals(1, stats.duplicates);
        assertEquals(2, stats.queued);
        LiveChannel third = channel(2,0);
        third.addSourceUrl(first.getCurrentSourceUrl() + "|User-Agent=Box");
        assertEquals(3, plan(Arrays.asList(first,second,third), 0).queued);
    }

    @Test public void twoFailuresSkipRemaining175WithoutNewConnections() throws Exception {
        SiteGate gate = new SiteGate();
        ExecutorService pool = Executors.newFixedThreadPool(12);
        AtomicInteger connections = new AtomicInteger();
        List<Future<?>> results = new ArrayList<>();
        try {
            for (String url : channel(1,177).getSourceUrls()) {
                results.add(pool.submit(() -> {
                    SiteGate.Site site = gate.site(SpeedTestEngine.hostKeyOf(url));
                    if (site.enter()) {
                        connections.incrementAndGet();
                        site.leave(false, true);
                    }
                    return null;
                }));
            }
            for (Future<?> f : results) f.get(5, TimeUnit.SECONDS);
            assertEquals(2, connections.get());
            assertFalse(new SiteGate().site("http://tv.example:80").blocked());
        } finally { pool.shutdownNow(); }
    }

    @Test public void reachableHttpAndRedirectResetFailuresAndPortsStayIsolated() throws Exception {
        SiteGate gate = new SiteGate();
        SiteGate.Site site = gate.site(SpeedTestEngine.hostKeyOf("http://TV.Example/path|User-Agent=tv"));
        assertSame(site, gate.site(SpeedTestEngine.hostKeyOf("http://tv.example:80/other")));
        for (boolean connected : new boolean[]{false,true,false}) {
            assertTrue(site.enter());
            site.leave(connected, true);
        }
        assertFalse(site.blocked());
        assertTrue(site.enter());
        site.leave(false,true);
        assertTrue(site.blocked());
        assertFalse(gate.site(SpeedTestEngine.hostKeyOf("https://tv.example:80/a")).blocked());
        assertFalse(gate.site(SpeedTestEngine.hostKeyOf("http://tv.example:88/a")).blocked());
        assertNull(SpeedTestEngine.hostKeyOf("udp://239.1.1.1:1234"));
    }

    @Test public void cacheKeepsEarlyMeasurementsUntilFullRoundIsApplied() {
        ProbeCache cache = new ProbeCache(4000, () -> "wifi");
        cache.beginFullRound(5000);
        for (int i = 0; i < 5000; i++) {
            String url = "https://tv.example/" + i;
            com.github.tvbox.osc.bean.SpeedTestResult row =
                    new com.github.tvbox.osc.bean.SpeedTestResult(url, "News");
            row.setMetricNetwork("wifi");
            cache.put(url, row);
        }
        assertEquals(5000, cache.size());
        assertNotNull(cache.get("https://tv.example/0"));
        cache.beginFullRound(2);
        assertEquals(4000, cache.size());
        assertNotNull(cache.get("https://tv.example/0"));
    }

    @Test public void queuedMeasurementsSeeLateTripAndOtherSitesRemainAvailable() throws Exception {
        SiteGate hosts = new SiteGate();
        String key = SpeedTestEngine.hostKeyOf("http://a.example/1");
        SiteGate.Site queued = hosts.site(key);
        assertFalse(queued.blocked());
        for (int i = 0; i < 2; i++) {
            SiteGate.Site request = hosts.site(SpeedTestEngine.hostKeyOf("http://a.example/" + i));
            assertTrue(request.enter());
            request.leave(false, true);
        }
        assertTrue(queued.blocked());
        assertFalse(queued.enter());
        assertFalse(hosts.site(SpeedTestEngine.hostKeyOf("http://b.example/1")).blocked());
    }


    @Test public void displayTrimKeepsPinnedAndPlayingAndRespectsSpeedIndexes() {
        LiveChannel raw = channel(1,10);
        LiveChannel display = raw.displayCopy();
        String playing = raw.getSourceUrls().get(7), pinned = raw.getSourceUrls().get(9);
        display.setSourceIndex(7);
        display.getSpeeds().set(7, 123d);
        LiveChannel.setPlayingHint(display, playing);
        try {
            assertTrue(display.trimDisplay(3,pinned));
            assertTrue(display.getSourceUrls().contains(pinned));
            assertEquals(playing,display.getCurrentSourceUrl());
            assertEquals(123d,display.getSpeeds().get(display.getSourceIndex()),0d);
            assertEquals(10,raw.getSourceCount());
        } finally { LiveChannel.setPlayingHint(null,null); }
    }

    @Test public void reportSeparatesTasksFromCacheAndSkippedSites() {
        SpeedReport report = new SpeedReport("刷新失败，回退原库");
        report.add(channel(0,177));
        SpeedRound.Stats stats = plan(report,0);
        report.verified.set(2);
        report.skipped.set(175);
        String text = report.summary(SpeedReport.FULL,stats);
        assertTrue(text.contains("入队 177"));
        assertTrue(text.contains("发起验证 2"));
        assertTrue(text.contains("同站跳过 175"));
        assertTrue(text.contains("刷新失败"));
    }


    private SpeedRound.Stats survey(List<LiveChannel> rows, SiteSurvey.Connector connector,
                                    List<String> queued) {
        SpeedRound round = new SpeedRound(true, "http://relay:4022", 1, 12);
        AtomicInteger progress = new AtomicInteger();
        assertTrue(round.survey.run(rows, round, Executors.newFixedThreadPool(3), 3, connector,
                () -> false, (done, total) -> progress.set(done)));
        assertEquals(round.survey.size(), progress.get());
        return round.plan(rows, 0, (channel, source, url, index) -> {
            assertEquals(source, channel.getSourceUrls().get(index));
            queued.add(url);
        });
    }

    @Test public void fullSnapshotFiltersSharedDeadSiteBeforeApplyingChannelLimit() {
        ChannelGroup group = new ChannelGroup("G");
        LiveChannel row = channel(1, 220);
        for (int i = 0; i < 204; i++) row.addSourceUrl("http://good.example/" + i);
        row.addSourceUrl("http://fast.example/last");
        group.addChannelRef(row);
        LiveChannel second = channel(2, 1);
        second.addSourceUrl("http://GOOD.example:80/other");
        group.addChannelRef(second);
        List<LiveChannel> copy = Candidate.speedSnapshot(Collections.singletonList(group),
                Collections.emptyList(), Collections.emptyMap(), 1000);
        AtomicInteger calls = new AtomicInteger();
        List<String> queued = new ArrayList<>();
        SpeedRound.Stats stats = survey(copy, (site, timeout) -> {
            calls.incrementAndGet();
            if (site.contains("tv.example")) return SiteSurvey.FAILED;
            return site.contains("fast") ? 9 : 110;
        }, queued);
        assertEquals(4, calls.get());
        assertEquals(3, stats.sites);
        assertEquals(1, stats.blocked);
        assertEquals(221, stats.filtered);
        assertEquals(5, stats.capped);
        assertEquals(201, queued.size());
        assertEquals("http://fast.example/last", queued.get(0));
        assertTrue(queued.contains("http://good.example/198"));
        assertFalse(queued.contains("http://good.example/199"));
        assertEquals(425, row.getSourceCount());
        assertEquals(425, copy.get(0).getSourceCount());
    }

    @Test public void retryRanksBelowFirstSuccessAndUnknownRemainsEligible() {
        LiveChannel row = channel(1, 0);
        row.addSourceUrl("http://unknown.example/1");
        row.addSourceUrl("http://retry.example/1");
        row.addSourceUrl("http://retry.example:8888/2");
        AtomicInteger attempts = new AtomicInteger();
        List<String> queued = new ArrayList<>();
        SpeedRound.Stats stats = survey(Collections.singletonList(row), (site, timeout) -> {
            if (site.contains("unknown")) return SiteSurvey.UNKNOWN;
            if (site.endsWith(":8888")) return 100;
            return attempts.incrementAndGet() == 1 ? SiteSurvey.FAILED : 1;
        }, queued);
        assertEquals(2, attempts.get());
        assertEquals(1, stats.uncertain);
        assertEquals(0, stats.filtered);
        assertEquals(Arrays.asList("http://retry.example:8888/2", "http://retry.example/1",
                "http://unknown.example/1"), queued);
    }

    @Test public void failedRelayCannotExcludeNativeGroup() {
        LiveChannel row = channel(1,0);
        row.addSourceUrl("udp://239.1.1.1:1234");
        List<String> queued = new ArrayList<>();
        SpeedRound.Stats stats = survey(Collections.singletonList(row),
                (site, timeout) -> SiteSurvey.FAILED, queued);
        assertEquals(1,stats.blocked);
        assertEquals(0,stats.filtered);
        assertEquals(Collections.singletonList("udp://239.1.1.1:1234"), queued);
    }

    @Test public void allDeadDoesNotQueueOrPersistExclusions() {
        List<LiveChannel> rows = Collections.singletonList(channel(1, 177));
        List<String> queued = new ArrayList<>();
        assertEquals(177, survey(rows, (site, timeout) -> SiteSurvey.FAILED, queued).filtered);
        assertTrue(queued.isEmpty());
        assertEquals(177, survey(rows, (site, timeout) -> 8, queued).queued);
    }

    @Test public void cancellationDuringValidationStopsRetryAndClosesPool() {
        SpeedRound round = new SpeedRound(true, "", 1, 12);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicInteger calls = new AtomicInteger();
        assertFalse(round.survey.run(Collections.singletonList(channel(1, 1)), round, pool, 1,
                (site, timeout) -> {
                    calls.incrementAndGet();
                    return SiteSurvey.FAILED;
                }, () -> calls.get() > 0, (done, total) -> assertEquals(0, done)));
        assertEquals(1, calls.get());
        assertTrue(pool.isShutdown());
    }

    @Test public void realLoopbackListenerIsReachableWithoutHttpResponse() throws Exception {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0, 1,
                java.net.InetAddress.getByName("127.0.0.1"))) {
            assertTrue(SiteSurvey.tcp("http://127.0.0.1:" + socket.getLocalPort(), 1500) >= 0);
        }
    }


    @Test public void duplicateRelayDestinationsCannotConsumeChannelQuota() {
        LiveChannel row = channel(0, 0);
        // 不同的 SSM 入口经 udpxy 改写后指向同一路径。
        for (int i = 1; i <= 200; i++)
            row.addSourceUrl("udp://10.0.0." + i + "@232.1.1.1:1234");
        row.addSourceUrl("http://tv.example/fallback");
        SpeedRound round = new SpeedRound(false, "http://relay:4022", 1, 12);
        List<String> tasks = new ArrayList<>();
        SpeedRound.Stats stats = round.plan(Collections.singletonList(row), 0,
                (owner, source, url, index) -> tasks.add(url));
        assertEquals(0, stats.capped);
        assertEquals(Arrays.asList("http://relay:4022/udp/232.1.1.1:1234",
                "http://tv.example/fallback"), tasks);
    }

    @Test public void blockedNativeCannotCrowdOutReachableHttpOrDropWorkingRelay() {
        LiveChannel row = channel(0, 0);
        for (int i = 1; i <= 200; i++) row.addSourceUrl("udp://239.1.1." + i + ":1234");
        row.addSourceUrl("http://tv.example/fallback");
        for (boolean relayUp : new boolean[]{false,true}) {
            SpeedRound round = new SpeedRound(true, "http://relay:4022", 1, 12);
            List<LiveChannel> rows = Collections.singletonList(row);
            assertTrue(round.survey.run(rows, round, Executors.newSingleThreadExecutor(), 1,
                    (site, timeout) -> site.contains("relay") ? (relayUp ? 20 : SiteSurvey.FAILED) : 5,
                    () -> false, (done, total) -> {}));
            List<String> tasks = new ArrayList<>();
            SpeedRound.Stats stats = round.plan(rows, 0, true,
                    (owner, source, url, index) -> tasks.add(url));
            assertEquals("http://tv.example/fallback", tasks.get(0));
            assertEquals(relayUp ? 200 : 1, tasks.size());
            assertEquals(relayUp ? 0 : 200, stats.filtered);
            for (String url : tasks) assertTrue(url.startsWith("http://"));
        }
    }

    @Test(timeout = 5000) public void stuckDnsLeavesOnlyThatSiteUnknownAndNextSiteRuns() {
        LiveChannel row = channel(1, 1);
        row.addSourceUrl("http://fast.example/next");
        CountDownLatch release = new CountDownLatch(1);
        SpeedRound round = new SpeedRound(true, "", 1, 12);
        List<LiveChannel> rows = Collections.singletonList(row);
        try {
            assertTrue(round.survey.run(rows, round, Executors.newSingleThreadExecutor(), 1,
                    (site, timeout) -> site.contains("fast") ? 1 : SiteSurvey.tcp(site, 100, host -> {
                        try { release.await(); } catch (InterruptedException ignored) {}
                        return new java.net.InetAddress[0];
                    }), () -> false, (done, total) -> {}));
            List<String> tasks = new ArrayList<>();
            SpeedRound.Stats stats = round.plan(rows, 0, (owner, source, url, index) -> tasks.add(url));
            assertEquals(1, stats.uncertain);
            assertEquals(0, stats.blocked);
            assertEquals(Arrays.asList("http://fast.example/next", "http://tv.example/1/0"), tasks);
        } finally { release.countDown(); }
    }

    @Test public void resolverFailureIsConfirmedTwiceBeforeFiltering() {
        AtomicInteger calls = new AtomicInteger();
        List<String> tasks = new ArrayList<>();
        SpeedRound.Stats stats = survey(Collections.singletonList(channel(0, 201)),
                (site, timeout) -> SiteSurvey.tcp(site, timeout, host -> {
                    calls.incrementAndGet();
                    throw new java.net.UnknownHostException(host);
                }), tasks);
        assertEquals(2, calls.get());
        assertEquals(201, stats.filtered);
        assertEquals(0, stats.capped);
        assertTrue(tasks.isEmpty());
    }


    @Test public void unverifiedNativeDoesNotRankAsZeroLatencyAtChannelLimit() {
        LiveChannel row = channel(0, 0);
        for (int i = 1; i <= 200; i++) row.addSourceUrl("udp://239.1.1." + i + ":1234");
        row.addSourceUrl("http://tv.example/reachable");
        List<String> tasks = new ArrayList<>();
        SpeedRound.Stats stats = survey(Collections.singletonList(row),
                (site, timeout) -> site.contains("relay") ? SiteSurvey.FAILED : 25, tasks);
        assertEquals(1, stats.capped);
        assertEquals(200, tasks.size());
        assertEquals("http://tv.example/reachable", tasks.get(0));
        assertEquals("udp://239.1.1.1:1234", tasks.get(1));
    }

    @Test public void dualModeCountsLogicalLinesAndKeepsNativeFirstWithinEachPair() {
        LiveChannel row = channel(0, 0);
        for (int i = 1; i <= 201; i++) row.addSourceUrl("udp://239.1.1." + i + ":1234");
        List<String> tasks = new ArrayList<>();
        SpeedRound.Stats stats = survey(Collections.singletonList(row), (site, timeout) -> 5, tasks);
        assertEquals(1, stats.capped);
        assertEquals(400, tasks.size());
        assertEquals("udp://239.1.1.200:1234", tasks.get(398));
        assertEquals("http://relay:4022/udp/239.1.1.200:1234", tasks.get(399));
    }

}
