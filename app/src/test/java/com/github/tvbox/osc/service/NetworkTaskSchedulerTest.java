package com.github.tvbox.osc.service;

import com.github.tvbox.osc.player.MulticastScope;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.*;
import static org.junit.Assert.*;
import static com.github.tvbox.osc.service.NetworkTaskScheduler.State.*;

public class NetworkTaskSchedulerTest {
    private final NetworkTaskScheduler scheduler = new NetworkTaskScheduler();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final MulticastScope owner = new MulticastScope();

    @After public void stop() {
        owner.close();
        pool.shutdownNow();
    }

    @Test public void bufferingCancelsCurrentRequestAndRestartsAfterRecovery() throws Exception {
        CountDownLatch started = new CountDownLatch(1), stopped = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger();
        Future<Integer> task = pool.submit(() -> scheduler.execute(false, owner, scope -> {
            int n = count.incrementAndGet();
            if (n == 1) {
                scope.register(stopped::countDown);
                started.countDown();
                await(stopped);
                throw new IOException("模拟中止请求");
            }
            return n;
        }));
        assertTrue(started.await(2,TimeUnit.SECONDS));
        scheduler.playback(this, BUFFERING);
        assertTrue(stopped.await(2,TimeUnit.SECONDS));
        assertFalse(task.isDone());
        scheduler.playback(this, PLAYING);
        assertEquals(2, task.get(2,TimeUnit.SECONDS).intValue());
    }

    @Test public void cancellationWhileSuspendedDoesNotStartNetwork() throws Exception {
        scheduler.playback(this, BUFFERING);
        Future<Boolean> f = pool.submit(() -> scheduler.execute(true, owner, scope -> true));
        owner.close();
        try { f.get(2,TimeUnit.SECONDS); fail(); }
        catch (ExecutionException e) { assertTrue(e.getCause() instanceof InterruptedIOException); }
    }

    @Test public void playingLimitsAndSingleGroup() throws Exception {
        scheduler.playback(this, STABLE);
        CountDownLatch entered = new CountDownLatch(3), release = new CountDownLatch(1);
        AtomicInteger http = new AtomicInteger(), groups = new AtomicInteger();
        for (int i = 0; i < 6; i++) {
            boolean group = i % 2 == 0;
            pool.submit(() -> scheduler.execute(group, owner, scope -> {
                (group ? groups : http).incrementAndGet();
                entered.countDown();
                await(release);
                return 1;
            }));
        }
        try {
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            assertEquals(2, http.get());
            assertEquals(1, groups.get());
        } finally { release.countDown(); }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try { if (!latch.await(3,TimeUnit.SECONDS)) throw new IOException("超时"); }
        catch (InterruptedException e) { throw new InterruptedIOException(); }
    }
}
