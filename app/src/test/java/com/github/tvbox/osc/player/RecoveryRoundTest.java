package com.github.tvbox.osc.player;

import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;
import static com.github.tvbox.osc.player.PlaybackFailure.*;
import static com.github.tvbox.osc.player.PlaybackRoute.Mode.*;

/** 组合验证候选资格、退避、错误归因以及同一轮预算。 */
public class RecoveryRoundTest {
    private static final String A = "https://a.invalid/tv";
    private static final String B = "https://b.invalid/tv";
    private static final String C = "https://c.invalid/tv";
    private static final String UDP = "udp://239.1.1.2:1234";
    private final PlaybackAttempts round = new PlaybackAttempts();

    private PlaybackRoute candidate(List<String> urls, PlaybackRoute.Mode mode, boolean blocked, boolean cooling) {
        return PlaybackRoute.choose(urls, null, false, true, "",
                mode == RETRY ? Collections.emptySet() : round.excluded(A, 10000),
                u -> cooling, blocked, false, mode == RETRY ? round::retryPriority : u -> 50, null, mode);
    }

    @Test public void blockedAndCoolingAreNotHealthyAlternatives() {
        List<String> list = Arrays.asList(UDP, B, A);
        assertNull(candidate(list, HEALTHY, true, true));
        assertEquals(B, candidate(list, FALLBACK, true, true).url);
        round.failed(UDP, TEMPORARY, 99, true, 100);
        assertNull(candidate(list, RETRY, true, false));
        assertEquals(UDP, candidate(list, RETRY, false, false).url);
        assertEquals(UDP, PlaybackRoute.choose(list, UDP, true, true, "",
                Collections.emptySet(), u -> true, true).url);
    }

    @Test public void retryStableSourceBeforeLastFailedAndRevalidateCatalog() {
        round.failed(A, NETWORK, 95, true, 10);
        round.failed(B, TEMPORARY, 75, false, 20);
        round.failed(C, PlaybackFailure.http(404), 100, true, 30);
        assertEquals(A, candidate(Arrays.asList(C, B, A), RETRY, false, true).url);
        assertEquals(B, candidate(Arrays.asList(C, B), RETRY, false, true).url);
        assertNull(candidate(Collections.singletonList(C), RETRY, false, true));
        round.failed(A, PERMANENT, 95, true, 40);
        assertEquals(B, candidate(Arrays.asList(A, C, B), RETRY, false, true).url);
    }

    @Test public void ordinaryFailuresRotateRetriesAndNeverOverrideBlockedNative() {
        round.failed(A, NETWORK, 90, false, 100);
        round.failed(B, NETWORK, 81, false, 200);
        round.failed(UDP, TEMPORARY, 99, true, 300);
        List<String> all = Arrays.asList(A, B, UDP);
        assertEquals(A, candidate(all, RETRY, true, true).url);
        round.failed(A, NETWORK, 0, false, 400);
        assertEquals(B, candidate(all, RETRY, true, true).url);
    }

    @Test public void budgetIncludesRestoringAttemptsAndAllDelays() {
        round.begin(100);
        assertEquals(3000, round.timeout(100, 3, false));
        assertEquals(0, round.timeout(100, 0, false));
        assertEquals(30000, round.timeout(100, 0, true));
        long now = 3100;
        for (long expected : new long[]{2000,4000,8000}) {
            assertEquals(expected, round.nextDelay(now));
            now += expected;
            round.begin(now);
            assertEquals(3000, round.timeout(now,3,true));
            now += 3000;
        }
        assertEquals(26100, now);
        assertEquals(-1, round.nextDelay(now));
        assertEquals(4000, round.timeout(now, 20, true));
        assertEquals(0, round.remaining(30100));
    }

    @Test public void disabledInitialTimeoutStillAllowsFallbackAfterLongWait() {
        assertEquals(0, round.timeout(100, 0, false));
        round.begin(60000);
        assertEquals(30000, round.timeout(60000, 0, true));
        assertEquals(10000, round.timeout(80000, 0, true));
        round.reset(2);
        assertEquals(6000, round.timeout(1, 6, false));
        assertEquals(30000, round.remaining(6001));
    }

    @Test public void pauseDoesNotDrainBudgetOrResetBackoff() {
        round.begin(0);
        round.pause(500);
        round.pause(1000);
        assertEquals(29500, round.remaining(100000));
        round.resume(100500);
        assertEquals(1000, round.remaining(129000));
        assertEquals(-1, round.nextDelay(129000));
        round.sync(1);
        assertEquals(30000, round.remaining(129000));
        assertEquals(2000, round.nextDelay(129000));
    }

    @Test public void intermittentFramesCannotCreateAnotherRecoveryBudget() {
        round.begin(1000);
        round.started(13000);
        round.begin(20000);
        assertEquals(18000, round.remaining(20000));
        round.started(33000);
        round.begin(40000);
        assertEquals(5000, round.remaining(40000));
        round.recovered();
        assertEquals(30000, round.remaining(45000));
    }

    @Test public void simultaneousHostFailuresAreNotChargedToEitherSource() {
        PlaybackIncident pending = new PlaybackIncident();
        PlaybackWindow window = new PlaybackWindow(0);
        window.playing(1000);
        pending.defer(A, window.finish(45000, PlaybackWindow.End.FAILURE), 100);
        round.failed(A, NETWORK, 88, false, 100);
        round.failed(A + "?token=1", NETWORK, 80, false, 150);
        assertFalse(round.networkFault());
        round.failed(B, NETWORK, 65, false, 300);
        pending.defer(B, new PlaybackWindow(0).finish(2000, PlaybackWindow.End.TIMEOUT), 300);
        assertTrue(round.networkFault());
        List<String> visited = new ArrayList<>();
        pending.settle(round.networkFault(), (url, sample, charge, at) -> {
            visited.add(url);
            assertFalse(charge);
            if (A.equals(url)) {
                assertEquals(44000, sample.playingMs);
                assertEquals(0, sample.failureWeight(), 0);
            } else assertNull(sample);
        });
        assertEquals(Arrays.asList(A, B), visited);
        pending.settle(false, (url, sample, charge, at) -> fail());
        round.started(400);
        assertFalse(round.networkFault());
    }

    @Test public void switchingNetworkDropsPendingIncidentAndExclusions() {
        PlaybackIncident pending = new PlaybackIncident();
        round.reset(1);
        round.failed(A, PERMANENT, 0, false, 1);
        round.failed(B, NETWORK, 0, false, 2);
        pending.defer(B, null, 2);
        assertTrue(round.sync(2));
        pending.discard();
        pending.settle(false, (url, sample, charge, at) -> fail());
        assertTrue(round.excluded(null, 10).isEmpty());
        assertNull(candidate(Arrays.asList(A,B), RETRY, false, false));
    }

    @Test public void permanentHttpErrorsAndServerFailuresAreDistinct() {
        for (int code : new int[]{401,403,404,410,415}) assertTrue(PlaybackFailure.http(code).permanent());
        for (int code : new int[]{408,429,500,502,503}) assertFalse(PlaybackFailure.http(code).permanent());
        assertEquals(NETWORK, PlaybackFailure.classify(new java.net.SocketTimeoutException()));
    }
}
