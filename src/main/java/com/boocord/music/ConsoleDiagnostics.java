package com.boocord.music;

import com.boocord.music.audio.PlaybackService;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.managers.AudioManager;

final class ConsoleDiagnostics implements AutoCloseable {
  private final JDA jda;
  private final PlaybackService playback;
  private final PrintStream out;
  private Thread worker;
  private volatile boolean closed;

  ConsoleDiagnostics(JDA jda, PlaybackService playback, PrintStream out) {
    this.jda = jda;
    this.playback = playback;
    this.out = out;
  }

  void start(InputStream input, int autoSeconds) {
    log("Ready. Console commands: diag [1-300 seconds], diag status, diag stop");
    if (autoSeconds > 0) {
      begin(autoSeconds, 60);
    }
    Thread reader = new Thread(() -> {
      var console = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
      try {
        String line;
        while (!closed && (line = console.readLine()) != null) {
          command(line);
        }
      } catch (IOException error) {
        log("Console input unavailable.");
      }
    }, "boocord-console");
    reader.setDaemon(true);
    reader.start();
  }

  synchronized void command(String line) {
    String[] args = line.strip().split("\\s+", 3);
    if (closed || !args[0].equalsIgnoreCase("diag")) {
      return;
    }
    if (args.length == 1) {
      begin(60, 0);
    } else if (args.length == 2 && args[1].equalsIgnoreCase("status")) {
      log("Measurement=" + (worker == null ? "inactive" : "scheduled or running"));
      log("Startup restore: " + playback.restoreSummary());
      log(status());
    } else if (args.length == 2 && args[1].equalsIgnoreCase("stop")) {
      if (worker == null) {
        log("No measurement running.");
      } else {
        worker.interrupt();
      }
    } else if (args.length == 2 && args[1].matches("[0-9]{1,3}")
        && Integer.parseInt(args[1]) >= 1 && Integer.parseInt(args[1]) <= 300) {
      begin(Integer.parseInt(args[1]), 0);
    } else {
      log("Usage: diag [1-300 seconds], diag status, diag stop");
    }
  }

  private synchronized void begin(int seconds, int delay) {
    if (closed || worker != null) {
      log("Measurement already scheduled or running. Use diag stop to cancel.");
      return;
    }
    if (delay > 0) {
      log("One measurement scheduled in " + delay + "s.");
    }
    worker = new Thread(() -> {
      try {
        TimeUnit.SECONDS.sleep(delay);
        measure(seconds);
      } catch (InterruptedException cancelled) {
        Thread.currentThread().interrupt();
        log("Measurement cancelled.");
      } catch (RuntimeException error) {
        log("Measurement failed: " + error.getClass().getSimpleName());
      } finally {
        synchronized (this) {
          worker = null;
        }
      }
    }, "boocord-diagnostics");
    worker.setDaemon(true);
    worker.start();
  }

  private void measure(int seconds) throws InterruptedException {
    LongAdder events = new LongAdder();
    EventListener counter = event -> events.increment();
    log("Measuring for " + seconds + "s. 100% CPU = one logical core.");
    log("Java " + Runtime.version() + " | uptime=" + ManagementFactory.getRuntimeMXBean().getUptime() / 1000
        + "s | startup restore: " + playback.restoreSummary());
    log("Start: " + status());
    var start = CpuSnapshot.capture();
    jda.addEventListener(counter);
    try {
      TimeUnit.SECONDS.sleep(seconds);
    } finally {
      jda.removeEventListener(counter);
    }
    var end = CpuSnapshot.capture();
    log("End: " + status());
    log(String.format(Locale.ROOT, "JDA events=%d (%.2f/s)", events.sum(), events.sum() / end.secondsSince(start)));
    end.reportSince(start, this::log);
    log("Measurement complete.");
  }

  private String status() {
    var managers = jda.getAudioManagers();
    long connected = managers.stream().filter(AudioManager::isConnected).count();
    long channels = managers.stream().filter(manager -> manager.getConnectedChannel() != null).count();
    return "gateway=" + jda.getStatus() + " guilds=" + jda.getGuildCache().size()
        + " voiceConnected=" + connected + " voiceChannels=" + channels + " | " + playback.playbackSummary();
  }

  private void log(String message) {
    out.println("[diag] " + message);
  }

  @Override
  public synchronized void close() {
    closed = true;
    if (worker != null) {
      worker.interrupt();
    }
  }
}
