package com.ownsudo.security;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class WorkerApiKeyFilterTest {

    private static final String WORKER_KEY = "w".repeat(64);

    @Test
    void rejectsWorkerRequestWithoutSeparateWorkerKey() throws Exception {
        WorkerApiKeyFilter filter = new WorkerApiKeyFilter(WORKER_KEY);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/worker/actions/claim");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(401, response.getStatus());
        verifyNoInteractions(chain);
    }

    @Test
    void rejectsWorkerRequestWhenKeyIsNotConfigured() throws Exception {
        WorkerApiKeyFilter filter = new WorkerApiKeyFilter("");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/worker/actions/claim");
        request.addHeader("X-OwnAgent-Worker-Key", WORKER_KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(503, response.getStatus());
        verifyNoInteractions(chain);
    }

    @Test
    void acceptsWorkerRequestWithValidSeparateKey() throws Exception {
        WorkerApiKeyFilter filter = new WorkerApiKeyFilter(WORKER_KEY);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/worker/actions/claim");
        request.addHeader("X-OwnAgent-Worker-Key", WORKER_KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
    }

    @Test
    void doesNotFilterNonWorkerAgentApiRoutes() throws Exception {
        WorkerApiKeyFilter filter = new WorkerApiKeyFilter("");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/actions");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
    }
}
