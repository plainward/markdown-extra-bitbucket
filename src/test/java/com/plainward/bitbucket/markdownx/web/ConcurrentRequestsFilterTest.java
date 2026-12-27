package com.plainward.bitbucket.markdownx.web;

import com.atlassian.bitbucket.auth.AuthenticationContext;
import com.atlassian.bitbucket.user.ApplicationUser;
import org.junit.jupiter.api.Test;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConcurrentRequestsFilterTest {

    private final ThreadLocal<ApplicationUser> current = new ThreadLocal<>();
    private final AuthenticationContext auth = mock(AuthenticationContext.class);
    private final ConcurrentRequestsFilter filter = new ConcurrentRequestsFilter(auth);
    private final HttpServletResponse resp = mock(HttpServletResponse.class);

    private ApplicationUser user(int id) {
        ApplicationUser user = mock(ApplicationUser.class);
        when(user.getId()).thenReturn(id);
        return user;
    }

    private static HttpServletRequest request(String method) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getMethod()).thenReturn(method);
        return req;
    }

    @Test
    void refusesTheSeventhRequestOfOneUserOnlyUntilAnAnswerIsSent() throws Exception {
        when(auth.getCurrentUser()).thenAnswer(i -> current.get());
        ApplicationUser alice = user(1);
        ApplicationUser bob = user(2);
        int limit = ConcurrentRequestsFilter.MAX_PER_USER;
        CountDownLatch inside = new CountDownLatch(limit);
        CountDownLatch send = new CountDownLatch(1);
        FilterChain slow = (q, r) -> {
            inside.countDown();
            try {
                send.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new ServletException(e);
            }
        };
        ExecutorService threads = Executors.newFixedThreadPool(limit);
        try {
            List<Future<?>> answers = new ArrayList<>();
            for (int i = 0; i < limit; i++) {
                HttpServletRequest post = request("POST");
                answers.add(threads.submit(() -> {
                    current.set(alice);
                    filter.doFilter(post, resp, slow);
                    return null;
                }));
            }
            assertTrue(inside.await(10, TimeUnit.SECONDS));
            FilterChain chain = mock(FilterChain.class);
            current.set(alice);
            filter.doFilter(request("POST"), resp, chain);
            verify(resp).sendError(eq(503), anyString());
            verifyNoInteractions(chain);
            filter.doFilter(request("GET"), resp, chain);
            current.set(bob);
            filter.doFilter(request("POST"), resp, chain);
            verify(chain, times(2)).doFilter(any(), any());
            send.countDown();
            for (Future<?> answer : answers) {
                answer.get(10, TimeUnit.SECONDS);
            }
            current.set(alice);
            filter.doFilter(request("POST"), resp, chain);
            verify(chain, times(3)).doFilter(any(), any());
            assertEquals(0, filter.usersNow());
        } finally {
            send.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    void anErrorGivesThePlaceBack() {
        ApplicationUser alice = user(1);
        when(auth.getCurrentUser()).thenReturn(alice);
        FilterChain broken = (q, r) -> {
            throw new ServletException("broken");
        };
        for (int i = 0; i < 20; i++) {
            assertThrows(ServletException.class, () -> filter.doFilter(request("POST"), resp, broken));
        }
        assertEquals(0, filter.usersNow());
    }

    @Test
    void withoutAUserOnlyReadingGetsThrough() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        for (String method : new String[]{"POST", "PUT", "DELETE"}) {
            HttpServletRequest req = request(method);
            filter.doFilter(req, resp, chain);
            verify(req, never()).getInputStream();
        }
        verify(resp, times(3)).sendError(eq(403), anyString());
        verifyNoInteractions(chain);
        filter.doFilter(request("GET"), resp, chain);
        verify(chain).doFilter(any(), any());
    }
}
