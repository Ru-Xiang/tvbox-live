package com.github.tvbox.osc.player;

import java.io.Closeable;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;

/** 每次只加入一个组。一个数据报可承载多个 188 字节 MPEG-TS 包。 */
public final class TransportStreamReceiver implements Closeable {
    public static final int FIRST_PACKET_MS = 3000;
    private final MulticastSocket socket;
    private final byte[] buffer = new byte[65536];
    private final DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
    private int offset;
    private int remaining;
    private boolean received;
    private final MulticastScope scope;
    private final long generation;
    private final String group;

    public TransportStreamReceiver(MulticastEndpoint endpoint) throws IOException {
        this(endpoint, null);
    }

    TransportStreamReceiver(MulticastEndpoint endpoint, MulticastScope scope) throws IOException {
        this.scope = scope;
        this.generation = MulticastCircuit.NETWORK.generation();
        this.group = endpoint.group;
        InetAddress group = InetAddress.getByName(endpoint.group);
        MulticastSocket bound;
        try {
            // Android/Linux 优先绑定组地址，隔离同端口其他频道的报文。
            bound = bind(new InetSocketAddress(group, endpoint.port));
        } catch (BindException unsupported) {
            // 部分系统只允许绑定本机地址，在新套接字上按端口绑定后再入组。
            bound = bind(new InetSocketAddress(endpoint.port));
        }
        socket = bound;
        try {
            socket.joinGroup(group);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    private static MulticastSocket bind(InetSocketAddress address) throws IOException {
        MulticastSocket socket = new MulticastSocket(null);
        try {
            socket.setReuseAddress(true);
            socket.bind(address);
            return socket;
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** 消费完整数据报后再接收下一包，兼容 ExoPlayer 的小缓冲区读取。 */
    public int read(byte[] target, int start, int size) throws IOException {
        if (size == 0) return 0;
        if (remaining == 0) receive(received ? 8000 : FIRST_PACKET_MS);
        int n = Math.min(size, remaining);
        System.arraycopy(buffer, offset, target, start, n);
        offset += n;
        remaining -= n;
        return n;
    }

    /** 仅诊断/发现时解析，播放的热路径不分配节目表对象。 */
    public void sample(ProgramInfo info) {
        info.accept(buffer, offset, remaining);
    }

    /** 超时按有效 TS 报文计算，持续收到坏包也不能无限等待。 */
    public int receive(int timeoutMs) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("组播接收已停止");
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                if (!received) report(false);
                throw new SocketTimeoutException("组播未收到有效 MPEG-TS 包");
            }
            socket.setSoTimeout((int) Math.max(1, Math.min(250, TimeUnit.NANOSECONDS.toMillis(left))));
            packet.setLength(buffer.length);
            try {
                socket.receive(packet);
            } catch (SocketTimeoutException timeout) {
                continue;
            }
            int length = packet.getLength();
            int pos = payloadOffset(buffer, length);
            if (pos < 0) continue;
            offset = pos;
            remaining = payloadEnd(buffer, length) - pos;
            if (!received) report(true);
            received = true;
            return remaining;
        }
    }

    private void report(boolean success) {
        if (scope != null && !scope.isClosed() && !socket.isClosed()) {
            MulticastCircuit.NETWORK.report(generation, group, success, android.os.SystemClock.elapsedRealtime());
        }
    }

    /** 原始 TS 或 RTP v2 承载的 TS。跳过 CSRC、扩展头及尾部填充。 */
    static int payloadOffset(byte[] bytes, int length) {
        if (length < 188 || length > bytes.length) return -1;
        int pos = 0;
        if ((bytes[0] & 0xc0) == 0x80) {
            pos = 12 + 4 * (bytes[0] & 15);
            if ((bytes[0] & 0x10) != 0) {
                if (pos + 4 > length) return -1;
                int words = ((bytes[pos + 2] & 255) << 8) | (bytes[pos + 3] & 255);
                pos += 4 + 4 * words;
            }
        }
        int end = payloadEnd(bytes, length);
        if (end <= pos || (end - pos) % 188 != 0) return -1;
        for (int i = pos; i < end; i += 188) {
            if (bytes[i] != 0x47) return -1;
        }
        return pos;
    }

    static int payloadEnd(byte[] bytes, int length) {
        if ((bytes[0] & 0xe0) != 0xa0) return length;
        int padding = bytes[length - 1] & 255;
        return padding == 0 ? -1 : length - padding;
    }

    @Override public void close() {
        socket.close(); // 关闭套接字同时退出组播组
    }
}
