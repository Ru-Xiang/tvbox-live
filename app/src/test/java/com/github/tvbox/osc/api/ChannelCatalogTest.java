package com.github.tvbox.osc.api;

import com.github.tvbox.osc.bean.ChannelGroup;
import com.github.tvbox.osc.bean.LiveChannel;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import static org.junit.Assert.*;

public class ChannelCatalogTest {
    private LiveChannel channel(String name, String url) {
        LiveChannel channel = new LiveChannel(name, "测试");
        channel.addSourceUrl(url);
        return channel;
    }

    @Test public void preserveTemplateOrderAcrossGroups() {
        ChannelGroup first = new ChannelGroup("Z");
        first.addChannel(channel("二", "https://two"));
        first.addChannel(channel("一", "https://one"));
        ChannelGroup last = new ChannelGroup("A");
        last.addChannel(channel("三", "https://three"));
        List<ChannelGroup> groups = new ArrayList<>(Arrays.asList(first, last));
        assertEquals(3, ChannelCatalog.prepare(groups));
        assertEquals(1, first.getChannels().get(0).getSortWeight());
        assertEquals(2, first.getChannels().get(1).getSortWeight());
        assertEquals(3, last.getChannels().get(0).getSortWeight());
    }

    @Test public void emptyAndUnplayableCandidatesCannotReplaceCatalog() {
        ChannelGroup empty = new ChannelGroup("空");
        empty.addChannel(channel("一", "https://"));
        empty.addChannel(channel("二", "  "));
        empty.addChannel(channel("三", "bad://source"));
        List<ChannelGroup> groups = new ArrayList<>();
        groups.add(empty);
        assertEquals(0, ChannelCatalog.prepare(groups));
        assertTrue(groups.isEmpty());
        assertEquals(0, ChannelCatalog.prepare(groups));
    }

    @Test public void strictDropBoundaryAndInitialLoad() {
        assertFalse(ChannelCatalog.needsConfirmation(100, 30));
        assertTrue(ChannelCatalog.needsConfirmation(100, 29));
        assertFalse(ChannelCatalog.needsConfirmation(0, 5));
        assertFalse(ChannelCatalog.needsConfirmation(100, 0));
    }

    @Test public void resetFromOriginalAfterBlacklistAndSorting() {
        LiveChannel raw = channel("频道", "https://a");
        raw.addSourceUrl("https://b");
        raw.addSourceUrl("https://c");
        LiveChannel copy = raw.displayCopy();
        copy.pinUrl("https://c");
        copy.updateSourceSpeed("https://b", 100);
        copy.sortSourcesBySpeed();
        assertEquals("https://c", copy.getCurrentSourceUrl());
        copy.removeSource("https://a");
        assertEquals(2, copy.getSourceCount());
        assertEquals(Arrays.asList("https://a", "https://b", "https://c"), raw.displayCopy().getSourceUrls());
        assertEquals(Arrays.asList(0.0, 0.0, 0.0), raw.getSpeeds());
    }
}
