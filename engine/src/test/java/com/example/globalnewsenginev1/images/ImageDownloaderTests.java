package com.example.globalnewsenginev1.images;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.BasicHttpEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ImageDownloaderTests {
    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "10.1.2.3", "127.0.0.1", "127.1", "169.254.169.254", "172.16.0.1",
            "192.168.1.1", "100.64.0.1", "192.0.0.8", "192.0.2.1", "198.18.0.1", "198.51.100.1",
            "203.0.113.1", "224.0.0.1", "255.255.255.255", "::1", "::", "fe80::1", "fc00::1",
            "::ffff:127.0.0.1", "64:ff9b::7f00:1", "2001:db8::1", "2002:7f00:1::1", "2001::1", "3fff::1"})
    void rejectsNonPublicAddresses(String value) throws Exception {
        assertThat(ImageDownloader.isPublicAddress(InetAddress.getByName(value))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "1.1.1.1", "93.184.216.34", "2606:4700:4700::1111", "2001:4860:4860::8888"})
    void permitsPublicAddresses(String value) throws Exception {
        assertThat(ImageDownloader.isPublicAddress(InetAddress.getByName(value))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///etc/passwd", "ftp://example.com/image.jpg", "https://example.com:8443/a",
            "http://user:pass@example.com/a", "https://example.com/a#fragment", "http:///image", "not a URL"})
    void rejectsInvalidSources(String source) {
        assertThatThrownBy(() -> ImageDownloader.checkedUri(source)).isInstanceOf(IOException.class);
    }

    @Test
    void checksRedirectDestinationBeforeOpeningAnotherConnection() throws Exception {
        var client = mock(CloseableHttpClient.class);
        var redirect = new BasicClassicHttpResponse(302);
        redirect.setHeader("Location", "http://127.0.0.1/secret");
        when(client.executeOpen(isNull(), any(), isNull())).thenReturn(redirect);
        try (var downloader = new ImageDownloader(client)) {
            assertThatThrownBy(() -> downloader.download("https://images.example.com/photo.jpg"))
                    .isInstanceOf(IOException.class).hasMessageContaining("not public");
        }
        verify(client, times(1)).executeOpen(isNull(), any(), isNull());
    }

    @Test
    void limitsEvenUnknownLengthResponseBodies() throws Exception {
        var client = mock(CloseableHttpClient.class);
        var response = new BasicClassicHttpResponse(200);
        var request = new AtomicReference<HttpGet>();
        var body = new ByteArrayInputStream(new byte[ImageDownloader.MAX_BYTES + 2]) {
            @Override public void close() {
                assertThat(request.get().isCancelled()).as("abort before response entity closes/drains").isTrue();
            }
        };
        response.setEntity(new BasicHttpEntity(body, -1, ContentType.IMAGE_PNG));
        when(client.executeOpen(isNull(), any(), isNull())).thenAnswer(invocation -> {
            request.set(invocation.getArgument(1));
            return response;
        });
        try (var downloader = new ImageDownloader(client)) {
            assertThatThrownBy(() -> downloader.download("https://images.example.com/photo.jpg"))
                    .isInstanceOf(IOException.class).hasMessageContaining("byte limit");
        }
    }

    @Test
    void returnsSuccessfulImageBytesAndRefusesNonImageContent() throws Exception {
        var client = mock(CloseableHttpClient.class);
        var image = new BasicClassicHttpResponse(200);
        image.setEntity(new BasicHttpEntity(new ByteArrayInputStream(new byte[] {1, 2}), 2, ContentType.IMAGE_PNG));
        var html = new BasicClassicHttpResponse(200);
        html.setEntity(new BasicHttpEntity(new ByteArrayInputStream(new byte[] {3}), 1, ContentType.TEXT_HTML));
        when(client.executeOpen(isNull(), any(), isNull())).thenReturn(image, html);
        try (var downloader = new ImageDownloader(client)) {
            assertThat(downloader.download("https://images.example.com/photo.jpg")).containsExactly(1, 2);
            assertThatThrownBy(() -> downloader.download("https://images.example.com/not-image"))
                    .isInstanceOf(IOException.class).hasMessageContaining("not an image");
        }
    }

    @Test
    void checksEveryResolvedAddressAndRejectsMixedPublicPrivateAnswers() throws Exception {
        try (var downloader = new ImageDownloader(mock(CloseableHttpClient.class))) {
            assertThatThrownBy(() -> downloader.resolvePublic(() -> new InetAddress[] {
                    InetAddress.getByName("8.8.8.8"), InetAddress.getByName("127.0.0.1")}))
                    .isInstanceOf(UnknownHostException.class).hasMessageContaining("not public");
        }
    }

    @Test
    void boundsSlowDnsLookupsEvenWhenPlatformResolutionIgnoresInterrupts() throws Exception {
        var release = new CountDownLatch(1);
        Callable<InetAddress[]> slowLookup = () -> {
            boolean done = false;
            while (!done) {
                try { release.await(); done = true; }
                catch (InterruptedException ignored) { /* Model a platform resolver ignoring cancellation. */ }
            }
            return new InetAddress[] {InetAddress.getByName("8.8.8.8")};
        };
        try (var downloader = new ImageDownloader(mock(CloseableHttpClient.class))) {
            assertThatThrownBy(() -> downloader.resolvePublic(slowLookup)).isInstanceOf(UnknownHostException.class)
                    .hasMessageContaining("timed out");
            assertThatThrownBy(() -> downloader.resolvePublic(slowLookup)).isInstanceOf(UnknownHostException.class)
                    .hasMessageContaining("timed out");
            assertThatThrownBy(() -> downloader.resolvePublic(slowLookup)).isInstanceOf(UnknownHostException.class)
                    .hasMessageContaining("busy");
        } finally {
            release.countDown();
        }
    }

}
