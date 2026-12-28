package com.google.android.as.oss.http.service;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bridge between the Astrea HTTP gRPC service and Ambient Music Mod's local resumable
 * cache, diagnostics, and download logger.
 */
public final class AstreaCacheBridge {

  public interface Handler {
    @Nullable
    File getCompletedCacheFile(@NonNull String url);

    @Nullable
    String getCachedETag(@NonNull String url, @NonNull File file);

    boolean onCacheMiss(@NonNull String url, @NonNull Map<String, List<String>> requestHeaders);

    void onAstreaRequestEvent(
        @NonNull String url,
        @NonNull Map<String, List<String>> requestHeaders,
        int responseCode,
        long bytesTransferred,
        long durationMs,
        boolean servedFromCache,
        @Nullable String note,
        @Nullable Throwable error);
  }

  private static final int MAX_MEMORY_LOGS = 500;
  private static final Deque<String> memoryLogs = new ArrayDeque<>(MAX_MEMORY_LOGS);
  private static final ExecutorService logWriterExecutor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "AstreaLogWriter");
            t.setDaemon(true);
            return t;
          });
  private static final ThreadLocal<SimpleDateFormat> DATE_FORMAT =
      ThreadLocal.withInitial(
          () -> new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US));

  @Nullable private static volatile Handler handler;
  @Nullable private static volatile File logFile;
  private static volatile long lastAstreaRequestTimeMs = 0L;
  @Nullable private static volatile String lastAstreaRequestUrl = null;
  private static final AtomicInteger totalRequestsHandled = new AtomicInteger(0);
  private static final AtomicInteger cacheHitsCount = new AtomicInteger(0);
  private static final AtomicInteger cacheMissesCount = new AtomicInteger(0);

  private AstreaCacheBridge() {}

  public static void setHandler(@Nullable Handler newHandler) {
    handler = newHandler;
  }

  @Nullable
  public static Handler getHandler() {
    return handler;
  }

  public static void setLogFile(@Nullable File file) {
    logFile = file;
  }

  public static long getLastAstreaRequestTimeMs() {
    return lastAstreaRequestTimeMs;
  }

  @Nullable
  public static String getLastAstreaRequestUrl() {
    return lastAstreaRequestUrl;
  }

  public static int getTotalRequestsHandled() {
    return totalRequestsHandled.get();
  }

  public static int getCacheHitsCount() {
    return cacheHitsCount.get();
  }

  public static int getCacheMissesCount() {
    return cacheMissesCount.get();
  }

  public static void recordMetrics(String url, boolean cacheHit, boolean cacheMiss) {
    lastAstreaRequestTimeMs = System.currentTimeMillis();
    lastAstreaRequestUrl = url;
    totalRequestsHandled.incrementAndGet();
    if (cacheHit) {
      cacheHitsCount.incrementAndGet();
    }
    if (cacheMiss) {
      cacheMissesCount.incrementAndGet();
    }
  }

  public static void appendLog(@NonNull String tag, @NonNull String message) {
    String timestamp = DATE_FORMAT.get().format(new Date());
    String line = String.format(Locale.US, "%s [%s] %s", timestamp, tag, message);
    synchronized (memoryLogs) {
      while (memoryLogs.size() >= MAX_MEMORY_LOGS) {
        memoryLogs.removeFirst();
      }
      memoryLogs.addLast(line);
    }
    final File target = logFile;
    if (target != null) {
      logWriterExecutor.execute(
          () -> {
            try {
              File parent = target.getParentFile();
              if (parent != null && !parent.exists() && !parent.mkdirs()) {
                // Best-effort directory creation; FileWriter below will fail if truly unwritable.
              }
              if (target.exists() && target.length() > 2 * 1024 * 1024) {
                File backup = new File(target.getParentFile(), target.getName() + ".old");
                if (backup.exists() && !backup.delete()) {
                  // Ignore failed backup deletion before rename attempt.
                }
                if (!target.renameTo(backup)) {
                  // Rotation failed; continue appending to the existing target file.
                }
              }
              try (PrintWriter out = new PrintWriter(new FileWriter(target, true))) {
                out.println(line);
              }
            } catch (IOException ignored) {
            }
          });
    }
  }

  @NonNull
  public static List<String> getMemoryLogs() {
    synchronized (memoryLogs) {
      return new ArrayList<>(memoryLogs);
    }
  }

  public static void clearLogs() {
    synchronized (memoryLogs) {
      memoryLogs.clear();
    }
    final File target = logFile;
    if (target != null) {
      logWriterExecutor.execute(
          () -> {
            if (target.exists() && !target.delete()) {
              // Best-effort log file deletion.
            }
          });
    }
  }
}
