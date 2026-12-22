package com.github.tvbox.osc.discovery;

import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class RegionalCatalogTest {
    private final NetworkProfile network = new NetworkProfile(NetworkProfile.Link.WIFI, false, "上海市", "中国移动");
    private static final long NOW = 1800000000000L;

    private String link(String label, String file) {
        return "- [" + label + "直播源m3u8下载地址](" + RegionalCatalog.BASE + "m3u/" + file + ")\n";
    }

    @Test public void matchExactlyAndEncodeUnicode() {
        String index = link("上海移动","上海移动.m3u") + link("上海电信组播","wrong.m3u")
                + link("江苏移动","wrong2.m3u") + link("上海移动IPTV组播","other.m3u")
                + link("上海移动","上海移动.m3u") + link("上海移动","../escape.m3u")
                + "[上海移动直播源](https://example.com/playlist.m3u)";
        Set<String> urls = RegionalCatalog.find(network, index);
        assertEquals(2, urls.size());
        assertTrue(urls.iterator().next().endsWith("%E4%B8%8A%E6%B5%B7%E7%A7%BB%E5%8A%A8.m3u"));
        assertTrue(urls.contains(RegionalCatalog.BASE + "m3u/other.m3u"));
    }

    @Test public void ignoreUnknownNetworkAndWrongOperator() {
        String index = link("上海联通组播", "a.m3u");
        assertTrue(RegionalCatalog.find(network, index).isEmpty());
        NetworkProfile unknown = new NetworkProfile(NetworkProfile.Link.WIFI, true, "上海", "");
        assertTrue(RegionalCatalog.find(unknown, index).isEmpty());
    }

    @Test public void supplementaryIndexChecksBothFieldsAndTransport() {
        String json = "{\"sources\":[{\"region\":\"上海\",\"isp\":\"移动\",\"url\":\"https://example.org/sh.m3u\"},"
                + "{\"region\":\"上海\",\"isp\":\"电信\",\"url\":\"https://example.org/wrong\"},"
                + "{\"region\":\"上海\",\"isp\":\"移动\",\"url\":\"http://example.org/plain\"}]}";
        assertEquals(Collections.singleton("https://example.org/sh.m3u"), RegionalCatalog.custom(network, json));
    }

    @Test public void distinguishLiveAndGroupWithoutUsingThirdPartyProxy() {
        String list = "#EXTM3U\n#EXTINF:-1 ,CCTV1\nhttps://example.org/tv.m3u8\n"
                + "#EXTINF:-1 ,CCTV1\nhttp://example.org/rtp/239.1.2.3:9000\n"
                + "#EXTINF:-1 ,CCTV1\nrtp://239.1.2.3:9000\n"
                + "#EXTINF:-1 ,CCTV2\nhttp://example.org/rtp/127.0.0.1:9000\n";
        List<Candidate> rows = RegionalCatalog.parse(network, list, NOW);
        assertEquals(2, rows.size());
        assertEquals(RegionalCatalog.LIVE, rows.get(0).origin);
        assertEquals(RegionalCatalog.MULTICAST, rows.get(1).origin);
        assertEquals("rtp://239.1.2.3:9000", rows.get(1).url);
        assertFalse(rows.get(1).valid);
        assertTrue(RegionalCatalog.parse(network, "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,a\nhttps://x/1.ts", NOW).isEmpty());
    }

    @Test public void neverImportOldRegionOrExpiredCache() {
        List<Candidate> old = RegionalCatalog.parse(network, "A,udp://239.1.2.3:9000", NOW);
        Map<String, Candidate> pool = new HashMap<>();
        RegionalCatalog.reconcile(pool, old, Collections.emptyList(), true, "other", NOW);
        assertTrue(pool.isEmpty());
        RegionalCatalog.reconcile(pool, old, Collections.emptyList(), true, network.key(), NOW + Candidate.TTL + 1);
        assertTrue(pool.isEmpty());
        RegionalCatalog.reconcile(pool, old, Collections.emptyList(), true, network.key(), NOW);
        assertEquals(1, pool.size());
    }

    @Test public void rotateAndRemoveWithdrawnAfterSuccessfulRefresh() {
        List<Candidate> old = RegionalCatalog.parse(network, "A,udp://239.1.1.1:9000\nB,udp://239.1.1.2:9000", NOW);
        old.get(0).tested = NOW;
        old.get(0).valid = true;
        List<Candidate> fresh = RegionalCatalog.parse(network, "A,udp://239.1.1.1:9000\nC,udp://239.1.1.3:9000", NOW + 1);
        Map<String, Candidate> pool = new LinkedHashMap<>();
        RegionalCatalog.reconcile(pool, old, fresh, false, network.key(), NOW + 1);
        assertTrue(pool.get(old.get(0).key()).valid);
        assertFalse(pool.containsKey(old.get(1).key()));
        assertEquals("C", RegionalCatalog.queue(pool.values()).get(0).name);
    }
}
