package com.ownsudo.security;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class PlatformAdminApiKeyFilterTest {

    private static final String ADMIN_KEY = "ownagent-admin-test-key";

    @Test
    void rejectsLegacyApiRequestWithoutAdminKey() throws Exception {
        PlatformAdminApiKeyFilter filter = new PlatformAdminApiKeyFilter(ADMIN_KEY);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/agents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(401, response.getStatus());
        verifyNoInteractions(chain);
    }

    @Test
    void acceptsLegacyApiRequestWithValidAdminKey() throws Exception {
        PlatformAdminApiKeyFilter filter = new PlatformAdminApiKeyFilter(ADMIN_KEY);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/agents");
        request.addHeader(PlatformAdminApiKeyFilter.HEADER_NAME, ADMIN_KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
    }

    @Test
    void failsClosedWhenAdminKeyIsNotConfigured() throws Exception {
        PlatformAdminApiKeyFilter filter = new PlatformAdminApiKeyFilter("");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/agents");
        request.addHeader(PlatformAdminApiKeyFilter.HEADER_NAME, ADMIN_KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(503, response.getStatus());
        verifyNoInteractions(chain);
    }

    @Test
    void keepsHealthAndAgentApiRoutesOutsidePlatformAdminFilter() throws Exception {
        PlatformAdminApiKeyFilter filter = new PlatformAdminApiKeyFilter("");
        FilterChain chain = mock(FilterChain.class);

        MockHttpServletRequest health = new MockHttpServletRequest("GET", "/api/health");
        filter.doFilter(health, new MockHttpServletResponse(), chain);

        MockHttpServletRequest agent = new MockHttpServletRequest("GET", "/api/v1/identity");
        filter.doFilter(agent, new MockHttpServletResponse(), chain);

        verify(chain, times(2)).doFilter(any(), any());
    }
}
