package com.github.tvbox.osc.player;

import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class RecoveryIntegrationTest {
    private static final String UDP = "udp://239.3.2.1:1234", BASE = "http://router:4022";
    private final List<Runnable> posted = new ArrayList<>();
    private final PlaybackRecoveryController session = new PlaybackRecoveryController(
            new PlaybackRecoveryController.Scheduler() {
                public void post(Runnable task, long delay) { posted.add(task); }
                public void remove(Runnable task) { posted.remove(task); }
            });

    @Test public void stableHttpReconnectGetsGraceButSharesDeadline() {
        PlaybackRoute stable = PlaybackRoute.choose(Collections.singletonList("https://test.invalid/live"),
                null,false,true,BASE, Collections.emptySet(),u->false);
        assertTrue(stable.canRetryStable(PlaybackFailure.NETWORK));
        assertFalse(stable.canRetryStable(PlaybackFailure.STALL));
        assertFalse(stable.canRetryStable(PlaybackFailure.PERMANENT));
        session.start(1);
        session.playing(1000);
        session.attempts.recovered();
        session.failure(31000);
        assertEquals(2000, session.decide(31000,false,true).delayMs);
        session.connecting(true);
        assertEquals(15000, session.liveTimeout(33000,5,true,true));
        session.failure(48000);
        session.connecting(true);
        assertEquals(13000, session.liveTimeout(48000,5,true,true));
        assertEquals(PlaybackRecoveryController.RecoveryAction.STOP,session.decide(61000,true,true).action);
    }

    @Test public void onlyChangedNetworkCanRestartExhaustedSessionOnce() {
        MulticastCircuit circuit = new MulticastCircuit();
        session.start(circuit.generation());
        session.stop(true);
        assertFalse(session.restartAfterFailure(circuit.generation(),true));
        circuit.reset();
        assertFalse(session.restartAfterFailure(circuit.generation(),false));
        assertTrue(session.restartAfterFailure(circuit.generation(),true));
        session.start(circuit.generation());
        assertFalse(session.restartAfterFailure(circuit.generation(),true));
        session.stop(false);
        circuit.reset();
        assertFalse(session.restartAfterFailure(circuit.generation(),true));
    }

    @Test public void offlineCancelsRetryAndReleasesAllReceivers() throws Exception {
        session.start(1);
        for (int i=0; i<100; i++) {
            MulticastScope scope = new MulticastScope();
            int[] closed = {0};
            scope.register(() -> closed[0]++);
            session.retry(0,2000,()->fail("obsolete retry"));
            Runnable stale = posted.get(0);
            assertTrue(session.offline());
            scope.close();
            scope.close();
            stale.run();
            assertEquals(1,closed[0]);
            assertTrue(posted.isEmpty());
            session.start(i+2);
        }
    }

    @Test public void blackNativeHasAlternativeEvenWithOneSubscription() {
        session.start(1);
        session.attempts.failed(UDP,PlaybackFailure.PERMANENT,80,true,40000);
        PlaybackRoute next = PlaybackRoute.choose(Collections.singletonList(UDP),null,false,true,BASE,
                session.attempts.excluded(UDP,40000),UDP::equals,false,false,u->50,null,PlaybackRoute.Mode.HEALTHY);
        assertEquals(UDP,next.source);
        assertEquals(BASE + "/udp/239.3.2.1:1234",next.url);
        assertFalse(next.canRetryStable(PlaybackFailure.NETWORK));
    }

    @Test public void circuitUsesPhysicalGenerationAndKeepsFallback() {
        MulticastCircuit circuit = new MulticastCircuit();
        long gen = circuit.generation();
        for (int i=1;i<=3;i++) circuit.report(gen,"239.1.1."+i,false,1000+i);
        PlaybackRoute route = PlaybackRoute.choose(Collections.singletonList(UDP),null,false,true,BASE,
                Collections.emptySet(),u->false,circuit.blocked(1100));
        assertTrue(route.url.startsWith(BASE));
        circuit.reset();
        for (int i=1;i<=3;i++) circuit.report(gen,"239.1.1."+i,false,2000+i);
        assertFalse(circuit.blocked(2100));
    }

    @Test public void lastProxyDeletionMatchesLogicalSourceAndCancelsPendingWork() {
        session.start(1);
        PlaybackRoute proxy = PlaybackRoute.choose(Collections.singletonList(UDP), null, false,
                true, BASE, Collections.singleton(UDP), u -> false);
        session.retry(0, 2000, () -> fail("deleted route"));
        Runnable stale = posted.get(0);
        assertEquals(UDP, PlaybackRoute.logical(proxy,proxy.url));
        session.stop(false);
        stale.run();
        assertFalse(session.restartAfterFailure(2,true));
        assertTrue(posted.isEmpty());
    }

}
