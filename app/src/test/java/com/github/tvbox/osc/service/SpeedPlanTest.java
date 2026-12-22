package com.github.tvbox.osc.service;

import com.github.tvbox.osc.bean.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import static org.junit.Assert.*;

public class SpeedPlanTest {
    private static final String UDP = "udp://239.1.1.1:5000", BASE = "http://192.168.1.2:4022";
    private static final String RELAY = BASE + "/udp/239.1.1.1:5000";

    @Test public void shareActualTargetsAndMapProxyToLogicalAddress() {
        SpeedPlan plan = new SpeedPlan(true, BASE);
        LiveChannel a = new LiveChannel("A","g");
        a.addSourceUrl(UDP);
        a.addSourceUrl(RELAY);
        LiveChannel b = new LiveChannel("B","g");
        b.addSourceUrl("udp://@239.1.1.1:5000");
        plan.add(a);
        plan.add(b);
        assertEquals(2, plan.names.size());
        assertEquals(Arrays.asList(UDP, RELAY), plan.routes(UDP));
        assertEquals(Collections.singletonList(RELAY), new SpeedPlan(false, BASE).routes(UDP));
        SpeedTestResult failed = new SpeedTestResult(UDP,"A"), ok = new SpeedTestResult(RELAY,"A");
        ok.setAvailable(true);
        assertSame(ok, SpeedPlan.better(failed, ok));
        assertFalse(failed.isAvailable());
    }

    @Test public void selectThreePerChannelAndDeduplicate() {
        SpeedPlan plan = new SpeedPlan(true, "");
        LiveChannel a = new LiveChannel("A","g"), b = new LiveChannel("B","g");
        Map<String, SpeedTestResult> tested = new LinkedHashMap<>();
        for (int i = 0; i < 8; i++) {
            String url = "https://example.com/" + i;
            SpeedTestResult r = new SpeedTestResult(url, "");
            r.setAvailable(i < 7);
            r.setQualityScore(i);
            tested.put(url, r);
            a.addSourceUrl(url);
            b.addSourceUrl(url);
        }
        plan.add(a);
        plan.add(b);
        assertEquals(8, plan.names.size());
        assertEquals(3, plan.finalists(tested,false).size());
        assertEquals(7, plan.finalists(tested,true).size());
        assertTrue(plan.finalists(tested,false).contains("https://example.com/6"));
    }

    @Test public void incrementalAgeAndBackoff() {
        SpeedTestResult r = new SpeedTestResult("a","test");
        r.setTestTime(1000);
        assertTrue(SpeedPlan.due(null, 1000, 24));
        assertFalse(SpeedPlan.due(r, 1000 + 899999, 24));
        assertTrue(SpeedPlan.due(r, 1000 + 900000, 24));
        r.setFailureStreak(2);
        assertEquals(TimeUnit.MINUTES.toMillis(30), SpeedPlan.ttl(r,24));
        r.setFailureStreak(100);
        assertEquals(TimeUnit.HOURS.toMillis(24), SpeedPlan.ttl(r,24));
        r.setAvailable(true);
        r.setQualityScore(90);
        assertEquals(TimeUnit.HOURS.toMillis(3), SpeedPlan.ttl(r,24));
        r.setDetailed(true);
        assertEquals(TimeUnit.HOURS.toMillis(24), SpeedPlan.ttl(r,24));
        r.setQualityScore(60);
        assertEquals(TimeUnit.HOURS.toMillis(12), SpeedPlan.ttl(r,24));
        assertEquals(TimeUnit.HOURS.toMillis(1), SpeedPlan.ttl(r,1));
    }

    @Test public void cacheKeysNeverShareDataAcrossNetworks() {
        assertNotEquals(SpeedTestEngine.key("上海\n移动\nWIFI",UDP),
                SpeedTestEngine.key("上海\n移动\nETHERNET",UDP));
        assertNotEquals(SpeedTestEngine.key("上海\n移动\nWIFI",UDP),
                SpeedTestEngine.key("上海\n电信\nWIFI",UDP));
    }
}
