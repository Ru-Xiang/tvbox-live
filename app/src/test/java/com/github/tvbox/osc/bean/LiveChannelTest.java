package com.github.tvbox.osc.bean;

import org.junit.Test;
import java.util.Arrays;

import static org.junit.Assert.*;

public class LiveChannelTest {
    private final LiveChannel channel = new LiveChannel("频道", "分组");

    public LiveChannelTest() {
        channel.addSourceUrl("a");
        channel.addSourceUrl("b");
        channel.addSourceUrl("c");
    }

    @Test public void burstCannotOutrankVerifiedRouteOrDisplacePlayback() {
        channel.setSpeeds(Arrays.asList(5000.0, 300.0, 600.0));
        channel.markPlaying(true);
        channel.sortSourcesByMetrics(null, Arrays.asList(false, true, true));
        assertEquals(Arrays.asList("c","b","a"), channel.getSourceUrls());
        assertEquals("a", channel.getCurrentSourceUrl());
        channel.sortSourcesByMetrics(Arrays.asList(40, 55, 99), Arrays.asList(true, true, false));
        assertEquals(Arrays.asList("b","c","a"), channel.getSourceUrls());
        assertEquals(Arrays.asList(300.0, 600.0, 5000.0), channel.getSpeeds());
    }

    @Test public void pinSurvivesFallbackEvenWhenItWasAlreadyFirst() {
        channel.selectSource("b");
        channel.pinUrl("a");
        assertEquals("a", channel.getCurrentSourceUrl());
        channel.markPlaying(true);
        channel.selectSource("c");
        channel.sortSourcesByScores(Arrays.asList(0, 100, 80));
        assertEquals("c", channel.getCurrentSourceUrl());
        assertEquals("a", channel.pinnedSource());
        assertEquals("a", channel.getSourceUrls().get(0));
    }

    @Test public void lateSpeedUsesUrlAfterPinAndRemoval() {
        channel.moveSourceToTop("c");
        channel.removeSource("a");
        channel.updateSourceSpeed("a", 99);
        channel.updateSourceSpeed("c", 20);
        channel.updateSourceSpeed("b", 10);
        assertEquals(Arrays.asList("c", "b"), channel.getSourceUrls());
        assertEquals(Arrays.asList(20.0, 10.0), channel.getSpeeds());
    }

    @Test public void menuSelectionSurvivesReorderAndRejectsRemovedUrl() {
        String selected = channel.getSourceUrls().get(1);
        channel.sortSourcesByScores(Arrays.asList(1, 3, 2));
        assertTrue(channel.selectSource(selected));
        assertEquals("b", channel.getCurrentSourceUrl());
        channel.removeSource(selected);
        assertFalse(channel.selectSource(selected));
        assertEquals("c", channel.getCurrentSourceUrl());
    }

    @Test public void sortingKeepsPlayingUrlButDefaultsToFastestWhenIdle() {
        channel.markPlaying(true);
        channel.updateSourceSpeed("b", 50);
        channel.sortSourcesBySpeed();
        assertEquals("a", channel.getCurrentSourceUrl());
        assertEquals(1, channel.getSourceIndex());
        channel.markPlaying(false);
        channel.sortSourcesBySpeed();
        assertEquals("b", channel.getCurrentSourceUrl());
    }
}
