package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.SpeedTestResult;
import org.junit.Test;
import static org.junit.Assert.*;

public class SourceHealthTest {
    private final SourceHealth health = new SourceHealth();
    private final SpeedTestResult result = new SpeedTestResult("a", "频道");

    @Test public void failedTestExpiresWithoutDeletingUrl() {
        result.setTestTime(1000);
        assertTrue(health.cooling("a", 1001, result, true));
        assertFalse(health.cooling("a", 1001, result, false));
        assertFalse(health.cooling("a", 999, result, true));
        assertFalse(health.cooling("a", 1000 + SourceHealth.COOLDOWN_MS, result, true));
        result.setAvailable(true);
        assertFalse(health.cooling("a", 1001, result, true));
    }

    @Test public void skippedTestIsNotFailure() {
        result.setTestTime(1000);
        result.setFailureType(SpeedTestEngine.FAILURE_UNSUPPORTED);
        assertFalse(health.cooling("a", 2000, result, true));
        result.setFailureType(SpeedTestEngine.FAILURE_HIGH_LATENCY);
        assertFalse(health.cooling("a", 2000, result, true));
    }

    @Test public void stablePlaybackOverridesOnlyOlderFailures() {
        result.setTestTime(1000);
        health.failed("a", 1100);
        result.setAvailable(true);
        assertTrue(health.cooling("a", 1200, result, true));
        result.setAvailable(false);
        health.recovered("a", 1300);
        assertFalse(health.cooling("a", 1400, result, true));
        result.setTestTime(1500);
        assertTrue(health.cooling("a", 1600, result, true));
    }

    @Test public void multicastAliasesShareFailureWithoutPenalizingProxy() {
        String udp = "udp://239.1.2.3:1234", rtp = "rtp://239.1.2.3:1234";
        health.failed(udp, 1000);
        assertTrue(health.cooling(rtp, 1010, null, true));
        assertFalse(health.cooling("http://router/udp/239.1.2.3:1234", 1010, null, true));
        health.recovered(rtp, 1050);
        assertFalse(health.cooling(udp, 1100, null, true));
    }

    @Test public void lateNetworkFailureCannotOverwriteNewerEvidence() {
        health.failed("a", 5000);
        health.failed("a", 1000);
        assertTrue(health.cooling("a", 1000 + SourceHealth.COOLDOWN_MS, null, false));
        health.recovered("b", 5000);
        health.failed("b", 1000);
        assertFalse(health.cooling("b", 6000, null, false));
    }

    @Test public void playbackFailureIsIsolatedAndRecoverable() {
        health.failed("a", 1000);
        assertTrue(health.cooling("a", 1010, null, false));
        assertFalse(health.cooling("b", 1010, null, false));
        health.recovered("a");
        assertFalse(health.cooling("a", 1020, null, false));
        health.failed("b", 2000);
        assertFalse(health.cooling("b", 2000 + SourceHealth.COOLDOWN_MS, null, true));
    }
}
