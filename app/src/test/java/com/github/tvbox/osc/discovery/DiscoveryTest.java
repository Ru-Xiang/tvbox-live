package com.github.tvbox.osc.discovery;

import com.github.tvbox.osc.bean.*;
import com.github.tvbox.osc.api.LiveSourceParser;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class DiscoveryTest {
    private static final String SDP = "v=0\r\ns=CCTV1\r\nc=IN IP4 239.1.2.3/64\r\n";
    private static final long NOW = 1700000000000L;

    private static Candidate parse(String text, int flags) {
        byte[] bytes = ("application/sdp\0" + text).getBytes(StandardCharsets.UTF_8);
        byte[] data = new byte[12 + bytes.length];
        data[0] = (byte) flags;
        data[1] = 1;
        System.arraycopy(bytes, 0, data, 12, bytes.length);
        return Sap.parse(data, data.length);
    }

    @Test public void announcementsRespectAuthAndMediaOverride() {
        assertEquals("rtp://239.1.2.3:8000", parse(SDP + "m=video 8000 RTP/AVP 33", 32).url);
        assertEquals("udp://239.9.9.9:5678", parse(SDP
                + "m=video 5678 udp mp2t\nc=IN IP4 239.9.9.9", 32).url);
        assertNotNull(parse(SDP + "m=video 80 RTP/AVP 96\na=rtpmap:96 MP2T/90000", 32));
    }

    @Test public void ignoreUnsupportedSap() {
        String body = SDP + "m=video 8000 RTP/AVP 33";
        for (int flags : new int[]{0, 33, 34, 36, 48}) assertNull(parse(body, flags));
        assertNull(parse(body.replace("239.", "192."), 32));
        assertNull(parse(body.replace("8000", "0"), 32));
        assertNull(parse(body.replace("33", "96"), 32));
        assertNull(parse(body + "\na=source-filter: incl IN IP4 239.1.2.3 10.0.0.1", 32));
        assertNull(Sap.parse(new byte[4], 4));
    }

    @Test public void rejectFakeMediaAndEmbeddedCredentials() {
        assertFalse(Probe.http("http://user:secret@example.com"));
        assertFalse(Probe.http("file:///test"));
        assertTrue(Probe.http("https://example.com/list.m3u"));
        assertFalse(Probe.media("<html>200 OK</html>".getBytes()));
        assertFalse(Probe.media("#EXTM3U\n#EXTINF:-1,TV\nhttp://test".getBytes()));
        assertTrue(Probe.media("#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5,\n1.ts".getBytes()));
        byte[] ts = new byte[564];
        ts[0] = ts[188] = ts[376] = 71;
        assertTrue(Probe.media(ts));
    }

    private Candidate verified() {
        Candidate item = parse(SDP + "m=video 8000 RTP/AVP 33", 32);
        item.seen = item.tested = NOW;
        item.valid = true;
        return item;
    }

    @Test public void overlayRespectsLimitsBlacklistAndDuplicates() {
        List<ChannelGroup> groups = new LiveSourceParser().autoParse("央视,#genre#\nCCTV-1,http://example.com/live");
        LiveChannel channel = groups.get(0).getChannels().get(0);
        Candidate c = verified();
        Candidate.merge(groups, Arrays.asList(c), 1, Collections.emptyMap(), NOW);
        assertEquals(1, channel.getSourceCount());
        Candidate.merge(groups, Arrays.asList(c), 2, Collections.singletonMap(channel.getKey(), Arrays.asList(c.url)), NOW);
        assertEquals(1, channel.getSourceCount());
        Candidate.merge(groups, Arrays.asList(c, c), 0, Collections.emptyMap(), NOW);
        assertEquals(2, channel.getSourceCount());
        assertEquals(1, groups.size());
        assertEquals(2, channel.getSpeeds().size());
    }

    @Test public void extractedRelayNeedsValidationAndKeepsOriginal() {
        String relay = "http://192.168.1.1:4022/rtp/239.9.8.7:5000?token=private";
        List<ChannelGroup> groups = new LiveSourceParser().autoParse("央视,#genre#\nCCTV-1," + relay);
        Candidate c = MulticastHistory.extract("央视", "CCTV-1", relay);
        assertEquals("rtp://239.9.8.7:5000", c.url);
        LiveChannel channel = groups.get(0).getChannels().get(0);
        Candidate.merge(groups, Arrays.asList(c), 5, Collections.emptyMap(), NOW);
        assertEquals(Collections.singletonList(relay), channel.getSourceUrls());
        c.seen = c.tested = NOW;
        c.valid = true;
        c.serviceName = "错误名称";
        Candidate.merge(groups, Arrays.asList(c), 5, Collections.emptyMap(), NOW);
        assertEquals(Arrays.asList(relay, c.url), channel.getSourceUrls());
        assertEquals("CCTV-1", channel.getChannelName());
    }

    @Test public void serviceNameFillsMissingLabelOnly() {
        Candidate c = new Candidate(Sap.ORIGIN, "组播", "-", "udp://239.1.1.1:8000");
        c.seen = c.tested = NOW;
        c.valid = true;
        c.serviceName = "上海新闻";
        List<ChannelGroup> groups = new ArrayList<>();
        Candidate.merge(groups, Arrays.asList(c), 5, Collections.emptyMap(), NOW);
        assertEquals("上海新闻", groups.get(0).getChannels().get(0).getChannelName());
    }

    @Test public void queuesRotateAcrossOriginsAndRetests() {
        Candidate a = new Candidate("a", "g", "a", "http://a");
        Candidate b = new Candidate("a", "g", "b", "http://b");
        Candidate c = new Candidate("b", "g", "c", "http://c");
        Candidate d = verified();
        List<Candidate> input = Arrays.asList(a, b, c, d);
        assertEquals(Arrays.asList(a, c, d, b), Candidate.queue(input, NOW + 86400000L, true));
    }

    @Test public void expiredAndUnverifiedNeverMerge() {
        List<ChannelGroup> groups = new ArrayList<>();
        Candidate item = verified();
        Candidate.merge(groups, Arrays.asList(item), 5, Collections.emptyMap(), NOW + Candidate.TTL + 1);
        item.valid = false;
        Candidate.merge(groups, Arrays.asList(item), 5, Collections.emptyMap(), NOW);
        assertTrue(groups.isEmpty());
        assertFalse(item.due(NOW + 1000, true));
        assertTrue(item.due(NOW + 600000, true));
        assertFalse(item.due(NOW + 600000, false));
    }
}
