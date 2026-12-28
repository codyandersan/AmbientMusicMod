/*
 * Copyright 2021 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.as.oss.http.service;

import static com.google.android.as.oss.grpc.ContextKeys.WRITEABLE_FILE_CONTEXT_KEY;

import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.google.android.as.oss.common.ExecutorAnnotations.IoExecutorQualifier;
import com.google.android.as.oss.common.config.ConfigReader;
import com.google.android.as.oss.grpc.GrpcStatusProto;
import com.google.android.as.oss.http.api.proto.HttpDownloadRequest;
import com.google.android.as.oss.http.api.proto.HttpDownloadResponse;
import com.google.android.as.oss.http.api.proto.HttpProperty;
import com.google.android.as.oss.http.api.proto.HttpServiceGrpc;
import com.google.android.as.oss.http.api.proto.ResponseBodyChunk;
import com.google.android.as.oss.http.api.proto.ResponseHeaders;
import com.google.android.as.oss.http.api.proto.UnrecognizedUrlException;
import com.google.android.as.oss.http.config.PcsHttpConfig;
import com.google.android.as.oss.networkusage.db.ConnectionDetails;
import com.google.android.as.oss.networkusage.db.ConnectionDetails.ConnectionType;
import com.google.android.as.oss.networkusage.db.NetworkUsageEntity;
import com.google.android.as.oss.networkusage.db.NetworkUsageLogRepository;
import com.google.android.as.oss.networkusage.db.NetworkUsageLogUtils;
import com.google.android.as.oss.networkusage.db.Status;
import com.google.android.as.oss.networkusage.ui.content.UnrecognizedNetworkRequestException;
import com.google.common.collect.ImmutableSet;
import com.google.common.flogger.GoogleLogger;
import com.google.protobuf.ByteString;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.inject.Inject;

import io.grpc.Status.Code;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Bindable Service that handles HTTP requests to Private Compute Services. */
public class HttpGrpcBindableService extends HttpServiceGrpc.HttpServiceImplBase {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();
  private static final String LOG_TAG = "AstreaHttp";

  @VisibleForTesting static final int BUFFER_LENGTH = 8_192;
  private static final int MAX_REDIRECTS = 5;
  private static final long THROTTLE_INTERVAL_BYTES = 16_000_000L;

  private static final Set<String> ALLOWED_HOSTS =
      ImmutableSet.of(
          "storage.googleapis.com",
          "dl.google.com",
          "www.gstatic.com",
          "gstatic.com",
          "raw.githubusercontent.com",
          "api.github.com",
          "github.com",
          "objects.githubusercontent.com");

  private static final Pattern RANGE_HEADER_PATTERN =
      Pattern.compile("bytes=(\\d+)-(\\d*)");

  private final OkHttpClient client;
  private final Executor executor;
  private final NetworkUsageLogRepository networkUsageLogRepository;
  private final ConfigReader<PcsHttpConfig> configReader;

  @Inject
  HttpGrpcBindableService(
      OkHttpClient client,
      @IoExecutorQualifier Executor ioExecutor,
      NetworkUsageLogRepository networkUsageLogRepository,
      ConfigReader<PcsHttpConfig> httpConfigReader) {
    this.client = client;
    this.executor = ioExecutor;
    this.networkUsageLogRepository = networkUsageLogRepository;
    this.configReader = httpConfigReader;
  }

  @Override
  public void download(
      HttpDownloadRequest request, StreamObserver<HttpDownloadResponse> responseObserver) {
    final long startTimeMs = SystemClock.elapsedRealtime();
    final String url = request.getUrl() != null ? request.getUrl() : "";
    final Map<String, List<String>> reqHeadersMap = extractRequestHeaders(request);
    final String headersSummary = formatHeadersForLog(reqHeadersMap);

    final ParcelFileDescriptor pfdSnapshot = WRITEABLE_FILE_CONTEXT_KEY.get();
    String initMsg =
        String.format(
            Locale.US,
            "REQUEST url=%s pfd=%s headers=%s",
            url,
            (pfdSnapshot != null ? "present" : "null"),
            headersSummary);
    Log.i(LOG_TAG, initMsg);
    AstreaCacheBridge.appendLog(LOG_TAG, initMsg);
    logger.atInfo().log("Downloading requested for URL '%s' (headers: %s)", url, headersSummary);

    // Snapshot config so we use consistent values for a single request.
    PcsHttpConfig config = configReader.getConfig();

    // To suppress exceptions in onNext/onError and abort active work if the observer is cancelled.
    final AtomicBoolean isCancelled = new AtomicBoolean(false);
    final AtomicReference<Call> activeCallRef = new AtomicReference<>();
    final AtomicReference<HttpGrpcStreamHandler> activeStreamHandlerRef = new AtomicReference<>();
    if (responseObserver instanceof ServerCallStreamObserver) {
      ((ServerCallStreamObserver<HttpDownloadResponse>) responseObserver)
          .setOnCancelHandler(
              () -> {
                isCancelled.set(true);
                Call activeCall = activeCallRef.get();
                if (activeCall != null) {
                  activeCall.cancel();
                }
                HttpGrpcStreamHandler handler = activeStreamHandlerRef.get();
                if (handler != null) {
                  handler.cancel();
                }
              });
    }

    // 1. Validate HTTPS-only and allowed hosts
    if (!isValidHttpsUrl(url)) {
      String errMsg = String.format(Locale.US, "Rejecting non-HTTPS URL: '%s'", url);
      Log.w(LOG_TAG, errMsg);
      AstreaCacheBridge.appendLog(LOG_TAG, errMsg);
      IllegalArgumentException ex = new IllegalArgumentException(errMsg);
      notifyBridgeEvent(url, reqHeadersMap, -1, 0L, startTimeMs, false, "non_https_rejected", ex);
      closePfdQuietly(pfdSnapshot);
      safeOnError(
          responseObserver,
          io.grpc.Status.INVALID_ARGUMENT.withDescription(errMsg).asRuntimeException());
      return;
    }

    if (!isAllowedHost(url)) {
      String errMsg = String.format(Locale.US, "Rejecting disallowed host for URL: '%s'", url);
      Log.w(LOG_TAG, errMsg);
      AstreaCacheBridge.appendLog(LOG_TAG, errMsg);
      IllegalArgumentException ex = new IllegalArgumentException(errMsg);
      notifyBridgeEvent(url, reqHeadersMap, -1, 0L, startTimeMs, false, "host_rejected", ex);
      closePfdQuietly(pfdSnapshot);
      safeOnError(
          responseObserver,
          io.grpc.Status.PERMISSION_DENIED.withDescription(errMsg).asRuntimeException());
      return;
    }

    // 2. Check AMM local cache first (Phase 2)
    AstreaCacheBridge.Handler bridgeHandler = AstreaCacheBridge.getHandler();
    if (bridgeHandler != null) {
      File cachedFile = bridgeHandler.getCompletedCacheFile(url);
      if (cachedFile != null && cachedFile.exists() && cachedFile.isFile() && cachedFile.length() > 0) {
        AstreaCacheBridge.recordMetrics(url, true, false);
        String cachedETag = null;
        try {
          cachedETag = bridgeHandler.getCachedETag(url, cachedFile);
        } catch (Exception e) {
          Log.w(LOG_TAG, "Failed to get cached ETag for URL '" + url + "'", e);
        }
        serveFromLocalCache(
            request,
            url,
            reqHeadersMap,
            cachedFile,
            cachedETag,
            config,
            pfdSnapshot,
            responseObserver,
            isCancelled,
            startTimeMs);
        return;
      }

      // Check if this is a pack download that AMM should download in the background
      if (bridgeHandler.onCacheMiss(url, reqHeadersMap)) {
        AstreaCacheBridge.recordMetrics(url, false, true);
        closePfdQuietly(pfdSnapshot);
        long elapsed = SystemClock.elapsedRealtime() - startTimeMs;
        String missMsg =
            String.format(
                Locale.US,
                "CACHE MISS url=%s -> queued in AMM background downloader, returning UNAVAILABLE (%dms)",
                url,
                elapsed);
        Log.i(LOG_TAG, missMsg);
        AstreaCacheBridge.appendLog(LOG_TAG, missMsg);
        notifyBridgeEvent(
            url, reqHeadersMap, 503, 0L, startTimeMs, false, "cache_miss_queued", null);
        safeOnError(
            responseObserver,
            io.grpc.Status.UNAVAILABLE
                .withDescription("Pack queued in AMM local cache downloader; retry shortly")
                .asRuntimeException());
        return;
      }
    }

    AstreaCacheBridge.recordMetrics(url, false, false);

    // Log Unrecognized requests
    if (!networkUsageLogRepository.isKnownConnection(ConnectionType.HTTP, url)) {
      logger.atInfo().log("Network usage log unrecognised HTTPS request for %s", url);
    }

    if (networkUsageLogRepository.shouldRejectRequest(ConnectionType.HTTP, url)) {
      UnrecognizedNetworkRequestException exception =
          UnrecognizedNetworkRequestException.forUrl(url);
      logger.atWarning().withCause(exception).log("Rejected unknown HTTPS request to PCS");
      notifyBridgeEvent(
          url, reqHeadersMap, 400, 0L, startTimeMs, false, "network_usage_rejected", exception);
      closePfdQuietly(pfdSnapshot);

      com.google.rpc.Status statusProto =
          com.google.rpc.Status.newBuilder()
              .setCode(Code.INVALID_ARGUMENT.value())
              .setMessage(exception.getMessage())
              .addDetails(
                  GrpcStatusProto.packIntoAny(
                      UnrecognizedUrlException.newBuilder().setUrl(url).build()))
              .build();
      safeOnError(responseObserver, GrpcStatusProto.toStatusRuntimeException(statusProto));
      return;
    }

    final OkHttpClient noRedirectClient =
        client.newBuilder().followRedirects(false).followSslRedirects(false).build();

    executor.execute(
        () -> {
          Response response = null;
          InputStream bodyStream = null;
          boolean pfdTransferred = false;
          boolean streamTransferred = false;
          long totalBytesRead = 0L;
          int responseCode = -1;

          try {
            if (isCallCancelled(responseObserver, isCancelled)) {
              logCallCancelledByClient(
                  null,
                  networkUsageLogRepository,
                  request,
                  reqHeadersMap,
                  responseCode,
                  startTimeMs,
                  0L);
              return;
            }

            response =
                executeWithValidatedRedirects(
                    noRedirectClient, request, url, activeCallRef, responseObserver, isCancelled);
            if (response == null) {
              // Cancelled before or during redirect loop.
              logCallCancelledByClient(
                  null,
                  networkUsageLogRepository,
                  request,
                  reqHeadersMap,
                  responseCode,
                  startTimeMs,
                  0L);
              return;
            }

            if (isCallCancelled(responseObserver, isCancelled)) {
              logCallCancelledByClient(
                  null,
                  networkUsageLogRepository,
                  request,
                  reqHeadersMap,
                  response.code(),
                  startTimeMs,
                  0L);
              return;
            }

            responseCode = response.code();
            ResponseHeaders.Builder responseHeaders =
                ResponseHeaders.newBuilder().setResponseCode(responseCode);
            for (String name : response.headers().names()) {
              responseHeaders.addHeader(
                  HttpProperty.newBuilder()
                      .setKey(name)
                      .addAllValue(response.headers().values(name))
                      .build());
            }

            String hdrLog =
                String.format(
                    Locale.US,
                    "RESPONSE HEADERS url=%s code=%d contentLength=%s contentType=%s",
                    url,
                    responseCode,
                    response.header("Content-Length", "unknown"),
                    response.header("Content-Type", "unknown"));
            Log.i(LOG_TAG, hdrLog);
            AstreaCacheBridge.appendLog(LOG_TAG, hdrLog);
            logger.atInfo().log(
                "Responding with header information for URL '%s' (code %d)", url, responseCode);
            responseObserver.onNext(
                HttpDownloadResponse.newBuilder().setResponseHeaders(responseHeaders).build());

            ResponseBody body = response.body();
            if (body == null) {
              long duration = SystemClock.elapsedRealtime() - startTimeMs;
              String emptyLog =
                  String.format(
                      Locale.US,
                      "EMPTY BODY COMPLETE url=%s code=%d duration=%dms",
                      url,
                      responseCode,
                      duration);
              Log.i(LOG_TAG, emptyLog);
              AstreaCacheBridge.appendLog(LOG_TAG, emptyLog);
              notifyBridgeEvent(
                  url, reqHeadersMap, responseCode, 0L, startTimeMs, false, "empty_body", null);
              safeOnCompleted(responseObserver);
              insertNetworkUsageLogRow(networkUsageLogRepository, request, Status.SUCCEEDED, 0L);
              return;
            }

            final ParcelFileDescriptor pfd = config.writeToPfd() ? pfdSnapshot : null;
            if (!config.writeToPfd()) {
              closePfdQuietly(pfdSnapshot);
              pfdTransferred = true;
            }

            if (config.onReadyHandlerEnabled()
                && pfd == null
                && responseObserver instanceof ServerCallStreamObserver) {
              ServerCallStreamObserver<HttpDownloadResponse> serverStreamObserver =
                  (ServerCallStreamObserver<HttpDownloadResponse>) responseObserver;

              HttpGrpcStreamHandler onReadyHandler =
                  new HttpGrpcStreamHandler(
                      request,
                      reqHeadersMap,
                      responseCode,
                      startTimeMs,
                      serverStreamObserver,
                      response,
                      body.byteStream(),
                      config.ipcStreamingThrottleMs(),
                      executor,
                      networkUsageLogRepository);
              activeStreamHandlerRef.set(onReadyHandler);
              streamTransferred = true;
              serverStreamObserver.setOnReadyHandler(onReadyHandler);
              if (isCallCancelled(responseObserver, isCancelled)) {
                onReadyHandler.cancel();
                logCallCancelledByClient(
                    null,
                    networkUsageLogRepository,
                    request,
                    reqHeadersMap,
                    responseCode,
                    startTimeMs,
                    0L);
                return;
              }
              // First call is required to be manual as per GRPC docs.
              onReadyHandler.run();
              return;
            }

            bodyStream = body.byteStream();
            OutputStream os = null;
            if (pfd != null) {
              os = new ParcelFileDescriptor.AutoCloseOutputStream(pfd);
              pfdTransferred = true;
            }
            try (OutputStream out = os) {
              byte[] buffer = new byte[BUFFER_LENGTH];

              while (true) {
                if (isCallCancelled(responseObserver, isCancelled)) {
                  logCallCancelledByClient(
                      null,
                      networkUsageLogRepository,
                      request,
                      reqHeadersMap,
                      responseCode,
                      startTimeMs,
                      totalBytesRead);
                  return;
                }
                int bytesRead = bodyStream.read(buffer);
                if (bytesRead == -1) {
                  break;
                }

                if (bytesRead > 0) {
                  totalBytesRead += bytesRead;
                  if (out != null) {
                    out.write(buffer, 0, bytesRead);
                  } else {
                    responseObserver.onNext(
                        HttpDownloadResponse.newBuilder()
                            .setResponseBodyChunk(
                                ResponseBodyChunk.newBuilder()
                                    .setResponseBytes(ByteString.copyFrom(buffer, 0, bytesRead))
                                    .build())
                            .build());
                  }
                }
              }

              if (out != null) {
                out.flush();
              }

              long duration = SystemClock.elapsedRealtime() - startTimeMs;
              String doneLog =
                  String.format(
                      Locale.US,
                      "[pfd-write] DOWNLOAD COMPLETE url=%s code=%d bytes=%d duration=%dms",
                      url,
                      responseCode,
                      totalBytesRead,
                      duration);
              Log.i(LOG_TAG, doneLog);
              AstreaCacheBridge.appendLog(LOG_TAG, doneLog);
              logger.atInfo().log(
                  "[pfd-write] DOWNLOAD COMPLETE: Downloaded %d bytes from URL [%s] in %d ms.",
                  totalBytesRead, url, duration);
              notifyBridgeEvent(
                  url,
                  reqHeadersMap,
                  responseCode,
                  totalBytesRead,
                  startTimeMs,
                  false,
                  "network_stream_complete",
                  null);
              safeOnCompleted(responseObserver);
              insertNetworkUsageLogRow(
                  networkUsageLogRepository, request, Status.SUCCEEDED, totalBytesRead);
            }
          } catch (RedirectRejectedException e) {
            String errMsg = e.getMessage() != null ? e.getMessage() : "Redirect rejected";
            Log.w(LOG_TAG, errMsg);
            AstreaCacheBridge.appendLog(LOG_TAG, errMsg);
            notifyBridgeEvent(
                url, reqHeadersMap, -1, totalBytesRead, startTimeMs, false, "redirect_rejected", e);
            safeOnError(
                responseObserver, e.status.withDescription(errMsg).withCause(e).asRuntimeException());
            insertNetworkUsageLogRow(
                networkUsageLogRepository, request, Status.FAILED, totalBytesRead);
          } catch (IOException e) {
            if (isCallCancelled(responseObserver, isCancelled)) {
              logCallCancelledByClient(
                  e,
                  networkUsageLogRepository,
                  request,
                  reqHeadersMap,
                  responseCode,
                  startTimeMs,
                  totalBytesRead);
            } else if (responseCode < 0) {
              long duration = SystemClock.elapsedRealtime() - startTimeMs;
              String errLog =
                  String.format(
                      Locale.US,
                      "HTTP ERROR url=%s duration=%dms error=%s: %s",
                      url,
                      duration,
                      e.getClass().getSimpleName(),
                      e.getMessage());
              Log.e(LOG_TAG, errLog, e);
              AstreaCacheBridge.appendLog(LOG_TAG, errLog);
              notifyBridgeEvent(
                  url, reqHeadersMap, -1, 0L, startTimeMs, false, "network_io_error", e);
              safeOnError(
                  responseObserver,
                  io.grpc.Status.UNAVAILABLE
                      .withDescription(e.getClass().getSimpleName() + ": " + e.getMessage())
                      .withCause(e)
                      .asRuntimeException());
              insertNetworkUsageLogRow(networkUsageLogRepository, request, Status.FAILED, 0L);
            } else {
              long duration = SystemClock.elapsedRealtime() - startTimeMs;
              String errLog =
                  String.format(
                      Locale.US,
                      "[pfd-write] IO ERROR url=%s code=%d bytesSoFar=%d duration=%dms error=%s: %s",
                      url,
                      responseCode,
                      totalBytesRead,
                      duration,
                      e.getClass().getSimpleName(),
                      e.getMessage());
              Log.w(LOG_TAG, errLog, e);
              AstreaCacheBridge.appendLog(LOG_TAG, errLog);
              logger.atWarning().withCause(e).log(
                  "Failed performing IO operation while handling URL '%s'", url);
              notifyBridgeEvent(
                  url,
                  reqHeadersMap,
                  responseCode,
                  totalBytesRead,
                  startTimeMs,
                  false,
                  "stream_io_error",
                  e);
              safeOnError(
                  responseObserver,
                  io.grpc.Status.UNAVAILABLE
                      .withDescription(e.getClass().getSimpleName() + ": " + e.getMessage())
                      .withCause(e)
                      .asRuntimeException());
              insertNetworkUsageLogRow(
                  networkUsageLogRepository, request, Status.FAILED, totalBytesRead);
            }
          } catch (StatusRuntimeException e) {
            if (isCallCancelled(responseObserver, isCancelled)) {
              logCallCancelledByClient(
                  e,
                  networkUsageLogRepository,
                  request,
                  reqHeadersMap,
                  responseCode,
                  startTimeMs,
                  totalBytesRead);
            } else {
              notifyBridgeEvent(
                  url,
                  reqHeadersMap,
                  responseCode,
                  totalBytesRead,
                  startTimeMs,
                  false,
                  "grpc_status_exception",
                  e);
              safeOnError(responseObserver, e);
              insertNetworkUsageLogRow(
                  networkUsageLogRepository, request, Status.FAILED, totalBytesRead);
            }
          } catch (RuntimeException e) {
            if (isCallCancelled(responseObserver, isCancelled)) {
              logCallCancelledByClient(
                  e,
                  networkUsageLogRepository,
                  request,
                  reqHeadersMap,
                  responseCode,
                  startTimeMs,
                  totalBytesRead);
            } else {
              notifyBridgeEvent(
                  url,
                  reqHeadersMap,
                  responseCode,
                  totalBytesRead,
                  startTimeMs,
                  false,
                  "unexpected_runtime_error",
                  e);
              safeOnError(
                  responseObserver,
                  io.grpc.Status.INTERNAL
                      .withDescription(e.getClass().getSimpleName() + ": " + e.getMessage())
                      .withCause(e)
                      .asRuntimeException());
              insertNetworkUsageLogRow(
                  networkUsageLogRepository, request, Status.FAILED, totalBytesRead);
            }
          } finally {
            activeCallRef.set(null);
            if (!streamTransferred) {
              closeQuietly(bodyStream);
              closeQuietly(response);
            }
            if (!pfdTransferred) {
              closePfdQuietly(pfdSnapshot);
            }
          }
        });
  }

  /**
   * Streams a verified file from AMM's local cache into PAM's ParcelFileDescriptor (or gRPC chunks),
   * honouring HTTP Range requests (returning 206 Partial Content + Content-Range) or 200 OK.
   */
  @VisibleForTesting
  void serveFromLocalCache(
      HttpDownloadRequest request,
      String url,
      Map<String, List<String>> reqHeadersMap,
      File cachedFile,
      @Nullable String cachedETag,
      PcsHttpConfig config,
      @Nullable ParcelFileDescriptor pfdSnapshot,
      StreamObserver<HttpDownloadResponse> responseObserver,
      AtomicBoolean isCancelled,
      long startTimeMs) {
    final long fileLength = cachedFile.length();
    final String etag =
        (cachedETag != null && !cachedETag.isEmpty())
            ? cachedETag
            : ("\"" + fileLength + "-" + cachedFile.lastModified() + "\"");
    final String contentType =
        url.endsWith(".json") ? "application/json" : "application/octet-stream";

    // Check Range header (case-insensitive)
    String rangeHeader = getFirstHeaderIgnoreCase(reqHeadersMap, "Range");
    String ifRangeHeader = getFirstHeaderIgnoreCase(reqHeadersMap, "If-Range");
    long startOffset = 0L;
    long endOffset = fileLength - 1L;
    boolean isPartial = false;

    if (rangeHeader != null && !rangeHeader.isEmpty()) {
      boolean ifRangeMatches =
          (ifRangeHeader == null || ifRangeHeader.isEmpty() || ifRangeHeader.equals(etag));
      if (ifRangeMatches) {
        long[] parsedRange = parseRangeHeader(rangeHeader, fileLength);
        if (parsedRange != null) {
          startOffset = parsedRange[0];
          endOffset = parsedRange[1];
          isPartial = true;
        } else {
          closePfdQuietly(pfdSnapshot);
          ResponseHeaders rangeNotSatisfiableHeaders =
              ResponseHeaders.newBuilder()
                  .setResponseCode(416)
                  .addHeader(
                      HttpProperty.newBuilder()
                          .setKey("Content-Length")
                          .addValue("0")
                          .build())
                  .addHeader(
                      HttpProperty.newBuilder()
                          .setKey("Content-Type")
                          .addValue(contentType)
                          .build())
                  .addHeader(
                      HttpProperty.newBuilder()
                          .setKey("Accept-Ranges")
                          .addValue("bytes")
                          .build())
                  .addHeader(
                      HttpProperty.newBuilder()
                          .setKey("ETag")
                          .addValue(etag)
                          .build())
                  .addHeader(
                      HttpProperty.newBuilder()
                          .setKey("Content-Range")
                          .addValue(String.format(Locale.US, "bytes */%d", fileLength))
                          .build())
                  .build();
          String msg416 =
              String.format(
                  Locale.US,
                  "CACHE HIT 416 url=%s range='%s' fileLength=%d",
                  url,
                  rangeHeader,
                  fileLength);
          Log.w(LOG_TAG, msg416);
          AstreaCacheBridge.appendLog(LOG_TAG, msg416);
          notifyBridgeEvent(
              url, reqHeadersMap, 416, 0L, startTimeMs, true, "range_not_satisfiable", null);
          try {
            responseObserver.onNext(
                HttpDownloadResponse.newBuilder()
                    .setResponseHeaders(rangeNotSatisfiableHeaders)
                    .build());
          } catch (IllegalStateException ignored) {
          }
          safeOnCompleted(responseObserver);
          insertNetworkUsageLogRow(networkUsageLogRepository, request, Status.SUCCEEDED, 0L);
          return;
        }
      }
    }

    final long contentLength = (fileLength == 0) ? 0 : (endOffset - startOffset + 1L);
    final int statusCode = isPartial ? 206 : 200;

    // Open and seek the cache file BEFORE sending 200/206 response headers.
    final RandomAccessFile openedRaf;
    try {
      openedRaf = new RandomAccessFile(cachedFile, "r");
      if (startOffset > 0) {
        openedRaf.seek(startOffset);
      }
    } catch (IOException e) {
      closePfdQuietly(pfdSnapshot);
      long duration = SystemClock.elapsedRealtime() - startTimeMs;
      String errMsg =
          String.format(
              Locale.US,
              "CACHE HIT OPEN ERROR url=%s duration=%dms error=%s: %s",
              url,
              duration,
              e.getClass().getSimpleName(),
              e.getMessage());
      Log.e(LOG_TAG, errMsg, e);
      AstreaCacheBridge.appendLog(LOG_TAG, errMsg);
      notifyBridgeEvent(
          url, reqHeadersMap, -1, 0L, startTimeMs, true, "cache_open_error", e);
      safeOnError(
          responseObserver,
          io.grpc.Status.INTERNAL
              .withDescription("Cache file open failed: " + e.getMessage())
              .withCause(e)
              .asRuntimeException());
      insertNetworkUsageLogRow(networkUsageLogRepository, request, Status.FAILED, 0L);
      return;
    }

    ResponseHeaders.Builder headersBuilder =
        ResponseHeaders.newBuilder()
            .setResponseCode(statusCode)
            .addHeader(
                HttpProperty.newBuilder()
                    .setKey("Content-Length")
                    .addValue(String.valueOf(contentLength))
                    .build())
            .addHeader(
                HttpProperty.newBuilder()
                    .setKey("Content-Type")
                    .addValue(contentType)
                    .build())
            .addHeader(
                HttpProperty.newBuilder()
                    .setKey("Accept-Ranges")
                    .addValue("bytes")
                    .build())
            .addHeader(
                HttpProperty.newBuilder()
                    .setKey("ETag")
                    .addValue(etag)
                    .build());

    if (isPartial) {
      headersBuilder.addHeader(
          HttpProperty.newBuilder()
              .setKey("Content-Range")
              .addValue(
                  String.format(
                      Locale.US, "bytes %d-%d/%d", startOffset, endOffset, fileLength))
              .build());
    }

    final ParcelFileDescriptor pfd = config.writeToPfd() ? pfdSnapshot : null;
    if (!config.writeToPfd()) {
      closePfdQuietly(pfdSnapshot);
    }

    try {
      responseObserver.onNext(
          HttpDownloadResponse.newBuilder().setResponseHeaders(headersBuilder.build()).build());
    } catch (RuntimeException e) {
      closeQuietly(openedRaf);
      closePfdQuietly(pfd);
      notifyBridgeEvent(
          url, reqHeadersMap, statusCode, 0L, startTimeMs, true, "cache_header_send_error", e);
      safeOnError(responseObserver, e);
      return;
    }

    final long finalStartOffset = startOffset;
    final long finalContentLength = contentLength;

    try {
      executor.execute(
          () -> {
            long bytesWritten = 0L;
            try (RandomAccessFile raf = openedRaf;
                OutputStream os =
                    (pfd == null) ? null : new ParcelFileDescriptor.AutoCloseOutputStream(pfd)) {
              byte[] buffer = new byte[BUFFER_LENGTH];
              long remaining = finalContentLength;
              while (remaining > 0) {
                if (isCallCancelled(responseObserver, isCancelled)) {
                  logCallCancelledByClient(
                      null,
                      networkUsageLogRepository,
                      request,
                      reqHeadersMap,
                      statusCode,
                      startTimeMs,
                      bytesWritten);
                  return;
                }
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = raf.read(buffer, 0, toRead);
                if (read == -1) {
                  break;
                }
                if (read > 0) {
                  if (os != null) {
                    os.write(buffer, 0, read);
                  } else {
                    responseObserver.onNext(
                        HttpDownloadResponse.newBuilder()
                            .setResponseBodyChunk(
                                ResponseBodyChunk.newBuilder()
                                    .setResponseBytes(ByteString.copyFrom(buffer, 0, read))
                                    .build())
                            .build());
                  }
                  bytesWritten += read;
                  remaining -= read;
                }
              }
              if (os != null) {
                os.flush();
              }
              long duration = SystemClock.elapsedRealtime() - startTimeMs;
              String hitMsg =
                  String.format(
                      Locale.US,
                      "CACHE HIT COMPLETE url=%s status=%d bytes=%d/%d (offset=%d) duration=%dms",
                      url,
                      statusCode,
                      bytesWritten,
                      fileLength,
                      finalStartOffset,
                      duration);
              Log.i(LOG_TAG, hitMsg);
              AstreaCacheBridge.appendLog(LOG_TAG, hitMsg);
              notifyBridgeEvent(
                  url,
                  reqHeadersMap,
                  statusCode,
                  bytesWritten,
                  startTimeMs,
                  true,
                  "served_from_local_cache",
                  null);
              safeOnCompleted(responseObserver);
              insertNetworkUsageLogRow(
                  networkUsageLogRepository, request, Status.SUCCEEDED, bytesWritten);
            } catch (Exception e) {
              long duration = SystemClock.elapsedRealtime() - startTimeMs;
              String errMsg =
                  String.format(
                      Locale.US,
                      "CACHE HIT STREAM ERROR url=%s bytes=%d duration=%dms error=%s: %s",
                      url,
                      bytesWritten,
                      duration,
                      e.getClass().getSimpleName(),
                      e.getMessage());
              Log.e(LOG_TAG, errMsg, e);
              AstreaCacheBridge.appendLog(LOG_TAG, errMsg);
              notifyBridgeEvent(
                  url,
                  reqHeadersMap,
                  statusCode,
                  bytesWritten,
                  startTimeMs,
                  true,
                  "cache_stream_error",
                  e);
              safeOnError(
                  responseObserver,
                  io.grpc.Status.INTERNAL
                      .withDescription("Cache stream failed: " + e.getMessage())
                      .withCause(e)
                      .asRuntimeException());
              insertNetworkUsageLogRow(
                  networkUsageLogRepository, request, Status.FAILED, bytesWritten);
            }
          });
    } catch (RuntimeException e) {
      closeQuietly(openedRaf);
      closePfdQuietly(pfd);
      safeOnError(
          responseObserver,
          io.grpc.Status.INTERNAL
              .withDescription("Failed to schedule cache stream: " + e.getMessage())
              .withCause(e)
              .asRuntimeException());
    }
  }

  private static Response executeWithValidatedRedirects(
      OkHttpClient noRedirectClient,
      HttpDownloadRequest request,
      String initialUrl,
      AtomicReference<Call> activeCallRef,
      StreamObserver<HttpDownloadResponse> responseObserver,
      AtomicBoolean isCancelled)
      throws IOException, RedirectRejectedException {
    String currentUrl = initialUrl;
    for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
      if (isCallCancelled(responseObserver, isCancelled)) {
        return null;
      }
      Request.Builder okRequest = new Request.Builder().url(currentUrl);
      boolean crossHost = hop > 0 && !isSameHost(initialUrl, currentUrl);
      for (HttpProperty property : request.getRequestPropertyList()) {
        String key = property.getKey();
        if (crossHost
            && (key.equalsIgnoreCase("Authorization") || key.equalsIgnoreCase("Cookie"))) {
          continue;
        }
        if (key.equalsIgnoreCase("Host")) {
          continue;
        }
        for (String value : property.getValueList()) {
          okRequest.addHeader(key, value);
        }
      }

      Call call = noRedirectClient.newCall(okRequest.build());
      activeCallRef.set(call);
      if (isCallCancelled(responseObserver, isCancelled)) {
        call.cancel();
        return null;
      }

      Response response = call.execute();
      if (!isRedirectStatus(response.code())) {
        return response;
      }

      String location = response.header("Location");
      if (location == null || location.isEmpty()) {
        return response;
      }

      HttpUrl resolved = response.request().url().resolve(location);
      closeQuietly(response);
      if (resolved == null) {
        throw new RedirectRejectedException(
            io.grpc.Status.INVALID_ARGUMENT,
            "Invalid redirect Location header: " + location);
      }

      String nextUrl = resolved.toString();
      if (!isValidHttpsUrl(nextUrl)) {
        throw new RedirectRejectedException(
            io.grpc.Status.INVALID_ARGUMENT,
            "Rejecting non-HTTPS redirect URL: '" + nextUrl + "'");
      }
      if (!isAllowedHost(nextUrl)) {
        throw new RedirectRejectedException(
            io.grpc.Status.PERMISSION_DENIED,
            "Rejecting redirect to disallowed host for URL: '" + nextUrl + "'");
      }
      currentUrl = nextUrl;
    }

    throw new RedirectRejectedException(
        io.grpc.Status.INVALID_ARGUMENT,
        "Too many redirects (>" + MAX_REDIRECTS + ") for URL: '" + initialUrl + "'");
  }

  private static boolean isRedirectStatus(int code) {
    return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
  }

  private static boolean isSameHost(String urlA, String urlB) {
    HttpUrl a = HttpUrl.parse(urlA);
    HttpUrl b = HttpUrl.parse(urlB);
    return a != null && b != null && a.host().equalsIgnoreCase(b.host());
  }

  private static final class RedirectRejectedException extends Exception {
    final io.grpc.Status status;

    RedirectRejectedException(io.grpc.Status status, String message) {
      super(message);
      this.status = status;
    }
  }

  /**
   * Parses an HTTP Range header of the form "bytes=start-end" or "bytes=start-".
   * Returns a 2-element array [start, end] inclusive, or null if invalid/unsatisfiable.
   */
  @VisibleForTesting
  @Nullable
  public static long[] parseRangeHeader(@Nullable String rangeHeader, long fileLength) {
    if (rangeHeader == null || fileLength <= 0) {
      return null;
    }
    Matcher matcher = RANGE_HEADER_PATTERN.matcher(rangeHeader.trim());
    if (!matcher.matches()) {
      return null;
    }
    try {
      String startStr = matcher.group(1);
      String endStr = matcher.group(2);
      long start = Long.parseLong(startStr);
      long end =
          (endStr == null || endStr.isEmpty()) ? (fileLength - 1L) : Long.parseLong(endStr);
      if (start < 0 || start >= fileLength) {
        return null;
      }
      if (end >= fileLength) {
        end = fileLength - 1L;
      }
      if (end < start) {
        return null;
      }
      return new long[] {start, end};
    } catch (NumberFormatException e) {
      return null;
    }
  }

  @VisibleForTesting
  public static boolean isValidHttpsUrl(@Nullable String url) {
    return url != null && url.startsWith("https://");
  }

  @VisibleForTesting
  public static boolean isAllowedHost(@Nullable String url) {
    if (!isValidHttpsUrl(url)) {
      return false;
    }
    String host = null;
    try {
      Uri uri = Uri.parse(url);
      host = uri.getHost();
    } catch (Exception ignored) {
      // Fallback manual host parse for JVM unit tests where android.net.Uri might be stubbed.
    }
    if (host == null || host.isEmpty()) {
      host = extractFallbackHost(url);
    }
    return ALLOWED_HOSTS.contains(host.toLowerCase(Locale.US));
  }

  private static String extractFallbackHost(String url) {
    String withoutScheme = url.substring("https://".length());
    int endIdx = withoutScheme.length();
    int slashIdx = withoutScheme.indexOf('/');
    if (slashIdx >= 0 && slashIdx < endIdx) {
      endIdx = slashIdx;
    }
    int queryIdx = withoutScheme.indexOf('?');
    if (queryIdx >= 0 && queryIdx < endIdx) {
      endIdx = queryIdx;
    }
    int fragIdx = withoutScheme.indexOf('#');
    if (fragIdx >= 0 && fragIdx < endIdx) {
      endIdx = fragIdx;
    }
    String authority = withoutScheme.substring(0, endIdx);
    int atIdx = authority.lastIndexOf('@');
    if (atIdx >= 0) {
      authority = authority.substring(atIdx + 1);
    }
    if (authority.startsWith("[")) {
      int closeBracket = authority.indexOf(']');
      if (closeBracket >= 0) {
        authority = authority.substring(0, closeBracket + 1);
      }
    } else {
      int colonIdx = authority.lastIndexOf(':');
      if (colonIdx >= 0) {
        authority = authority.substring(0, colonIdx);
      }
    }
    return authority;
  }

  private static boolean isCallCancelled(
      StreamObserver<HttpDownloadResponse> responseObserver, AtomicBoolean isCancelled) {
    if (isCancelled.get()) {
      return true;
    }
    return responseObserver instanceof ServerCallStreamObserver
        && ((ServerCallStreamObserver<?>) responseObserver).isCancelled();
  }

  private static void safeOnError(
      StreamObserver<HttpDownloadResponse> responseObserver, Throwable error) {
    try {
      responseObserver.onError(error);
    } catch (IllegalStateException ignored) {
      // Observer was already closed or cancelled.
    }
  }

  private static void safeOnCompleted(StreamObserver<HttpDownloadResponse> responseObserver) {
    try {
      responseObserver.onCompleted();
    } catch (IllegalStateException ignored) {
      // Observer was already closed or cancelled.
    }
  }

  private static void closeQuietly(@Nullable Closeable closeable) {
    if (closeable != null) {
      try {
        closeable.close();
      } catch (IOException ignored) {
      }
    }
  }

  private static void closePfdQuietly(@Nullable ParcelFileDescriptor pfd) {
    if (pfd != null) {
      try {
        pfd.close();
      } catch (IOException ignored) {
      }
    }
  }

  @NonNull
  private static Map<String, List<String>> extractRequestHeaders(HttpDownloadRequest request) {
    Map<String, List<String>> map = new LinkedHashMap<>();
    for (HttpProperty prop : request.getRequestPropertyList()) {
      String key = prop.getKey();
      List<String> values = new ArrayList<>(prop.getValueList());
      map.put(key, values);
    }
    return map;
  }

  @Nullable
  private static String getFirstHeaderIgnoreCase(
      Map<String, List<String>> headers, String targetKey) {
    for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
      if (entry.getKey() != null
          && entry.getKey().equalsIgnoreCase(targetKey)
          && entry.getValue() != null
          && !entry.getValue().isEmpty()) {
        return entry.getValue().get(0);
      }
    }
    return null;
  }

  @NonNull
  private static String formatHeadersForLog(Map<String, List<String>> headers) {
    if (headers.isEmpty()) {
      return "{}";
    }
    StringBuilder sb = new StringBuilder("{");
    boolean first = true;
    for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
      if (!first) {
        sb.append(", ");
      }
      first = false;
      sb.append(entry.getKey()).append("=").append(entry.getValue());
    }
    sb.append("}");
    return sb.toString();
  }

  private static void notifyBridgeEvent(
      String url,
      Map<String, List<String>> reqHeaders,
      int responseCode,
      long bytes,
      long startTimeMs,
      boolean servedFromCache,
      @Nullable String note,
      @Nullable Throwable error) {
    AstreaCacheBridge.Handler handler = AstreaCacheBridge.getHandler();
    if (handler != null) {
      long duration = Math.max(0L, SystemClock.elapsedRealtime() - startTimeMs);
      try {
        handler.onAstreaRequestEvent(
            url, reqHeaders, responseCode, bytes, duration, servedFromCache, note, error);
      } catch (Throwable ignored) {
      }
    }
  }

  private static void logCallCancelledByClient(
      @Nullable Throwable error,
      NetworkUsageLogRepository networkUsageLogRepository,
      HttpDownloadRequest request,
      Map<String, List<String>> reqHeadersMap,
      int responseCode,
      long startTimeMs,
      long size) {
    long duration = SystemClock.elapsedRealtime() - startTimeMs;
    String cancelMsg =
        String.format(
            Locale.US,
            "CANCELLED BY CLIENT url=%s code=%d bytesSoFar=%d duration=%dms",
            request.getUrl(),
            responseCode,
            size,
            duration);
    Log.w(LOG_TAG, cancelMsg, error);
    AstreaCacheBridge.appendLog(LOG_TAG, cancelMsg);
    logger.atWarning().withCause(error).log(
        "Failed to fetch response body for URL '%s'. Call cancelled by client.", request.getUrl());
    notifyBridgeEvent(
        request.getUrl(),
        reqHeadersMap,
        responseCode,
        size,
        startTimeMs,
        false,
        "cancelled_by_client",
        error);
    insertNetworkUsageLogRow(networkUsageLogRepository, request, Status.FAILED, size);
  }

  private static void insertNetworkUsageLogRow(
      NetworkUsageLogRepository networkUsageLogRepository,
      HttpDownloadRequest request,
      Status status,
      long size) {
    if (!networkUsageLogRepository.shouldLogNetworkUsage(ConnectionType.HTTP, request.getUrl())
        || !networkUsageLogRepository.getContentMap().isPresent()) {
      return;
    }

    java.util.Optional<ConnectionDetails> detailsOpt =
        networkUsageLogRepository
            .getContentMap()
            .get()
            .getHttpConnectionDetails(request.getUrl());
    if (!detailsOpt.isPresent()) {
      return;
    }
    ConnectionDetails connectionDetails = detailsOpt.get();
    NetworkUsageEntity entity =
        NetworkUsageLogUtils.createHttpNetworkUsageEntity(
            connectionDetails, status, size, request.getUrl());

    networkUsageLogRepository.insertNetworkUsageEntity(entity);
  }

  private static class HttpGrpcStreamHandler implements Runnable {
    private final AtomicLong totalBytesRead = new AtomicLong(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object stateLock = new Object();

    @GuardedBy("stateLock")
    private boolean isRunning = false;

    @GuardedBy("stateLock")
    private boolean rerunRequested = false;

    // Accessed only by the single active drainStream() execution on backgroundExecutor.
    private final byte[] buffer = new byte[BUFFER_LENGTH];
    private int bytesPendingToBeSent = 0;
    private long nextThrottleAtBytes = THROTTLE_INTERVAL_BYTES;

    private final HttpDownloadRequest request;
    private final Map<String, List<String>> reqHeadersMap;
    private final int responseCode;
    private final long startTimeMs;
    private final ServerCallStreamObserver<HttpDownloadResponse> responseObserver;
    private final Response response;
    private final InputStream bodyStream;
    private final int ipcStreamingThrottleMs;
    private final Executor backgroundExecutor;
    private final NetworkUsageLogRepository networkUsageLogRepository;

    public HttpGrpcStreamHandler(
        HttpDownloadRequest request,
        Map<String, List<String>> reqHeadersMap,
        int responseCode,
        long startTimeMs,
        ServerCallStreamObserver<HttpDownloadResponse> serverStreamObserver,
        Response response,
        InputStream is,
        int ipcStreamingThrottleMs,
        Executor executor,
        NetworkUsageLogRepository networkUsageLogRepository) {
      this.request = request;
      this.reqHeadersMap = reqHeadersMap;
      this.responseCode = responseCode;
      this.startTimeMs = startTimeMs;
      this.responseObserver = serverStreamObserver;
      this.response = response;
      this.bodyStream = is;
      this.ipcStreamingThrottleMs = ipcStreamingThrottleMs;
      this.backgroundExecutor = executor;
      this.networkUsageLogRepository = networkUsageLogRepository;
    }

    public void cancel() {
      if (closed.compareAndSet(false, true)) {
        closeQuietly(bodyStream);
        closeQuietly(response);
      }
    }

    @Override
    public void run() {
      synchronized (stateLock) {
        if (closed.get()) {
          return;
        }
        if (isRunning) {
          rerunRequested = true;
          return;
        }
        isRunning = true;
      }
      try {
        backgroundExecutor.execute(this::drainStream);
      } catch (RuntimeException e) {
        synchronized (stateLock) {
          isRunning = false;
        }
        cancel();
        safeOnError(
            responseObserver,
            io.grpc.Status.INTERNAL
                .withDescription("Failed to schedule stream drain: " + e.getMessage())
                .withCause(e)
                .asRuntimeException());
      }
    }

    private void drainStream() {
      while (true) {
        logger.atFine().log(
            "onReadyHandler called for URL [%s]. Bytes sent so far: [%d].",
            request.getUrl(), totalBytesRead.get());
        boolean saveStreamToResumeWhenClientIsReadyAgain = false;
        try {
          while (bytesPendingToBeSent >= 0) {
            if (bytesPendingToBeSent == 0) {
              if (closed.get() || responseObserver.isCancelled()) {
                logCallCancelledByClient(
                    null,
                    networkUsageLogRepository,
                    request,
                    reqHeadersMap,
                    responseCode,
                    startTimeMs,
                    totalBytesRead.get());
                return;
              }
              bytesPendingToBeSent = bodyStream.read(buffer);
            }

            if (bytesPendingToBeSent == -1) {
              break;
            }

            if (bytesPendingToBeSent > 0) {
              if (closed.get() || responseObserver.isCancelled()) {
                logCallCancelledByClient(
                    null,
                    networkUsageLogRepository,
                    request,
                    reqHeadersMap,
                    responseCode,
                    startTimeMs,
                    totalBytesRead.get());
                return;
              }
              if (!responseObserver.isReady()) {
                saveStreamToResumeWhenClientIsReadyAgain = true;
                break;
              }
              responseObserver.onNext(
                  HttpDownloadResponse.newBuilder()
                      .setResponseBodyChunk(
                          ResponseBodyChunk.newBuilder()
                              .setResponseBytes(ByteString.copyFrom(buffer, 0, bytesPendingToBeSent))
                              .build())
                      .build());
              long totalSent = totalBytesRead.addAndGet(bytesPendingToBeSent);
              bytesPendingToBeSent = 0;

              if (ipcStreamingThrottleMs > 0 && totalSent >= nextThrottleAtBytes) {
                nextThrottleAtBytes = totalSent + THROTTLE_INTERVAL_BYTES;
                SystemClock.sleep(ipcStreamingThrottleMs);
              }
            }
          }

          if (saveStreamToResumeWhenClientIsReadyAgain) {
            synchronized (stateLock) {
              if (rerunRequested && !closed.get()) {
                rerunRequested = false;
                continue;
              }
              isRunning = false;
              return;
            }
          }

          long duration = SystemClock.elapsedRealtime() - startTimeMs;
          String doneMsg =
              String.format(
                  Locale.US,
                  "[onReadyHandler] DOWNLOAD COMPLETE url=%s code=%d bytes=%d duration=%dms",
                  request.getUrl(),
                  responseCode,
                  totalBytesRead.get(),
                  duration);
          Log.i(LOG_TAG, doneMsg);
          AstreaCacheBridge.appendLog(LOG_TAG, doneMsg);
          notifyBridgeEvent(
              request.getUrl(),
              reqHeadersMap,
              responseCode,
              totalBytesRead.get(),
              startTimeMs,
              false,
              "on_ready_complete",
              null);
          safeOnCompleted(responseObserver);
          insertNetworkUsageLogRow(
              networkUsageLogRepository, request, Status.SUCCEEDED, totalBytesRead.get());
          return;
        } catch (IOException e) {
          if (closed.get() || responseObserver.isCancelled()) {
            logCallCancelledByClient(
                e,
                networkUsageLogRepository,
                request,
                reqHeadersMap,
                responseCode,
                startTimeMs,
                totalBytesRead.get());
            return;
          }
          long duration = SystemClock.elapsedRealtime() - startTimeMs;
          String errMsg =
              String.format(
                  Locale.US,
                  "[onReadyHandler] IO ERROR url=%s code=%d bytes=%d duration=%dms error=%s",
                  request.getUrl(),
                  responseCode,
                  totalBytesRead.get(),
                  duration,
                  e.getMessage());
          Log.w(LOG_TAG, errMsg, e);
          AstreaCacheBridge.appendLog(LOG_TAG, errMsg);
          notifyBridgeEvent(
              request.getUrl(),
              reqHeadersMap,
              responseCode,
              totalBytesRead.get(),
              startTimeMs,
              false,
              "on_ready_io_error",
              e);
          safeOnError(responseObserver, e);
          insertNetworkUsageLogRow(
              networkUsageLogRepository, request, Status.FAILED, totalBytesRead.get());
          return;
        } catch (StatusRuntimeException e) {
          if (closed.get() || responseObserver.isCancelled()) {
            logCallCancelledByClient(
                e,
                networkUsageLogRepository,
                request,
                reqHeadersMap,
                responseCode,
                startTimeMs,
                totalBytesRead.get());
          } else {
            notifyBridgeEvent(
                request.getUrl(),
                reqHeadersMap,
                responseCode,
                totalBytesRead.get(),
                startTimeMs,
                false,
                "on_ready_status_error",
                e);
            safeOnError(responseObserver, e);
            insertNetworkUsageLogRow(
                networkUsageLogRepository, request, Status.FAILED, totalBytesRead.get());
          }
          return;
        } finally {
          if (!saveStreamToResumeWhenClientIsReadyAgain) {
            closed.set(true);
            synchronized (stateLock) {
              isRunning = false;
              rerunRequested = false;
            }
            closeQuietly(bodyStream);
            closeQuietly(response);
          }
        }
      }
    }
  }
}
