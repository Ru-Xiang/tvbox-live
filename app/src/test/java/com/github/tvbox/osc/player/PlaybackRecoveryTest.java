package com.github.tvbox.osc.player;

import org.junit.Test;
import static org.junit.Assert.*;
import static com.github.tvbox.osc.player.PlaybackRecovery.Action.*;

public class PlaybackRecoveryTest {
    private final PlaybackRecovery recovery = new PlaybackRecovery();

    @Test public void startupAndBriefBuffersDoNotTriggerRecovery() {
        recovery.start(false);
        assertFalse(recovery.buffering(0));
        assertEquals(WAIT, recovery.check(20000, true));
        for (int i = 0; i < 4; i++) {
            recovery.ready();
            assertTrue(recovery.buffering(i * 3000));
            assertEquals(WAIT, recovery.check(i * 3000 + 1999, true));
        }
    }

    @Test public void longStallUsesAvailableBackupWithoutRetryingBadSource() {
        recovery.ready();
        recovery.buffering(0);
        assertEquals(WAIT, recovery.check(4999, true));
        assertEquals(SWITCH, recovery.check(5000, true));
        assertEquals(SWITCH, recovery.check(8000, true));
        recovery.start(true);
        assertFalse(recovery.buffering(9000));
        recovery.ready();
        recovery.buffering(10000);
        assertEquals(SWITCH, recovery.check(18000, true));
        recovery.start(false);
        recovery.ready();
        recovery.buffering(20000);
        assertEquals(SWITCH, recovery.check(28000, true));
    }

    @Test public void thirdDistinctStallSwitchesOnlyWithBackup() {
        for (int i = 0; i < 3; i++) {
            recovery.ready();
            long start = i * 5000;
            assertTrue(recovery.buffering(start));
            assertFalse(recovery.buffering(start + 500));
            assertEquals(WAIT, recovery.check(start + 2000, false));
            assertEquals(i == 2 ? SWITCH : WAIT, recovery.check(start + 2100, true));
        }
    }

    @Test public void noBackupNeverSwitchesToAnEmptyList() {
        recovery.start(false);
        recovery.ready();
        recovery.buffering(1000);
        assertEquals(RECONNECT, recovery.check(9000, false));
        recovery.start(true);
        recovery.ready();
        recovery.buffering(12000);
        assertEquals(RECONNECT, recovery.check(20000, false));
    }

    @Test public void onlySameRouteRetriesKeepRecentStalls() {
        for (boolean sameRoute : new boolean[]{false, true}) {
            recovery.start(false);
            for (int i = 0; i < 2; i++) {
                recovery.ready();
                recovery.buffering(i * 5000);
                assertEquals(WAIT, recovery.check(i * 5000 + 2000, true));
            }
            recovery.start(sameRoute);
            recovery.ready();
            recovery.buffering(10000);
            assertEquals(sameRoute ? SWITCH : WAIT, recovery.check(12000, true));
        }
    }

    @Test public void expiredStallsAndPausedPlaybackAreIgnored() {
        recovery.ready();
        for (int i = 0; i < 3; i++) {
            long start = i * 30000L;
            recovery.buffering(start);
            assertEquals(WAIT, recovery.check(start + 2000, true));
            recovery.ready();
        }
        recovery.buffering(70000);
        recovery.pause();
        assertEquals(WAIT, recovery.check(100000, true));
    }
}
