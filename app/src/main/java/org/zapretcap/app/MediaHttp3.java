package org.zapretcap.app;

import android.content.Context;

import org.chromium.net.CronetEngine;
import org.chromium.net.CronetException;
import org.chromium.net.ExperimentalCronetEngine;
import org.chromium.net.UrlRequest;
import org.chromium.net.UrlResponseInfo;
import org.chromium.net.impl.NativeCronetEngineBuilderWithLibraryLoaderImpl;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class MediaHttp3 {
    static final int SAMPLE_BYTES = 512 * 1024;
    private static final int TIMEOUT_SECONDS = 20;

    static final class Result {
        final boolean passed;
        final int status;

        Result(boolean passed, int status) {
            this.passed = passed;
            this.status = status;
        }
    }

    private MediaHttp3() {
    }

    static Result probe(Context context, VideoTest.Media media, InetAddress address, int port, BuilderLog log, String check)
            throws IOException, JSONException, InterruptedException {
        long started = System.nanoTime();
        String host = media.uri.getHost();
        log.event("media_h3_start", check, "host", host, "required_bytes", SAMPLE_BYTES, "timeout_s", TIMEOUT_SECONDS);
        try (MediaUdpRelay relay = new MediaUdpRelay(port, address)) {
            JSONObject options = new JSONObject()
                    .put("HostResolverRules", new JSONObject().put("host_resolver_rules", "MAP " + host + " 127.0.0.1"));
            // The platform provider does not expose the embedded builder's DNS mapping.
            ExperimentalCronetEngine.Builder builder = new ExperimentalCronetEngine.Builder(
                    new NativeCronetEngineBuilderWithLibraryLoaderImpl(context));
            builder.setExperimentalOptions(options.toString());
            builder.enableQuic(true);
            if (!media.userAgent.isEmpty()) {
                builder.setUserAgent(media.userAgent);
            }
            builder.enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISABLED, 0);
            builder.addQuicHint(host, 443, relay.localPort());
            CronetEngine engine = builder.build();
            ExecutorService executor = Executors.newSingleThreadExecutor();
            Transfer transfer = new Transfer();
            UrlRequest request = null;
            try {
                request = engine.newUrlRequestBuilder(media.uri.toASCIIString(), transfer, executor)
                        .disableCache()
                        .addHeader("Range", "bytes=0-" + (SAMPLE_BYTES - 1))
                        .build();
                request.start();
                boolean timedOut = !transfer.done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                boolean passed = !timedOut && transfer.completed && transfer.bytes == SAMPLE_BYTES
                        && relay.receivedBytes() >= SAMPLE_BYTES;
                log.event("media_h3_result", check, "passed", passed, "protocol", transfer.protocol,
                        "status", transfer.status, "received_bytes", transfer.bytes, "relay_bytes", relay.receivedBytes(),
                        "duration_ms", (System.nanoTime() - started) / 1_000_000L,
                        "error", timedOut ? "timeout" : transfer.failure);
                return new Result(passed, transfer.status);
            } finally {
                try {
                    if (request != null && !request.isDone()) {
                        request.cancel();
                        transfer.done.await(2, TimeUnit.SECONDS);
                    }
                } finally {
                    try {
                        engine.shutdown();
                    } catch (IllegalStateException e) {
                        log.detail("media_h3_shutdown", check, "error", BuilderLog.error(e));
                    } finally {
                        executor.shutdownNow();
                    }
                }
            }
        }
    }

    static boolean correctRange(int status, String protocol, Map<String, List<String>> headers) {
        if (status != 206 || protocol == null || !(protocol.equals("h3") || protocol.startsWith("h3-"))) {
            return false;
        }
        for (Map.Entry<String, List<String>> header : headers.entrySet()) {
            if ("Content-Range".equalsIgnoreCase(header.getKey())) {
                String prefix = "bytes 0-" + (SAMPLE_BYTES - 1) + "/";
                if (header.getValue().size() != 1 || !header.getValue().get(0).startsWith(prefix)) {
                    return false;
                }
                try {
                    return Long.parseLong(header.getValue().get(0).substring(prefix.length())) >= SAMPLE_BYTES;
                } catch (NumberFormatException e) {
                    return false;
                }
            }
        }
        return false;
    }

    private static final class Transfer extends UrlRequest.Callback {
        final CountDownLatch done = new CountDownLatch(1);
        private final ByteBuffer buffer = ByteBuffer.allocateDirect(32 * 1024);
        volatile String protocol;
        volatile int status;
        volatile int bytes;
        volatile String failure;
        volatile boolean completed;

        @Override
        public void onRedirectReceived(UrlRequest request, UrlResponseInfo info, String newLocation) {
            failure = "redirect";
            request.cancel();
        }

        @Override
        public void onResponseStarted(UrlRequest request, UrlResponseInfo info) {
            protocol = info.getNegotiatedProtocol();
            status = info.getHttpStatusCode();
            if (correctRange(status, protocol, info.getAllHeaders())) {
                request.read(buffer);
            } else {
                failure = "unexpected_protocol_or_range";
                request.cancel();
            }
        }

        @Override
        public void onReadCompleted(UrlRequest request, UrlResponseInfo info, ByteBuffer data) {
            bytes += data.position();
            if (bytes > SAMPLE_BYTES) {
                failure = "range_overflow";
                request.cancel();
            } else {
                data.clear();
                request.read(data);
            }
        }

        @Override
        public void onSucceeded(UrlRequest request, UrlResponseInfo info) {
            completed = true;
            done.countDown();
        }

        @Override
        public void onFailed(UrlRequest request, UrlResponseInfo info, CronetException error) {
            failure = BuilderLog.error(error);
            done.countDown();
        }

        @Override
        public void onCanceled(UrlRequest request, UrlResponseInfo info) {
            done.countDown();
        }
    }
}
