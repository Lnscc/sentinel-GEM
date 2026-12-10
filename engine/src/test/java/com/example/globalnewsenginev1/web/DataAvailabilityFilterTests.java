package com.example.globalnewsenginev1.web;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class DataAvailabilityFilterTests {
    @Test
    void publishesOneConsistentServerWindowEvenForErrorResponses() throws Exception {
        var response = new MockHttpServletResponse();
        var now = Instant.parse("2026-12-06T12:00:00Z");
        var filter = new DataAvailabilityFilter(new RetentionWindow(Clock.fixed(now, ZoneOffset.UTC)));
        filter.doFilter(new MockHttpServletRequest("GET", "/statistics"), response,
                (request, result) -> ((jakarta.servlet.http.HttpServletResponse) result).setStatus(400));
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getHeader("X-Data-Available-From")).isEqualTo("2026-11-29T12:00:00Z");
        assertThat(response.getHeader("X-Data-Available-To")).isEqualTo(now.toString());
        assertThat(response.getHeader("X-Data-Retention-Hours")).isEqualTo("168");
    }
}
