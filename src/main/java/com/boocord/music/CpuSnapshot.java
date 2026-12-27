package com.boocord.music;

import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

record CpuSnapshot(long time, long process, long cgroup, long gcCount, long gcMillis,
                   Map<Long, Long> threads) {
  static CpuSnapshot capture() {
    var os = ManagementFactory.getOperatingSystemMXBean();
    var bean = ManagementFactory.getThreadMXBean();
    Map<Long, Long> times = new HashMap<>();
    if (bean.isThreadCpuTimeSupported() && bean.isThreadCpuTimeEnabled()) {
      for (long id : bean.getAllThreadIds()) {
        long cpu = bean.getThreadCpuTime(id);
        if (cpu >= 0) {
          times.put(id, cpu);
        }
      }
    }
    long count = 0, millis = 0;
    for (var collector : ManagementFactory.getGarbageCollectorMXBeans()) {
      count += Math.max(0, collector.getCollectionCount());
      millis += Math.max(0, collector.getCollectionTime());
    }
    long group = readCgroup();
    long cpu = os instanceof OperatingSystemMXBean extended ? extended.getProcessCpuTime() : -1;
    return new CpuSnapshot(System.nanoTime(), cpu, group, count, millis, times);
  }

  private static long readCgroup() {
    if (!"/".equals(java.io.File.separator)) {
      return -1;
    }
    try {
      Path stats = Path.of("/sys/fs/cgroup/cpu.stat");
      if (Files.isReadable(stats)) {
        for (String line : Files.readAllLines(stats)) {
          if (line.startsWith("usage_usec ")) {
            return Long.parseLong(line.substring(11).strip()) * 1000;
          }
        }
      }
      return Long.parseLong(Files.readString(Path.of("/sys/fs/cgroup/cpuacct/cpuacct.usage")).strip());
    } catch (IOException | SecurityException | NumberFormatException unavailable) {
      return -1;
    }
  }

  double secondsSince(CpuSnapshot start) {
    return (time - start.time) / 1e9;
  }

  private static String percent(long before, long after, long elapsed) {
    return before < 0 || after < before || elapsed <= 0 ? "n/a"
        : String.format(Locale.ROOT, "%.3f%%", (after - before) * 100.0 / elapsed);
  }

  void reportSince(CpuSnapshot start, Consumer<String> log) {
    long elapsed = time - start.time;
    log.accept(String.format(Locale.ROOT, "Window=%.2fs | JVM CPU=%s | cgroup CPU=%s | GC=%d collections, %d ms",
        secondsSince(start), percent(start.process, process, elapsed), percent(start.cgroup, cgroup, elapsed),
        gcCount - start.gcCount, gcMillis - start.gcMillis));
    if (threads.isEmpty() || start.threads.isEmpty()) {
      log.accept("Thread CPU unavailable.");
      return;
    }
    // Only compare threads observed at both endpoints. Native JVM workers are
    // included in process CPU but generally invisible to ThreadMXBean.
    Map<Long, Long> deltas = new HashMap<>();
    threads.forEach((id, cpu) -> {
      Long previous = start.threads.get(id);
      if (previous != null && cpu > previous) {
        deltas.put(id, cpu - previous);
      }
    });
    long sum = deltas.values().stream().mapToLong(Long::longValue).sum();
    log.accept("Java threads=" + threads.size() + " | measured thread CPU=" + percent(0, sum, elapsed)
        + " | top active threads present at both samples:");
    if (deltas.isEmpty()) {
      log.accept("No measurable thread CPU.");
    }
    deltas.entrySet().stream().sorted(Map.Entry.comparingByValue(Comparator.reverseOrder())).limit(8)
        .forEach(entry -> {
          ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(entry.getKey());
          String name = info == null ? "exited" : safeName(info.getThreadName());
          log.accept(String.format(Locale.ROOT, "#%d %s %.2f ms | %s", entry.getKey(),
              percent(0, entry.getValue(), elapsed), entry.getValue() / 1e6, name));
        });
  }

  // HTTP workers can include full request URLs in their thread names.
  static String safeName(String name) {
    if (name.startsWith("OkHttp")) {
      return "OkHttp";
    }
    String cleaned = name.replaceAll("(?i)https?://.*", "[url]").replaceAll("[\\p{Cntrl}]", " ");
    return cleaned.substring(0, Math.min(80, cleaned.length()));
  }
}
