package ceui.lisa.http;

import android.content.Context;
import android.util.Log;

import org.chromium.net.CronetEngine;
import org.chromium.net.CronetException;
import org.chromium.net.ExperimentalCronetEngine;
import org.chromium.net.UrlRequest;
import org.chromium.net.UrlResponseInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Headers;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

/**
 * OkHttp Interceptor 将请求通过 Cronet (QUIC/HTTP3) 发送。
 * GFW 对 pixiv SNI 做了 TCP RST，QUIC 走 UDP 可绕过。
 */
public class CronetInterceptor implements Interceptor {

    private static final String TAG = "CronetInterceptor";
    private static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024; // 10MB
    private static final long CANCEL_POLL_MILLIS = 100L;
    private static final long REQUEST_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(30L);

    /**
     * Cronet direct-connect exists only to reach Pixiv-owned endpoints that are blocked by SNI.
     * Keeping this as an exact allowlist is also defense in depth for callers: a client that
     * accidentally installs the interceptor must never reroute pixshaft, a user proxy, or another
     * third-party origin through Cronet and silently lose that client's OkHttp policy.
     */
    private static final Set<String> DIRECT_CONNECT_HOSTS = new HashSet<>(Arrays.asList(
            "app-api.pixiv.net",
            "oauth.secure.pixiv.net",
            "www.pixiv.net",
            "accounts.pixiv.net",
            "comic.pixiv.net",
            "api.fanbox.cc"
    ));

    // Cloudflare Anycast IPs for Pixiv API — shared with HttpDns
    public static final String CF_IP_PRIMARY = "104.18.42.239";
    public static final String CF_IP_SECONDARY = "172.64.145.17";

    private static CronetEngine shared;
    private static String currentRules;
    private static int users;
    private static boolean unavailable;
    private static final ExecutorService sExecutor = Executors.newFixedThreadPool(4);
    private final Context context;

    public static void installOn(OkHttpClient.Builder builder, Context context) {
        builder.addInterceptor(new CronetInterceptor(context.getApplicationContext()));
    }

    private CronetInterceptor(Context context) {
        this.context = context;
    }

    // Only rotate an idle engine. No native initialization on Application startup and no
    // engine per image, request or edge address. A failed init never replays a sent request.
    private static synchronized CronetEngine acquire(Context context, String host) {
        if (unavailable) return null;
        if (users == 0) {
            String rules = resolverRules(host);
            if (shared == null || !rules.equals(currentRules)) {
                try {
                    if (shared != null) {
                        // A cancelled call may still be draining its native callback.
                        try {
                            shared.shutdown();
                        } catch (IllegalStateException busy) {
                            users++;
                            return shared;
                        }
                    }
                    shared = buildEngine(context, rules);
                    currentRules = rules;
                } catch (LinkageError | RuntimeException e) {
                    unavailable = true;
                    Log.e(TAG, "Cronet unavailable", e);
                    return null;
                }
            }
        }
        users++;
        return shared;
    }

    private static synchronized void release() {
        users--;
    }

    private static String resolverRules(String host) {
        // Preserve HTTPS-record discovery on platforms with native domain encryption.
        if (android.os.Build.VERSION.SDK_INT >= 37) return "";
        HttpDns dns = HttpDns.getInstance();
        StringBuilder rules = new StringBuilder();
        for (String name : Arrays.asList("app-api.pixiv.net", "oauth.secure.pixiv.net", "www.pixiv.net")) {
            if (rules.length() > 0) rules.append(',');
            rules.append("MAP ").append(name).append(' ').append(dns.route(name, name.equals(host)));
        }
        return rules.toString();
    }

    public static boolean shouldInterceptHost(String host) {
        return host != null && DIRECT_CONNECT_HOSTS.contains(host.toLowerCase(Locale.US));
    }

    static long requestTimeoutMillis() {
        return REQUEST_TIMEOUT_MILLIS;
    }

    private static CronetEngine buildEngine(Context context, String rules) {
        String experimental = rules.isEmpty() ? "{}" :
                "{\"HostResolverRules\":{\"host_resolver_rules\":\"" + rules + "\"}}";

        File cacheDir = new File(context.getCacheDir(), "cronet");
        if (!cacheDir.exists()) cacheDir.mkdirs();

        return new ExperimentalCronetEngine.Builder(context)
                .enableQuic(true)
                .enableHttp2(true)
                .setStoragePath(cacheDir.getAbsolutePath())
                .addQuicHint("app-api.pixiv.net", 443, 443)
                .addQuicHint("oauth.secure.pixiv.net", 443, 443)
                .addQuicHint("www.pixiv.net", 443, 443)
                .setExperimentalOptions(experimental)
                .build();
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        if (!request.url().isHttps() || request.url().port() != 443 || !shouldInterceptHost(request.url().host())) {
            return chain.proceed(request);
        }
        if (chain.call().isCanceled()) throw new IOException("Canceled");
        CronetEngine engine = acquire(context, request.url().host());
        if (engine == null) return chain.proceed(request);
        try {
            return send(chain, request, engine);
        } finally {
            release();
        }
    }

    private Response send(Chain chain, Request request, CronetEngine engine) throws IOException {
        String url = request.url().toString();
        String method = request.method();
        String shortUrl = request.url().host();
        long startTime = System.nanoTime();
        Log.d(TAG, "──→ " + method + " " + shortUrl);

        CountDownLatch latch = new CountDownLatch(1);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        final Throwable[] error = {null};
        final UrlResponseInfo[] responseInfo = {null};
        final long[] ttfb = {0};

        UrlRequest.Builder builder = engine.newUrlRequestBuilder(url, new UrlRequest.Callback() {
            private int redirects;
            private final byte[] scratch = new byte[32768];
            @Override
            public void onRedirectReceived(UrlRequest req, UrlResponseInfo info, String newUrl) {
                okhttp3.HttpUrl target = okhttp3.HttpUrl.parse(newUrl);
                if (++redirects > 5 || target == null || !target.isHttps() || target.port() != 443
                        || !target.host().equals(request.url().host())) {
                    error[0] = new IOException("Unexpected Cronet redirect");
                    req.cancel();
                    return;
                }
                req.followRedirect();
            }

            @Override
            public void onResponseStarted(UrlRequest req, UrlResponseInfo info) {
                responseInfo[0] = info;
                ttfb[0] = (System.nanoTime() - startTime) / 1_000_000;
                Log.d(TAG, "  ↳ response started [TTFB " + ttfb[0] + "ms] "
                        + info.getHttpStatusCode() + " " + info.getNegotiatedProtocol());
                req.read(ByteBuffer.allocateDirect(32768));
            }

            @Override
            public void onReadCompleted(UrlRequest req, UrlResponseInfo info, ByteBuffer buf) {
                buf.flip();
                int remaining = buf.remaining();
                if (bos.size() + remaining > MAX_RESPONSE_BYTES) {
                    error[0] = new IOException("Response exceeds " + MAX_RESPONSE_BYTES + " bytes");
                    req.cancel();
                    return;
                }
                buf.get(scratch, 0, remaining);
                bos.write(scratch, 0, remaining);
                buf.clear();
                req.read(buf);
            }

            @Override
            public void onSucceeded(UrlRequest req, UrlResponseInfo info) {
                latch.countDown();
            }

            @Override
            public void onFailed(UrlRequest req, UrlResponseInfo info, CronetException e) {
                long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                Log.e(TAG, "  ✗ failed [" + elapsed + "ms] " + e.getClass().getSimpleName());
                error[0] = e;
                latch.countDown();
            }

            @Override
            public void onCanceled(UrlRequest req, UrlResponseInfo info) {
                long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                Log.w(TAG, "  ✗ cancelled [" + elapsed + "ms]");
                if (error[0] == null) {
                    error[0] = new IOException("Request cancelled");
                }
                latch.countDown();
            }
        }, sExecutor);

        // 转发 OkHttp headers
        Headers headers = request.headers();
        for (int i = 0; i < headers.size(); i++) {
            builder.addHeader(headers.name(i), headers.value(i));
        }

        // 设置 HTTP method 和 body
        if (request.body() != null) {
            Buffer buf = new Buffer();
            request.body().writeTo(buf);
            byte[] bodyBytes = buf.readByteArray();
            MediaType contentType = request.body().contentType();
            builder.setUploadDataProvider(
                    org.chromium.net.UploadDataProviders.create(bodyBytes),
                    sExecutor
            );
            if (contentType != null && request.header("Content-Type") == null) {
                builder.addHeader("Content-Type", contentType.toString());
            }
            builder.setHttpMethod(method);
        } else if (!"GET".equals(method)) {
            builder.setHttpMethod(method);
        }

        UrlRequest urlRequest = builder.build();
        urlRequest.start();

        // Keep the existing 30-second Cronet deadline: the owning clients' connect/read timeouts
        // were never applied to this fully-buffered path, and shortening the total here would
        // change successful slow Pixiv/FANBOX/comic requests into failures. Polling the OkHttp call
        // still propagates Retrofit/coroutine cancellation instead of leaving Cronet running after
        // the screen has gone away.
        long timeoutMillis = requestTimeoutMillis();
        long deadlineNanos = startTime + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (latch.getCount() != 0L) {
            if (chain.call().isCanceled()) {
                urlRequest.cancel();
                long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                Log.w(TAG, "←── " + method + " " + shortUrl + " CANCELLED [" + elapsed + "ms]");
                throw new IOException("Canceled");
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                urlRequest.cancel();
                long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                Log.e(TAG, "←── " + method + " " + shortUrl + " TIMEOUT [" + elapsed + "ms]");
                throw new SocketTimeoutException("Cronet request timed out after " + timeoutMillis + "ms");
            }
            long waitMillis = Math.min(
                    CANCEL_POLL_MILLIS,
                    Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos))
            );
            try {
                latch.await(waitMillis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                urlRequest.cancel();
                Thread.currentThread().interrupt();
                long elapsed = (System.nanoTime() - startTime) / 1_000_000;
                Log.e(TAG, "←── " + method + " " + shortUrl + " INTERRUPTED [" + elapsed + "ms]");
                InterruptedIOException interrupted =
                        new InterruptedIOException("Cronet request interrupted");
                interrupted.initCause(e);
                throw interrupted;
            }
        }

        if (chain.call().isCanceled()) {
            urlRequest.cancel();
            throw new IOException("Canceled");
        }
        if (error[0] != null) {
            long elapsed = (System.nanoTime() - startTime) / 1_000_000;
            Log.e(TAG, "←── " + method + " " + shortUrl + " FAILED [" + elapsed + "ms] " + error[0].getClass().getSimpleName());
            throw new IOException("Cronet failed: " + error[0].getClass().getSimpleName(), error[0]);
        }

        if (responseInfo[0] == null) {
            long elapsed = (System.nanoTime() - startTime) / 1_000_000;
            Log.e(TAG, "←── " + method + " " + shortUrl + " NO_RESPONSE [" + elapsed + "ms]");
            throw new IOException("No response received");
        }

        long totalTime = (System.nanoTime() - startTime) / 1_000_000;

        // 构建 OkHttp Response
        UrlResponseInfo info = responseInfo[0];
        Headers.Builder responseHeaders = new Headers.Builder();
        for (Map.Entry<String, List<String>> entry : info.getAllHeaders().entrySet()) {
            String key = entry.getKey();
            if ("content-encoding".equalsIgnoreCase(key) || "content-length".equalsIgnoreCase(key)) {
                continue;
            }
            for (String value : entry.getValue()) {
                responseHeaders.add(key, value);
            }
        }

        String protocol = info.getNegotiatedProtocol();
        Protocol okProtocol;
        if ("h3".equals(protocol) || "quic".equals(protocol)) {
            okProtocol = Protocol.QUIC;
        } else if ("h2".equals(protocol)) {
            okProtocol = Protocol.HTTP_2;
        } else {
            okProtocol = Protocol.HTTP_1_1;
        }

        byte[] body = bos.toByteArray();
        long bodyReadTime = totalTime - ttfb[0];
        Log.d(TAG, "←── " + method + " " + shortUrl + " " + info.getHttpStatusCode()
                + " " + protocol + " [total " + totalTime + "ms | TTFB " + ttfb[0]
                + "ms | body " + bodyReadTime + "ms | " + body.length + " bytes]");

        return new Response.Builder()
                .request(request)
                .protocol(okProtocol)
                .code(info.getHttpStatusCode())
                .message(info.getHttpStatusText() != null ? info.getHttpStatusText() : "")
                .headers(responseHeaders.build())
                .body(ResponseBody.create(body, MediaType.parse(
                        info.getAllHeaders().containsKey("content-type")
                                ? info.getAllHeaders().get("content-type").get(0)
                                : "application/json")))
                .build();
    }
}
