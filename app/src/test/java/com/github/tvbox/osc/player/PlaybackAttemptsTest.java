package com.github.tvbox.osc.player;

import com.github.tvbox.osc.service.SourceHealth;
import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public class PlaybackAttemptsTest {
    private final PlaybackAttempts attempts = new PlaybackAttempts();
    private static final String A = "http://a/live", B = "http://b/live";

    @Test public void networkChangeReopensOldAlternativesButKeepsCurrentPlaying() {
        attempts.reset(1);
        attempts.tried(A, 100);
        attempts.tried(B, 200);
        assertNull(PlaybackRoute.choose(Arrays.asList(A,B), null, false, true, "",
                attempts.excluded(B, 500), url -> false));
        assertFalse(attempts.sync(1));
        assertTrue(attempts.sync(2));
        assertEquals(A, PlaybackRoute.choose(Arrays.asList(A,B), null, false, true, "",
                attempts.excluded(B, 600), url -> false).url);
    }

    @Test public void expirationIsIndividualAndAliasesDoNotBypassIt() {
        String udp = "udp://239.1.1.1:1234", rtp = "rtp://239.1.1.1:1234";
        attempts.tried(rtp, 10);
        attempts.tried(B, 1000);
        assertNull(PlaybackRoute.choose(Arrays.asList(udp,rtp,B), null, false, true, "",
                attempts.excluded(null, 2000), url -> false));
        long end = 10 + SourceHealth.COOLDOWN_MS;
        assertFalse(attempts.excluded(null, end).contains(udp));
        assertTrue(attempts.excluded(null, end).contains(B));
        assertTrue(attempts.excluded(rtp, end).contains(udp));
    }

    @Test public void singleRouteBackoffStopsUntilStableOrNetworkChanges() {
        attempts.reset(5);
        for (long expected : new long[]{2000, 4000, 8000, -1, -1})
            assertEquals(expected, attempts.nextDelay(0));
        attempts.recovered();
        assertEquals(2000, attempts.nextDelay(0));
        attempts.sync(6);
        assertEquals(2000, attempts.nextDelay(0));
    }

    @Test public void onlyConfirmedAudioOrRenderedVideoEndsStartupTimeout() {
        assertFalse(PlaybackRecovery.started(true, false, true, true));
        assertFalse(PlaybackRecovery.started(true, false, false, false));
        assertFalse(PlaybackRecovery.started(false, true, true, true));
        assertTrue(PlaybackRecovery.started(true, false, false, true));
        assertTrue(PlaybackRecovery.started(true, true, true, false));
    }
}
