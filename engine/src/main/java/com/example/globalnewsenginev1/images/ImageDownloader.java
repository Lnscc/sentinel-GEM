package com.example.globalnewsenginev1.images;

import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class ImageDownloader implements AutoCloseable {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    private final CloseableHttpClient client;
    private final ThreadPoolExecutor dns = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
                var thread = new Thread(runnable, "thumbnail-dns");
                thread.setDaemon(true);
                return thread;
            });
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1, runnable -> {
        var thread = new Thread(runnable, "thumbnail-download-deadline");
        thread.setDaemon(true);
        return thread;
    });

    public ImageDownloader() {
        // The resolver supplies the actual connection addresses, closing the DNS-check/connect race.
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new DnsResolver() {
                    @Override public InetAddress[] resolve(String host) throws UnknownHostException {
                        return resolvePublic(() -> InetAddress.getAllByName(host));
                    }
                    @Override public String resolveCanonicalHostname(String host) { return host; }
                })
                .setMaxConnTotal(2).setMaxConnPerRoute(2)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(2))
                        .setSocketTimeout(Timeout.ofSeconds(3)).build()).build();
        client = HttpClients.custom().setConnectionManager(connections)
                .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofSeconds(1))
                        .setResponseTimeout(Timeout.ofSeconds(3)).build())
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
                .disableContentCompression().build();
        deadlines.setRemoveOnCancelPolicy(true);
    }

    ImageDownloader(CloseableHttpClient client) {
        this.client = client;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    public byte[] download(String source) throws IOException {
        URI uri = checkedUri(source);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (int redirects = 0; redirects <= 3; redirects++) {
            // Validate literal addresses too: HttpClient can bypass its resolver for IP literals.
            var host = uri.getHost();
            if (host.indexOf(':') >= 0 || host.matches("[0-9.]+")) {
                if (!isPublicAddress(InetAddress.getByName(host))) throw new IOException("Image host is not public");
            }
            var request = new HttpGet(uri);
            request.setHeader("Accept", "image/jpeg,image/png,image/webp,image/gif;q=0.8");
            request.setHeader("Accept-Encoding", "identity");
            request.setHeader("User-Agent", "Sentinel-GEM image thumbnail cache");
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("Image download deadline exceeded");
            var cancellation = deadlines.schedule(request::cancel, remaining, TimeUnit.NANOSECONDS);
            try {
                Download result;
                try (var response = client.executeOpen(null, request, null)) {
                    try {
                        int status = response.getCode();
                        if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                            var location = response.getFirstHeader("Location");
                            if (location == null) throw new IOException("Image redirect without location");
                            result = new Download(null, location.getValue());
                        } else {
                            if (status != 200 || response.getEntity() == null) throw new IOException("Image source unavailable");
                            var entity = response.getEntity();
                            String type = entity.getContentType();
                            if (type == null || !type.toLowerCase(Locale.ROOT).startsWith("image/")) {
                                throw new IOException("Source is not an image");
                            }
                            if (entity.getContentLength() > MAX_BYTES) throw new IOException("Image exceeds byte limit");
                            var bytes = entity.getContent().readNBytes(MAX_BYTES + 1);
                            if (bytes.length > MAX_BYTES) throw new IOException("Image exceeds byte limit");
                            result = new Download(bytes, null);
                        }
                    } finally {
                        // Abort before response.close(): never drain untrusted error/redirect/oversized bodies.
                        request.cancel();
                    }
                }
                if (result.bytes() != null) return result.bytes();
                try {
                    uri = checkedUri(uri.resolve(result.redirect()).toString());
                } catch (IllegalArgumentException ex) {
                    throw new IOException("Invalid image redirect", ex);
                }
            } finally {
                cancellation.cancel(false);
            }
        }
        throw new IOException("Too many image redirects");
    }

    static URI checkedUri(String source) throws IOException {
        try {
            if (source == null || source.length() > 4096) throw new IllegalArgumentException();
            var uri = URI.create(source);
            String scheme = uri.getScheme();
            if (!("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
                    || (uri.getPort() != -1 && uri.getPort() != ("https".equalsIgnoreCase(scheme) ? 443 : 80))) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid image source URL", ex);
        }
    }

    InetAddress[] resolvePublic(Callable<InetAddress[]> lookup) throws UnknownHostException {
        java.util.concurrent.Future<InetAddress[]> result;
        try {
            result = dns.submit(lookup);
        } catch (RejectedExecutionException ex) {
            throw new UnknownHostException("Image DNS lookup busy");
        }
        try {
            var addresses = result.get(2, TimeUnit.SECONDS);
            if (addresses.length == 0) throw new UnknownHostException("Image host has no addresses");
            for (var address : addresses) {
                if (!isPublicAddress(address)) throw new UnknownHostException("Image host is not public");
            }
            return addresses;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new UnknownHostException("Image DNS lookup interrupted");
        } catch (ExecutionException | TimeoutException ex) {
            var failure = new UnknownHostException("Image DNS lookup failed or timed out");
            failure.initCause(ex);
            throw failure;
        } finally {
            // Some platform DNS calls ignore interrupts; at most two such daemon lookups can remain alive.
            result.cancel(true);
        }
    }

    static boolean isPublicAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 255;
        int second = bytes[1] & 255;
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        if (bytes.length == 4) {
            int third = bytes[2] & 255;
            return first != 0 && first != 10 && first != 127 && first < 224
                    && !(first == 100 && second >= 64 && second <= 127)
                    && !(first == 169 && second == 254)
                    && !(first == 172 && second >= 16 && second <= 31)
                    && !(first == 192 && (second == 168 || (second == 0 && (third == 0 || third == 2))
                        || (second == 88 && third == 99)))
                    && !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100)))
                    && !(first == 203 && second == 0 && third == 113);
        }
        // Only ordinary global-unicast IPv6; exclude transition and documentation ranges.
        if ((first & 0xe0) != 0x20) return false;
        if (first == 0x20 && second == 0x02) return false;
        if (first == 0x20 && second == 0x01) {
            int third = bytes[2] & 255;
            int fourth = bytes[3] & 255;
            if (third == 0 && fourth == 0 || third == 0x0d && fourth == 0xb8
                    || third == 0 && fourth == 2 || third == 0 && (fourth & 0xf0) == 0x10
                    || third == 0 && (fourth & 0xf0) == 0x20) return false;
        }
        return !(first == 0x3f && second == 0xff && (bytes[2] & 0xf0) == 0);
    }

    @PreDestroy
    @Override
    public void close() throws IOException {
        deadlines.shutdownNow();
        dns.shutdownNow();
        client.close();
    }

    private record Download(byte[] bytes, String redirect) {}
}
