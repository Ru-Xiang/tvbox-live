package com.github.tvbox.osc.util;

import com.github.tvbox.osc.bean.SpeedTestResult;
import org.junit.Test;
import static org.junit.Assert.*;

public class StreamQualityScorerTest {
    private SpeedTestResult sample() {
        SpeedTestResult r = new SpeedTestResult("http://test/live", "频道");
        r.setAvailable(true);
        r.setSpeed(1000);
        r.setBandwidth(4_096_000);
        r.setSegments(3, 3);
        r.setVariation(0);
        r.setLatency(100);
        return r;
    }

    @Test public void actualThroughputMustCoverDeclaredBitrate() {
        SpeedTestResult r = sample();
        int smooth = StreamQualityScorer.score(r);
        r.setBandwidth(16_384_000);
        r.setResolution("3840x2160");
        r.setCodecs("av01");
        assertTrue(StreamQualityScorer.score(r) < smooth / 2);
        r.setSegments(0, 0);
        assertTrue(StreamQualityScorer.score(r) >= smooth);
    }

    @Test public void variabilityTimeoutRetryAndPartialSegmentsReduceScore() {
        SpeedTestResult r = sample();
        int perfect = StreamQualityScorer.score(r);
        StreamQualityScorer.Rates rates = new StreamQualityScorer.Rates();
        rates.add(100);
        rates.add(0);
        rates.add(200);
        rates.finish(r);
        int jitter = StreamQualityScorer.score(r);
        assertTrue(jitter < perfect);
        r.setRetried(true);
        int retry = StreamQualityScorer.score(r);
        assertTrue(retry < jitter);
        r.setLatency(1500);
        int delayed = StreamQualityScorer.score(r);
        assertTrue(delayed < retry);
        r.setSegments(3, 2);
        assertTrue(StreamQualityScorer.score(r) < delayed);
    }

    @Test public void invalidSpeedAndMissingMetadataAreSafe() {
        SpeedTestResult r = sample();
        r.setResolution("invalid");
        r.setBandwidth(0);
        r.setVariation(Double.NaN);
        assertTrue(StreamQualityScorer.score(r) > 0);
        for (double invalid : new double[]{0, -1, Double.NaN, Double.POSITIVE_INFINITY}) {
            r.setSpeed(invalid);
            assertEquals(0, StreamQualityScorer.score(r));
        }
        r.setSpeed(1000);
        r.setAvailable(false);
        assertEquals(0, StreamQualityScorer.score(r));
    }
}
