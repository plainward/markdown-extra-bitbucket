package com.plainward.bitbucket.markdownx.web;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * Limits the body of requests to this app's REST API before anything parses it.
 * The longest PlantUML source is 50,000 characters, at most 300,000 bytes in JSON.
 */
public class RequestSizeFilter implements Filter {

    static final int MAX_BODY_BYTES = 400_000;

    @Override
    public void init(FilterConfig config) {
        // nothing to set up
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse resp, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest request = (HttpServletRequest) req;
        long length = request.getContentLengthLong();
        if (length > MAX_BODY_BYTES) {
            ((HttpServletResponse) resp).sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "Request is too large");
            return;
        }
        // With Transfer-Encoding the stated length does not count, whatever it says.
        if (request.getHeader("Transfer-Encoding") != null || length < 0 && hasBody(request)) {
            // The size would be known only after reading, and this runs before Bitbucket checks who
            // asks: anyone could hold a thread by sending slowly. Browsers always tell the length.
            ((HttpServletResponse) resp).sendError(HttpServletResponse.SC_LENGTH_REQUIRED, "Content-Length is required");
            return;
        }
        chain.doFilter(request, resp);
    }

    private static boolean hasBody(HttpServletRequest request) {
        return !("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()) || "OPTIONS".equals(request.getMethod()));
    }

    @Override
    public void destroy() {
        // nothing to release
    }
}
