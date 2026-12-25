package com.boocord.music;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.boocord.music.audio.PlaybackService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.Test;

class ConsoleDiagnosticsTest {
  @Test
  void calculatesDeltasPerCoreAndIgnoresNewThreads() {
    var before = new CpuSnapshot(1, 100, 0, 3, 10, Map.of(1L, 10L));
    var after = new CpuSnapshot(2_000_000_001L, 80_000_100, 90_000_000, 4, 17,
        Map.of(1L, 60_000_010L, 2L, 700_000_000L));
    List<String> lines = new ArrayList<>();
    after.reportSince(before, lines::add);
    assertTrue(lines.get(0).contains("JVM CPU=4.000% | cgroup CPU=4.500% | GC=1 collections, 7 ms"));
    assertTrue(lines.get(1).contains("measured thread CPU=3.000%"));
    assertEquals(3, lines.size());
    assertEquals("OkHttp", CpuSnapshot.safeName("OkHttp https://example.org/private"));
    assertFalse(CpuSnapshot.safeName("worker https://example.org/private").contains("private"));
  }

  @Test
  void handlesUnavailableCounters() {
    var sample = new CpuSnapshot(1, -1, -1, 0, 0, Map.of());
    List<String> lines = new ArrayList<>();
    sample.reportSince(sample, lines::add);
    assertTrue(lines.get(0).contains("JVM CPU=n/a | cgroup CPU=n/a"));
    assertEquals("Thread CPU unavailable.", lines.get(1));
  }

  @Test
  void consoleMeasuresOnceAndDetachesCounter() throws Exception {
    var jda = mock(JDA.class, RETURNS_DEEP_STUBS);
    var voice = mock(AudioManager.class);
    when(voice.isConnected()).thenReturn(true);
    when(jda.getAudioManagers()).thenReturn(List.of(voice));
    var playback = mock(PlaybackService.class);
    when(playback.restoreSummary()).thenReturn("saved=3 loadsRequested=2 skipped=1 errors=0");
    when(playback.playbackSummary()).thenReturn("playing=1 paused=1 loading=0 idle=0");
    var bytes = new ByteArrayOutputStream();
    var complete = new CountDownLatch(1);
    var output = new PrintStream(bytes, true, StandardCharsets.UTF_8) {
      @Override public void println(String line) {
        super.println(line);
        if (line.endsWith("Measurement complete.")) {
          complete.countDown();
        }
      }
    };
    doAnswer(call -> {
      call.<EventListener>getArgument(0).onEvent(null);
      return null;
    }).when(jda).addEventListener(any(EventListener.class));
    try (var diagnostics = new ConsoleDiagnostics(jda, playback, output)) {
      var input = "ignore me\ndiag status\ndiag 301\ndiag 1\ndiag 10\n";
      diagnostics.start(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), 0);
      assertTrue(complete.await(8, TimeUnit.SECONDS), bytes::toString);
      verify(jda).removeEventListener(any(EventListener.class));
      var log = bytes.toString(StandardCharsets.UTF_8);
      assertTrue(log.contains("already scheduled"));
      assertTrue(log.contains("Usage:"));
      assertTrue(log.contains("voiceConnected=1"));
      assertTrue(log.contains("loadsRequested=2"));
      assertTrue(log.contains("JDA events=1 "));
      assertTrue(log.contains("JVM CPU="));
      assertFalse(log.contains("ignore me"));
    }
  }

  @Test
  void stopInterruptsMeasurementAndRemovesListener() {
    var jda = mock(JDA.class, RETURNS_DEEP_STUBS);
    when(jda.getAudioManagers()).thenReturn(List.of());
    try (var diagnostics = new ConsoleDiagnostics(jda, mock(PlaybackService.class), System.out)) {
      diagnostics.command("diag");
      verify(jda, timeout(5000)).addEventListener(any(EventListener.class));
      diagnostics.command("diag stop");
      verify(jda, timeout(3000)).removeEventListener(any(EventListener.class));
    }
  }
}
