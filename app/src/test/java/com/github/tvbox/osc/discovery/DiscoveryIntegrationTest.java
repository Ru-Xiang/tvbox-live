package com.github.tvbox.osc.discovery;

import com.github.tvbox.osc.bean.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class DiscoveryIntegrationTest {
    private static final long NOW = 864000000L;
    private static final String UDP = "udp://239.3.2.1:1234";
    private Candidate candidate(String name, String url) {
        Candidate row = new Candidate("feed","G",name,url);
        row.valid = true;
        row.tested = row.seen = NOW;
        return row;
    }

    @Test public void discoveryOnlyIsMeasurableWithoutSubscription() {
        List<LiveChannel> rows = Candidate.speedSnapshot(Collections.emptyList(),
                Collections.singletonList(candidate("News",UDP)),Collections.emptyMap(),NOW);
        assertEquals(1,rows.size());
        assertEquals(UDP,rows.get(0).getCurrentSourceUrl());
    }

    @Test public void snapshotIsIndependentAndHonorsBlacklist() {
        ChannelGroup group = new ChannelGroup("G");
        LiveChannel channel = new LiveChannel("News","G");
        channel.addSourceUrl("https://test.example/live");
        channel.setFavorite(true);
        group.addChannelRef(channel);
        Map<String,List<String>> blacklist = Collections.singletonMap(channel.getKey(),Collections.singletonList("https://blocked"));
        LiveChannel copy = Candidate.speedSnapshot(Collections.singletonList(group),
                Arrays.asList(candidate("News",UDP),candidate("News","https://blocked")),blacklist,NOW).get(0);
        assertEquals(2,copy.getSourceCount());
        assertTrue(copy.isFavorite());
        assertTrue(copy.getSourceUrls().contains(UDP));
        copy.removeSource("https://test.example/live");
        assertEquals(1,channel.getSourceCount());
        assertEquals("https://test.example/live",channel.getCurrentSourceUrl());
    }

    @Test public void historyRecoversGroupFromProxyAndMetadata() {
        assertEquals(UDP,MulticastHistory.extract("G","News","http://router:4022/udp/239.3.2.1:1234|User-Agent=TV").url);
        assertEquals(UDP,MulticastHistory.extract("G","News",UDP+"|catchup=append").url);
    }

    @Test public void fullSubscriptionDoesNotDiscardFasterDiscoveryBeforeRanking() {
        ChannelGroup group = new ChannelGroup("G");
        LiveChannel news = new LiveChannel("News","G");
        for (int i=0; i<5; i++) news.addSourceUrl("https://test.example/" + i);
        group.addChannelRef(news);
        Candidate.mergeForRanking(Collections.singletonList(group),
                Collections.singletonList(candidate("News",UDP)), Collections.emptyMap(),NOW);
        assertEquals(6,news.getSourceCount());
        news.sortSourcesByScores(Arrays.asList(10,20,30,40,50,99));
        assertEquals(UDP,news.getSourceUrls().get(0));
    }

}
