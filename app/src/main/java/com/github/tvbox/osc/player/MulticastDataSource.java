package com.github.tvbox.osc.player;

import android.content.Context;
import android.net.Uri;
import android.net.wifi.WifiManager;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.upstream.BaseDataSource;
import com.google.android.exoplayer2.upstream.DataSpec;

import java.io.InterruptedIOException;
import java.io.IOException;
import timber.log.Timber;

/** 锁的生命周期与实际套接字一致，播放和测速各自持有，互不释放对方的锁。 */
public final class MulticastDataSource extends BaseDataSource {
    public static final class Session implements MulticastScope.Resource {
        private final MulticastScope scope;
        private boolean closed;
        public final TransportStreamReceiver receiver;
        private WifiManager.MulticastLock lock;

        public Session(Context context, MulticastEndpoint endpoint, MulticastScope scope) throws IOException {
            this.scope = scope;
            if (scope.isClosed()) throw new InterruptedIOException("组播任务已结束");
            try {
                WifiManager wifi = (WifiManager) context.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wifi != null && wifi.isWifiEnabled()) {
                    lock = wifi.createMulticastLock("TVBoxLive:IPTV");
                    lock.acquire();
                }
            } catch (RuntimeException e) {
                Timber.w(e, "无法获取 Wi-Fi 组播锁，尝试直接接收");
            }
            try {
                if (scope.isClosed()) throw new InterruptedIOException("组播任务已结束");
                receiver = new TransportStreamReceiver(endpoint, scope);
            } catch (IOException | RuntimeException e) {
                releaseLock();
                throw e;
            }
            scope.register(this);
        }

        public synchronized boolean hasWifiLock() {
            return lock != null && lock.isHeld();
        }

        private void releaseLock() {
            try {
                if (lock != null && lock.isHeld()) lock.release();
            } catch (RuntimeException e) {
                Timber.w(e, "释放组播锁失败");
            } finally {
                lock = null;
            }
        }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            try {
                receiver.close();
            } finally {
                releaseLock();
                scope.unregister(this);
            }
        }
    }

    private final Context context;
    private final MulticastScope scope;
    private Uri uri;
    private Session session;

    public MulticastDataSource(Context context, MulticastScope scope) {
        super(true);
        this.scope = scope;
        this.context = context.getApplicationContext();
    }

    @Override public long open(DataSpec spec) throws IOException {
        if (session != null) throw new IOException("组播数据源已打开");
        transferInitializing(spec);
        MulticastEndpoint endpoint = MulticastEndpoint.parse(spec.uri.toString());
        if (endpoint == null) throw new IOException("无效的组播地址");
        try {
            session = new Session(context, endpoint, scope);
        } catch (RuntimeException e) {
            throw new IOException("组播连接失败", e);
        }
        uri = spec.uri;
        try {
            transferStarted(spec);
            return C.LENGTH_UNSET;
        } catch (RuntimeException e) {
            session.close();
            session = null;
            uri = null;
            throw e;
        }
    }

    @Override public int read(byte[] target, int start, int size) throws IOException {
        if (scope.isClosed() || session == null) throw new InterruptedIOException("组播接收已停止");
        int count = session.receiver.read(target, start, size);
        if (count > 0) bytesTransferred(count);
        return count;
    }

    @Override public Uri getUri() { return uri; }

    @Override public void close() {
        if (session == null) return;
        session.close();
        session = null;
        uri = null;
        transferEnded();
    }
}
