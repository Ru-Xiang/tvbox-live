package com.github.tvbox.osc.discovery;

import com.github.tvbox.osc.player.PlaybackRoute;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;
import static com.github.tvbox.osc.discovery.NetworkProfile.Link;

public class NetworkProfileTest {
    private NetworkProfile lookup(String region, String isp) {
        return NetworkProfile.parse("{\"ret\":200,\"data\":{\"prov\":\"" + region
                + "\",\"isp\":\"" + isp + "\"}}", Link.WIFI);
    }

    @Test public void normalizeProviderAndRegionWithoutChangingLegacyKeys() {
        assertEquals("上海\n移动", lookup("上海市", "中国移动").key());
        assertEquals("广东\n电信", lookup("广东省", "中国电信股份有限公司").key());
        assertEquals("广西\n联通", lookup("广西壮族自治区", "China Unicom").key());
        assertEquals("新疆\n广电", lookup("新疆维吾尔自治区", "中国广电").key());
        assertEquals("山东\n校园网", lookup("山东", "校园网").key());
    }

    @Test public void rejectBadResponsesAndNeverAssumeCarrier() {
        assertNull(NetworkProfile.parse("not-json", Link.WIFI));
        assertNull(NetworkProfile.parse("{\"ret\":403,\"data\":{\"isp\":\"电信\"}}", Link.WIFI));
        assertNull(NetworkProfile.parse("{\"ret\":200}", Link.WIFI));
        assertNull(lookup("未知", "局域网"));
        NetworkProfile partial = lookup("浙江省", "未知");
        assertFalse(partial.complete());
        assertEquals("浙江", partial.region);
        assertEquals("", partial.isp);
    }

    @Test public void useCityOrCountryWhenProvinceMissing() {
        NetworkProfile city = NetworkProfile.parse("{\"ret\":200,\"data\":{\"city\":\"重庆市\",\"isp\":\"移动\"}}", Link.WIFI);
        assertEquals("重庆\n移动", city.key());
        NetworkProfile overseas = NetworkProfile.parse("{\"ret\":200,\"data\":{\"country\":\"日本\",\"isp\":\"Example\"}}", Link.WIFI);
        assertEquals("日本\nExample", overseas.key());
    }

    @Test public void migrateOnlyOriginalDefaultsOrFirstRun() {
        assertTrue(NetworkProfile.autoByDefault("", ""));
        assertTrue(NetworkProfile.autoByDefault("上海", "移动"));
        assertFalse(NetworkProfile.autoByDefault("重庆", "移动"));
        assertFalse(NetworkProfile.autoByDefault("上海", "联通"));
    }

    @Test public void useHttpOnCellularAndVpnOnlyInAutoMode() {
        for (Link link : Link.values()) {
            NetworkProfile auto = new NetworkProfile(link, true, "湖北", "移动");
            assertEquals(link == Link.CELLULAR || link == Link.VPN, auto.preferHttp());
            assertFalse(new NetworkProfile(link, false, "湖北", "移动").preferHttp());
        }
    }

    @Test public void isolateUnidentifiedAndMobileSessionsButKeepHomeHistory() {
        assertNotEquals(lookup("江苏", "").key(), lookup("江苏", "").key());
        NetworkProfile wifi = lookup("江苏省", "电信");
        assertEquals(wifi.key(), new NetworkProfile(Link.ETHERNET, true, "江苏", "电信").key());
        assertNotEquals(wifi.key(), new NetworkProfile(Link.CELLULAR, true, "江苏", "电信").key());
        assertNotEquals(wifi.key(), new NetworkProfile(Link.VPN, true, "江苏", "电信").key());
    }

    @Test public void manualSelectionAndFallbackSurviveRouteChange() {
        String udp = "udp://239.1.1.1:1234", web = "https://example.org/video", proxy = "http://192.168.1.1:4022";
        List<String> sources = Arrays.asList(udp, web);
        Set<String> tried = new HashSet<>();
        assertEquals(web, PlaybackRoute.choose(sources, null, false, true, proxy, tried, s -> false, false, true).url);
        assertEquals(udp, PlaybackRoute.choose(sources, udp, true, true, proxy, tried, s -> false, false, true).url);
        tried.add(web);
        assertEquals("udpxy", PlaybackRoute.choose(sources, null, false, true, proxy, tried, s -> false, false, true).label);
        assertEquals(udp, PlaybackRoute.choose(sources, null, false, true, "", tried, s -> false, false, true).url);
    }
}
