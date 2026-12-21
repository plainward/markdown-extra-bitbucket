package com.plainward.bitbucket.markdownx.web;

import org.junit.jupiter.api.Test;

import javax.servlet.FilterChain;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RequestSizeFilterTest {

    private final RequestSizeFilter filter = new RequestSizeFilter();
    private final HttpServletRequest req = mock(HttpServletRequest.class);
    private final HttpServletResponse resp = mock(HttpServletResponse.class);
    private final FilterChain chain = mock(FilterChain.class);

    @Test
    void rejectsLargeBodyBeforeReadingIt() throws Exception {
        when(req.getContentLengthLong()).thenReturn((long) RequestSizeFilter.MAX_BODY_BYTES + 1);
        filter.doFilter(req, resp, chain);
        verify(resp).sendError(eq(413), anyString());
        verify(chain, never()).doFilter(any(), any());
        verify(req, never()).getInputStream();
    }

    @Test
    void passesNormalRequestUnchanged() throws Exception {
        when(req.getContentLengthLong()).thenReturn(100L);
        filter.doFilter(req, resp, chain);
        verify(chain).doFilter(req, resp);
    }

    @Test
    void refusesBodyOfUnknownLengthWithoutReadingIt() throws Exception {
        when(req.getContentLengthLong()).thenReturn(-1L);
        when(req.getMethod()).thenReturn("POST");
        filter.doFilter(req, resp, chain);
        when(req.getMethod()).thenReturn("GET");
        when(req.getHeader("Transfer-Encoding")).thenReturn("chunked");
        filter.doFilter(req, resp, chain);
        verify(resp, times(2)).sendError(eq(411), anyString());
        verify(chain, never()).doFilter(any(), any());
        verify(req, never()).getInputStream();
    }

    @Test
    void refusesTransferEncodingEvenWithAStatedLength() throws Exception {
        when(req.getContentLengthLong()).thenReturn(10L);
        when(req.getMethod()).thenReturn("POST");
        when(req.getHeader("Transfer-Encoding")).thenReturn("chunked");
        filter.doFilter(req, resp, chain);
        verify(resp).sendError(eq(411), anyString());
        verify(chain, never()).doFilter(any(), any());
        verify(req, never()).getInputStream();
    }

    @Test
    void passesReadingOfSettings() throws Exception {
        when(req.getContentLengthLong()).thenReturn(-1L);
        when(req.getMethod()).thenReturn("GET");
        filter.doFilter(req, resp, chain);
        verify(chain).doFilter(req, resp);
    }
}
