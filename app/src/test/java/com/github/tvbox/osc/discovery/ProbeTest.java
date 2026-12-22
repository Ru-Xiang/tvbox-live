package com.github.tvbox.osc.discovery;

import com.github.tvbox.osc.bean.SpeedTestResult;
import java.net.ServerSocket;
import java.net.Socket;
import java.io.*;
import java.util.Map;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import org.junit.*;
import static org.junit.Assert.*;

public class ProbeTest {
    private ServerSocket server;
    private final Map<String, String> replies = new ConcurrentHashMap<>();
    private final CountDownLatch started = new CountDownLatch(1);
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private String root;
    private Probe probe;

    @Before public void start() throws Exception {
        server = new ServerSocket();
        server.bind(new InetSocketAddress("127.0.0.1", 0));
        root = "http://127.0.0.1:" + server.getLocalPort();
        probe = new Probe(false, root);
        executor.execute(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(4500);
                    BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                    String path = reader.readLine().split(" ")[1];
                    while (!reader.readLine().isEmpty()) { }
                    if ("/slow".equals(path)) {
                        started.countDown();
                        reader.read();
                        continue;
                    }
                    if (!replies.containsKey(path)) {
                        socket.getOutputStream().write("HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".getBytes());
                        continue;
                    }
                    byte[] bytes = replies.get(path).getBytes(StandardCharsets.UTF_8);
                    OutputStream out = socket.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: "
                            + bytes.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(bytes);
                } catch (IOException closed) { return; }
            }
        });
    }

    @After public void stop() throws IOException {
        probe.close();
        server.close();
        executor.shutdownNow();
    }

    @Test public void verifyHttpAndProxy() throws Exception {
        replies.put("/list", "频道,http://example.com/tv");
        replies.put("/error", "<html>login required</html>");
        replies.put("/udp/1.ts", ts());
        replies.put("/udp/239.1.1.1:1234", "#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5,\n1.ts");
        assertEquals("频道,http://example.com/tv", probe.directory(root + "/list", root));
        assertEquals(Probe.Outcome.FAILED, probe.check(root + "/error", root));
        assertEquals(Probe.Outcome.RELAY, probe.check("udp://239.1.1.1:1234", root));
        assertEquals(Probe.Outcome.FAILED, probe.check(root + "/udp/239.1.1.1:1234", "https://example.com"));
    }

    @Test public void regionalCheckFollowsRelativeVariantAndTestsMediaBytes() throws Exception {
        replies.put("/master", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nmedia/live.m3u8");
        replies.put("/media/live.m3u8", "#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5,\n1.ts");
        replies.put("/media/1.ts", "<html>not playable</html>");
        assertFalse(probe.checkStream(root + "/master", root));
        char[] ts = new char[564];
        ts[0] = ts[188] = ts[376] = 'G';
        replies.put("/media/1.ts", new String(ts));
        assertTrue(probe.checkStream(root + "/master", root));
        replies.put("/master", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=900000\n/master");
        assertFalse(probe.checkStream(root + "/master", root));
    }

    private String ts() {
        char[] ts = new char[188 * 400];
        for (int i = 0; i < ts.length; i += 188) ts[i] = 71;
        return new String(ts);
    }

    private SpeedTestResult measure(String path) throws IOException {
        return probe.measure(root + path, root, "直播", 2000, true, 0, 0);
    }

    @Test public void rejectFastHtmlAndBrokenSegments() throws Exception {
        replies.put("/login", "<html>login</html>");
        replies.put("/bad", "#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5,\n/login");
        assertFalse(measure("/login").isAvailable());
        assertFalse(measure("/bad").isAvailable());
        assertEquals(Probe.Outcome.FAILED, probe.check(root + "/bad", root));
        replies.put("/ts", ts());
        replies.put("/partial", "#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5,\n/a\n#EXTINF:5,\n/ts\n#EXTINF:5,\n/b");
        SpeedTestResult result = measure("/partial");
        assertFalse(result.isAvailable());
        assertEquals(3, result.getSamples());
        assertEquals(1, result.getPassed());
    }

    @Test public void recentSegmentsAndPartialPenalty() throws Exception {
        replies.put("/ts", ts());
        replies.put("/live", "#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5,\n/expired\n#EXTINF:5,\n/ts\n#EXTINF:5,\n/b\n#EXTINF:5,\n/ts");
        SpeedTestResult r = measure("/live");
        assertTrue(r.isAvailable());
        assertEquals(2, r.getPassed());
        assertEquals(3, r.getSamples());
        assertTrue(r.getQualityScore() <= 67);
        assertTrue(measure("/ts").isAvailable());
    }

    @Test public void containerHeadersAloneAreNotMedia() {
        byte[] flv = new byte[32];
        flv[0] = 'F'; flv[1] = 'L'; flv[2] = 'V'; flv[3] = 1; flv[8] = 9;
        assertFalse(Probe.media(flv));
        flv[13] = 9; flv[16] = 4;
        assertTrue(Probe.media(flv));
        byte[] mp4 = new byte[48];
        mp4[3] = 16;
        System.arraycopy("styp".getBytes(StandardCharsets.US_ASCII), 0, mp4, 4, 4);
        assertFalse(Probe.media(mp4));
        mp4[19] = 16;
        System.arraycopy("moof".getBytes(StandardCharsets.US_ASCII), 0, mp4, 20, 4);
        assertFalse(Probe.media(mp4));
        mp4[35] = 64;
        System.arraycopy("mdat".getBytes(StandardCharsets.US_ASCII), 0, mp4, 36, 4);
        assertTrue(Probe.media(mp4));
    }

    @Test public void preserveSegmentTimeout() throws Exception {
        replies.put("/list", "#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5,\n/slow");
        assertTrue(probe.measure(root + "/list", root, "直播", 600, true, 0, 0).isTimeoutFailure());
    }

    @Test public void cancelPendingResponseAndRejectLateCalls() throws Exception {
        FutureTask<Probe.Outcome> checking = new FutureTask<>(() -> probe.check(root + "/slow", root));
        new Thread(checking).start();
        assertTrue(started.await(3, TimeUnit.SECONDS));
        probe.close();
        assertEquals(Probe.Outcome.FAILED, checking.get(2, TimeUnit.SECONDS));
        assertEquals(Probe.Outcome.FAILED, probe.check(root + "/slow", root));
    }
}
