package com.github.tvbox.osc.player;

import com.github.tvbox.osc.player.PlaybackWindow.End;
import com.github.tvbox.osc.player.PlaybackWindow.Sample;
import org.junit.Test;
import static org.junit.Assert.*;

public class PlaybackWindowTest {
    @Test public void startupIsNotStallingAndRapidSwitchIsNeutral() {
        PlaybackWindow window = new PlaybackWindow(100);
        window.buffering(150);
        assertNull(window.finish(20_000, End.NORMAL));
        window = new PlaybackWindow(0);
        window.playing(500);
        assertNull(window.finish(9000, End.NORMAL));
        assertNull(window.finish(10_000, End.FAILURE));
    }

    @Test public void measuresForegroundAndDebouncesShortOrRepeatedBuffering() {
        PlaybackWindow window = new PlaybackWindow(0);
        window.buffering(100);
        window.playing(3000);
        window.playing(4000);
        window.stopPlaying(6000);
        window.buffering(6000);
        window.playing(6200);
        window.buffering(9200);
        window.buffering(9300);
        window.stopPlaying(9400);
        assertNull(window.checkpoint(10_000));
        window.playing(11_200);
        Sample sample = window.finish(16_200, End.NORMAL);
        assertEquals(3000, sample.startupMs);
        assertEquals(11_000, sample.playingMs);
        assertEquals(1, sample.stalls);
        assertEquals(2000, sample.stalledMs);
        assertTrue(sample.quality() < 50);
    }

    @Test public void checkpointDoesNotRepeatStartupOrCountSuppression() {
        PlaybackWindow window = new PlaybackWindow(0);
        window.playing(4500);
        window.stopPlaying(5500);
        window.playing(25_500);
        Sample first = window.checkpoint(60_000);
        assertEquals(35_500, first.playingMs);
        assertEquals(4500, first.startupMs);
        assertNull(window.checkpoint(61_000));
        Sample second = window.finish(80_000, End.NORMAL);
        assertEquals(-1, second.startupMs);
        assertEquals(20_000, second.playingMs);
        assertTrue(second.quality() > first.quality());
    }

    @Test public void suppressionExcludesStartupAndBufferingTime() {
        PlaybackWindow w = new PlaybackWindow(0);
        w.suppress(200);
        w.resume(10200);
        w.playing(10500);
        w.buffering(22000);
        w.suppress(24000);
        w.suppress(24500);
        w.buffering(25000);
        w.playing(26000);
        w.resume(54000);
        w.playing(54000);
        Sample sample = w.finish(60000, End.NORMAL);
        assertEquals(500, sample.startupMs);
        assertEquals(2000, sample.stalledMs);
        assertEquals(1, sample.stalls);
        assertEquals(17500, sample.playingMs);
    }

    @Test public void tailAfterCheckpointKeepsStallsEvenWhenShort() {
        PlaybackWindow w = new PlaybackWindow(0);
        w.playing(500);
        assertNotNull(w.checkpoint(60000));
        w.buffering(62000);
        Sample tail = w.finish(64000, End.NORMAL);
        assertEquals(2000, tail.playingMs);
        assertEquals(2000, tail.stalledMs);
    }

    @Test public void errorsAndReconnectHaveOneTerminalOutcome() {
        for (End reason : new End[]{End.FAILURE, End.TIMEOUT}) {
            PlaybackWindow window = new PlaybackWindow(0);
            assertEquals(0, window.finish(100, reason).quality(), 0);
            assertNull(window.finish(200, End.NORMAL));
        }
        PlaybackWindow window = new PlaybackWindow(0);
        window.playing(500);
        window.buffering(6000);
        Sample sample = window.finish(14_000, End.RECONNECT);
        assertEquals(8000, sample.stalledMs);
        assertTrue(sample.quality() <= 25);
        assertNull(window.checkpoint(60_000));
    }
}
