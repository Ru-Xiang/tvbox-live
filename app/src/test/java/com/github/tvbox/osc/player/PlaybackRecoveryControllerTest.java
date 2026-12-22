package com.github.tvbox.osc.player;

import org.junit.Test;
import static org.junit.Assert.*;
import static com.github.tvbox.osc.player.PlaybackRecoveryController.RecoveryAction.*;
import static com.github.tvbox.osc.player.PlaybackRecoveryController.Timer.*;
import static com.github.tvbox.osc.player.PlaybackFailure.*;

public class PlaybackRecoveryControllerTest implements PlaybackRecoveryController.Scheduler {
    private final PlaybackRecoveryController c = new PlaybackRecoveryController(this);
    private Runnable task;
    private long delay;
    private int calls;

    public PlaybackRecoveryControllerTest() { c.start(1); }
    public void post(Runnable r, long ms) { task = r; delay = ms; }
    public void remove(Runnable r) { if (task == r) task = null; }

    @Test public void firstTimeoutAndRecoveryAreIndependent() {
        for (int seconds : new int[]{0, 6, 30, 45, 60}) {
            c.start(1);
            assertEquals(seconds * 1000L, c.attempts.timeout(0, seconds, false));
            long failed = seconds * 1000L;
            assertEquals(SWITCH_SOURCE, c.decide(failed, true, false).action);
            assertEquals(30000, c.attempts.timeout(failed, 60, true));
            assertEquals(500, c.attempts.timeout(failed + 29500, 6, true));
            assertEquals(STOP, c.decide(failed + 30000, true, true).action);
        }
    }

    @Test public void errorsBeforeStallThresholdChargeEveryBuffer() {
        long now = 5000;
        for (int i=0; i<4; i++) {
            c.connecting(false);
            c.playing(now);
            assertTrue(c.buffering(now));
            assertFalse(c.buffering(now+100));
            assertEquals(PlaybackRecovery.Action.WAIT, c.recovery.check(now+2000,true));
            now += 4600;
            assertEquals(i == 3 ? STOP : SWITCH_SOURCE, c.decide(now,true,false).action);
            now += 5000;
        }
    }

    @Test public void deadlineShortensStallPoll() {
        c.attempts.begin(0);
        c.playing(29800);
        c.buffering(40000);
        assertEquals(200, c.stallDelay(40000));
        assertEquals(STOP, c.decide(40200,true,true).action);
    }

    @Test public void threeTimeoutsAnd404StillReachFifthSource() {
        for (int i=1; i<=4; i++) {
            long now = Math.min(i*6000,18100);
            c.attempts.failed("http://host"+i+"/tv", i==4 ? PERMANENT : NETWORK, 50,false,now);
            if (i==2) assertTrue(c.attempts.networkFault());
            assertEquals(SWITCH_SOURCE, c.decide(now,true,true).action);
        }
        assertEquals(2000,c.decide(19000,false,true).delayMs);
    }

    @Test public void noRoomForBackoffStillAllowsFreshRoute() {
        c.attempts.begin(1000);
        assertEquals(STOP, c.decide(30900,false,true).action);
        assertEquals(SWITCH_SOURCE, c.decide(30900,true,true).action);
    }

    @Test public void sameConnectionPreservesPermanentExclusionsAndBudget() {
        c.attempts.failed("http://a/tv",PERMANENT,90,true,500);
        c.decide(500,true,false);
        assertFalse(c.attempts.sync(1));
        assertTrue(c.attempts.excluded(null,1800).contains("http://a/tv"));
        assertEquals(28700,c.attempts.remaining(1800));
        assertTrue(c.attempts.sync(2));
        assertTrue(c.attempts.excluded(null,1800).isEmpty());
    }

    @Test public void offlineDuringBackoffInvalidatesQueuedTask() {
        c.retry(0,2000,()->calls++);
        Runnable old = task;
        assertTrue(c.offline());
        assertFalse(c.offline());
        c.start(2);
        old.run();
        assertEquals(0,calls);
        assertTrue(c.active());
        assertTrue(c.offline());
    }

    @Test public void cancelledAndExhaustedSessionsStayStopped() {
        for (boolean failed : new boolean[]{true,false}) {
            c.start(1);
            c.stop(failed);
            assertFalse(c.active());
            assertFalse(c.offline());
        }
    }

    @Test public void pauseFreezesBackoffAndBudgetTogether() {
        c.attempts.begin(0);
        c.retry(0,4000,()->calls++);
        Runnable old=task;
        c.pause(1000);
        old.run();
        c.resume(21000);
        assertEquals(3000,delay);
        assertEquals(29000,c.attempts.remaining(21000));
        task.run();
        old.run();
        assertEquals(1,calls);
    }

    @Test public void suppressionDoesNotRestartInitialTimeout() {
        c.connecting(false);
        assertEquals(6000,c.launchTimeout(0,6,false));
        c.pause(5000);
        c.resume(45000);
        assertEquals(1000,c.launchTimeout(45000,6,false));
        c.failure(46000);
        c.connecting(false);
        assertEquals(6000,c.launchTimeout(46000,6,true));
    }

    @Test public void errorDuringSuppressionDoesNotStrandRetry() {
        c.connecting(false);
        c.playing(100);
        c.pause(200);
        c.failure(10000);
        c.retry(10000,2000,()->calls++);
        task.run();
        assertEquals(1,calls);
        assertEquals(28000,c.attempts.remaining(12000));
    }

    @Test public void reconnectAfterOfflineClearsOldBufferAndLaunchDeadline() {
        c.launchTimeout(0,6,false);
        c.offline();
        c.start(2);
        assertEquals(6000,c.launchTimeout(40000,6,false));
        c.playing(42000);
        c.buffering(43000);
        c.offline();
        c.start(3);
        assertFalse(c.recovery.hasStarted());
        assertFalse(c.buffering(60000));
        assertEquals(30000,c.attempts.remaining(60000));
    }

    @Test public void channelChangeDropsEveryTimer() {
        for (PlaybackRecoveryController.Timer timer : PlaybackRecoveryController.Timer.values()) {
            c.schedule(timer,500,()->calls++);
            Runnable old=task;
            c.start(1);
            old.run();
            assertFalse(c.pending(timer));
        }
        assertEquals(0,calls);
    }

    @Test public void blockedMulticastCanFallBackToHttpDuringIncident() {
        String http="https://a/live";
        PlaybackRoute next=PlaybackRoute.choose(java.util.Arrays.asList("udp://239.1.2.3:1234",http),
                null,false,true,"",c.attempts.excluded(null,0),u->false,true);
        assertEquals(http,next.url);
        assertEquals(SWITCH_SOURCE, c.decide(0,true,false).action);
    }

    @Test public void removedCurrentRouteRetriesEarlierTransientFailure() {
        String a = "http://a/tv";
        c.attempts.failed(a, TEMPORARY, 80, false, 100);
        c.failure(100);
        c.failure(300);
        assertTrue(c.attempts.excluded(null,300).contains(a));
        boolean eligible = c.attempts.retryPriority(a) != Integer.MIN_VALUE;
        assertEquals(RETRY_SOURCE, c.decide(300,false,eligible).action);
        assertEquals(29800, c.attempts.remaining(300));
        assertEquals(SWITCH_SOURCE, c.afterDelay(2300,true).action);
        assertEquals(STOP, c.afterDelay(2300,false).action);
        assertEquals(STOP, c.afterDelay(30100,true).action);
        assertEquals(4000, c.decide(2400,false,true).delayMs);
    }

    @Test public void backgroundPreservesPendingRetryAndPermanentExclusion() {
        c.attempts.failed("http://a/tv",PERMANENT,80,false,100);
        c.failure(100);
        c.retry(200,c.decide(200,false,true).delayMs,()->calls++);
        c.pause(400);
        assertEquals(RESUME_SESSION,c.foreground(true,false,1));
        c.resume(5400);
        assertEquals(1800,delay);
        assertEquals(29700,c.attempts.remaining(5400));
        assertEquals(Integer.MIN_VALUE,c.attempts.retryPriority("http://a/tv"));
        task.run();
        assertEquals(1,calls);
        assertEquals(4000,c.decide(7200,false,true).delayMs);
    }

    @Test public void backgroundReturnChecksIntentNetworkAndChannel() {
        assertEquals(WAIT_NETWORK,c.foreground(true,true,1));
        assertEquals(START_SESSION,c.foreground(false,false,1));
        assertEquals(START_SESSION,c.foreground(true,false,2));
        c.stop(true);
        assertEquals(STOP,c.foreground(true,false,2));
    }

    @Test public void offlineManualUrlIsChannelScopedRevalidatedAndConsumedOnce() {
        c.requestManual("tv","B");
        c.offline();
        assertEquals("B",c.takeManual("tv",java.util.Arrays.asList("B","A")));
        assertNull(c.takeManual("tv",java.util.Arrays.asList("B","A")));
        c.requestManual("tv","B");
        assertNull(c.takeManual("tv",java.util.Collections.singletonList("A")));
        c.requestManual("tv","B");
        assertNull(c.takeManual("other",java.util.Collections.singletonList("B")));
        c.requestManual("tv","B");
        c.stop(false);
        assertNull(c.takeManual("tv",java.util.Collections.singletonList("B")));
    }

    @Test public void httpResponsesSeparateCorrelatedAndIndependentFailures() {
        for (int code : new int[]{404,503}) {
            c.start(1);
            PlaybackIncident incident = new PlaybackIncident();
            java.util.List<Boolean> charges = new java.util.ArrayList<>();
            PlaybackIncident.Sink sink = (url, sample, charge, at) -> charges.add(charge);
            for (String url : new String[]{"http://a/tv","http://b/tv"}) {
                c.attempts.failed(url,NETWORK,50,false,100);
                incident.defer(url,null,100);
            }
            assertTrue(c.attempts.networkFault());
            incident.beforeFailure(c.attempts,PlaybackFailure.http(code),sink);
            assertFalse(c.attempts.networkFault());
            c.attempts.failed("http://d/tv",NETWORK,50,false,300);
            incident.defer("http://d/tv",null,300);
            incident.settle(c.attempts.networkFault(),sink);
            assertEquals(java.util.Arrays.asList(false,false,true),charges);
        }
    }

    @Test public void foregroundReopenRetainsInitialDeadlineAndExclusionAfterLongAbsence() {
        c.attempts.failed("http://a/tv",PlaybackFailure.http(404),50,false,0);
        c.failure(0);
        assertEquals(6000,c.launchTimeout(0,6,true));
        c.pause(4500);
        c.resume(904500);
        c.reopen();
        assertEquals(1500,c.launchTimeout(904500,6,true));
        assertEquals(25500,c.attempts.remaining(904500));
        assertTrue(c.attempts.excluded(null,904500).contains("http://a/tv"));
    }

    @Test public void offlineAndStoppedSessionsCannotSwitchToFreshSources() {
        c.offline();
        assertEquals(WAIT_NETWORK, c.decide(1,true,true).action);
        c.stop(false);
        assertEquals(STOP, c.decide(2,true,true).action);
    }

    @Test public void localDecoderErrorDoesNotEndPendingNetworkIncident() {
        PlaybackIncident incident = new PlaybackIncident();
        incident.defer("http://a/tv",null,1);
        incident.beforeFailure(c.attempts,PERMANENT,(u,s,p,t)->fail());
        incident.settle(false,(u,s,p,t)->calls++);
        assertEquals(1,calls);
    }
}
