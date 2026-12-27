package com.plainward.bitbucket.markdownx.web;

import com.atlassian.bitbucket.auth.AuthenticationContext;
import com.atlassian.bitbucket.user.ApplicationUser;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;

import javax.inject.Inject;
import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Limits how many diagrams one user may be asking for at the same time, from the request until the
 * answer is sent. Pictures from the cache count too: each answer may take a few megabytes.
 * Whoever is not signed in may only read the settings.
 */
public class ConcurrentRequestsFilter implements Filter {

    /** Twice PlantUmlService.MAX_RENDERS_PER_USER. A page asks for one diagram at a time. */
    static final int MAX_PER_USER = 6;

    private final AuthenticationContext authenticationContext;
    private final Map<Integer, Integer> running = new ConcurrentHashMap<>();

    @Inject
    public ConcurrentRequestsFilter(@ComponentImport AuthenticationContext authenticationContext) {
        this.authenticationContext = authenticationContext;
    }

    @Override
    public void init(FilterConfig config) {
        // nothing to set up
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse resp, FilterChain chain)
            throws IOException, ServletException {
        String method = ((HttpServletRequest) req).getMethod();
        if ("GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method)) {
            chain.doFilter(req, resp);
            return;
        }
        ApplicationUser user = authenticationContext.getCurrentUser();
        if (user == null) {
            // Refused by the REST resources as well, but only after the body has been parsed.
            ((HttpServletResponse) resp).sendError(HttpServletResponse.SC_FORBIDDEN, "Authentication required");
            return;
        }
        if (running.merge(user.getId(), 1, Integer::sum) > MAX_PER_USER) {
            leave(user.getId());
            // The page tries again after a second, see plantuml-enhancer.js.
            ((HttpServletResponse) resp).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Too many diagrams at once");
            return;
        }
        try {
            chain.doFilter(req, resp);
        } finally {
            leave(user.getId());
        }
    }

    private void leave(int user) {
        running.computeIfPresent(user, (key, count) -> count > 1 ? count - 1 : null);
    }

    int usersNow() {
        return running.size();
    }

    @Override
    public void destroy() {
        // nothing to release
    }
}
