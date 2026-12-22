package com.github.tvbox.osc.player;

import com.github.tvbox.osc.player.MulticastDataSource.Session;

import android.content.Context;
import android.net.Uri;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.upstream.BaseDataSource;
import com.google.android.exoplayer2.upstream.DataSpec;

import java.io.InterruptedIOException;
import java.io.IOException;

/** 锁的生命周期与实际套接字一致，播放和测速各自持有，互不释放对方的锁。 */
public final class NativeLiveDataSource extends BaseDataSource {
    private final Context context;
    private final MulticastScope scope;
    private Uri uri;
    private Session session;

    public NativeLiveDataSource(Context context, MulticastScope scope) {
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
