package com.github.tvbox.osc.player;

import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class MulticastCircuitTest {
    private final MulticastCircuit circuit = new MulticastCircuit();
    private final String nativeUrl = "rtp://239.1.2.3:8000";
    private final String http = "http://example.org/live";
    private final String proxy = "http://192.168.1.1:4022";
    private void fail(int group, long now) {
        circuit.report(0, "239.1.2." + group, false, now);
    }

    @Test public void requiresDistinctGroupsInOneWindow() {
        fail(1, 0); fail(1, 1); fail(1, 2); fail(2, 3);
        assertFalse(circuit.blocked(4));
        fail(3, 91000); fail(2, 91001);
        assertFalse(circuit.blocked(91001));
        fail(1, 91002);
        assertTrue(circuit.blocked(91002));
    }

    @Test public void successfulPacketAndNetworkChangeDiscardOldFailures() {
        fail(1, 0); fail(2, 1);
        circuit.report(0, "239.1.2.3", true, 2);
        fail(3, 3);
        assertFalse(circuit.blocked(3));
        fail(1, 4); fail(2, 5);
        assertTrue(circuit.blocked(6));
        circuit.reset();
        fail(1, 7); fail(2, 8); fail(3, 9);
        assertFalse(circuit.blocked(10));
    }

    @Test public void halfOpenRetriesAndSuccessRestores() {
        fail(1, 0); fail(2, 1); fail(3, 2);
        assertTrue(circuit.blocked(300001));
        assertFalse(circuit.blocked(300002));
        fail(4, 300003);
        assertTrue(circuit.blocked(300004));
        circuit.report(0, "239.1.2.5", true, 300005);
        assertFalse(circuit.blocked(300006));
    }

    @Test public void degradedRoutesRespectManualAndLastChoice() {
        List<String> urls = Arrays.asList(nativeUrl, http);
        Set<String> attempted = new HashSet<>();
        String relay = proxy + "/rtp/239.1.2.3:8000";
        assertEquals(relay, PlaybackRoute.choose(urls, nativeUrl, false, true, proxy, attempted, s -> false, true).url);
        attempted.add(relay);
        assertEquals(http, PlaybackRoute.choose(urls, null, false, true, proxy, attempted, s -> true, true).url);
        assertEquals(nativeUrl, PlaybackRoute.choose(urls, nativeUrl, true, true, proxy, attempted, s -> true, true).url);
        attempted.add(http);
        assertNull(PlaybackRoute.choose(urls, null, false, true, proxy, attempted, s -> false, true));
    }

    @Test public void relayParsingRejectsUnicastCredentialsAndFakePaths() {
        assertEquals(nativeUrl, MulticastEndpoint.fromRelay(proxy + "/live/rtp/239.1.2.3:8000?key=1").nativeUrl());
        assertNull(MulticastEndpoint.fromRelay(proxy + "/?path=/udp/239.0.0.1:80"));
        assertNull(MulticastEndpoint.fromRelay(proxy + "/udp/127.0.0.1:80"));
        assertNull(MulticastEndpoint.fromRelay(proxy + "/udp/1.2.3.4@239.1.1.1:80"));
        assertNull(MulticastEndpoint.fromRelay("https://u:p@test/rtp/239.1.1.1:80"));
    }
}
