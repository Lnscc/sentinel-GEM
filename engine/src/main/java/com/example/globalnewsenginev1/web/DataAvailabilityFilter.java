package com.example.globalnewsenginev1.web;

import com.example.globalnewsenginev1.retention.RetentionWindow;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
public class DataAvailabilityFilter extends OncePerRequestFilter {
    private final RetentionWindow retention;

    public DataAvailabilityFilter(RetentionWindow retention) {
        this.retention = retention;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var now = retention.now();
        response.setHeader("X-Data-Available-From", now.minus(RetentionWindow.PERIOD).toString());
        response.setHeader("X-Data-Available-To", now.toString());
        response.setHeader("X-Data-Retention-Hours", "168");
        chain.doFilter(request, response);
    }
}
