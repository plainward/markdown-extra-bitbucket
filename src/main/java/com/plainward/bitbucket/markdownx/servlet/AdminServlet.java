package com.plainward.bitbucket.markdownx.servlet;

import com.atlassian.bitbucket.auth.AuthenticationContext;
import com.atlassian.bitbucket.permission.Permission;
import com.atlassian.bitbucket.permission.PermissionService;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.atlassian.sal.api.auth.LoginUriProvider;

import javax.inject.Inject;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Serves the MarkdownX admin page to system administrators only.
 * The page itself is static; settings are read and written through
 * {@code /rest/markdownx/1.0/settings}, which enforces the same check.
 */
public class AdminServlet extends HttpServlet {

    static final String TEMPLATE = "/templates/admin.html";
    static final String SCRIPT = "/static/markdownx-admin/admin.js";
    static final String HASH_PLACEHOLDER = "@ADMIN_JS_HASH@";

    private final AuthenticationContext authenticationContext;
    private final PermissionService permissionService;
    private final LoginUriProvider loginUriProvider;

    @Inject
    public AdminServlet(@ComponentImport AuthenticationContext authenticationContext,
                        @ComponentImport PermissionService permissionService,
                        @ComponentImport LoginUriProvider loginUriProvider) {
        this.authenticationContext = authenticationContext;
        this.permissionService = permissionService;
        this.loginUriProvider = loginUriProvider;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authenticationContext.isAuthenticated()) {
            resp.sendRedirect(loginUriProvider.getLoginUri(currentUri(req)).toASCIIString());
            return;
        }
        if (!permissionService.hasGlobalPermission(Permission.SYS_ADMIN)) {
            resp.sendError(HttpServletResponse.SC_FORBIDDEN, "System admin access required");
            return;
        }

        byte[] template = read(TEMPLATE);
        byte[] script = read(SCRIPT);
        if (template == null || script == null) {
            resp.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Admin page not found");
            return;
        }
        // Files under /s/ are cached for a year, so a changed script needs a new URL.
        byte[] page = new String(template, StandardCharsets.UTF_8)
                .replace(HASH_PLACEHOLDER, "mdx" + sha256(script).substring(0, 16))
                .getBytes(StandardCharsets.UTF_8);

        resp.setContentType("text/html");
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setHeader("Cache-Control", "no-store");
        resp.setHeader("X-Content-Type-Options", "nosniff");
        resp.setHeader("X-Frame-Options", "SAMEORIGIN");
        resp.getOutputStream().write(page);
    }

    private static byte[] read(String resource) throws IOException {
        try (InputStream in = AdminServlet.class.getResourceAsStream(resource)) {
            return in == null ? null : in.readAllBytes();
        }
    }

    private static String sha256(byte[] data) {
        try {
            return String.format("%064x", new BigInteger(1, MessageDigest.getInstance("SHA-256").digest(data)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static URI currentUri(HttpServletRequest req) {
        StringBuffer url = req.getRequestURL();
        if (req.getQueryString() != null) {
            url.append('?').append(req.getQueryString());
        }
        return URI.create(url.toString());
    }
}
