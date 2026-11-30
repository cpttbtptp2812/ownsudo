package com.ownsudo.security;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class PlatformApiKeyFilterTest {
    private static final String KEY = "platform-test-key";

    @Test
    void rejectsLegacyApiRequestsWithoutKey() throws Exception {
        var filter = new PlatformApiKeyFilter(KEY);
        var request = new MockHttpServletRequest("GET", "/api/agents");
        var response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(request, response, chain);
        assertEquals(401, response.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void rejectsWrongKey() throws Exception {
        var filter = new PlatformApiKeyFilter(KEY);
        var request = new MockHttpServletRequest("POST", "/api/settings/config");
        request.addHeader(PlatformApiKeyFilter.HEADER_NAME, "wrong-key");
        var response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(request, response, chain);
        assertEquals(401, response.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void acceptsCorrectKey() throws Exception {
        var filter = new PlatformApiKeyFilter(KEY);
        var request = new MockHttpServletRequest("GET", "/api/platform/identity");
        request.addHeader(PlatformApiKeyFilter.HEADER_NAME, KEY);
        var response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(request, response, chain);
        verify(chain).doFilter(request, response);
    }

    @Test
    void failsClosedWhenServerKeyIsMissing() throws Exception {
        var filter = new PlatformApiKeyFilter(" ");
        var request = new MockHttpServletRequest("GET", "/api/agents");
        request.addHeader(PlatformApiKeyFilter.HEADER_NAME, KEY);
        var response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(request, response, chain);
        assertEquals(503, response.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void leavesHealthAgentApiAndCorsPreflightOutsidePlatformGate() throws Exception {
        var filter = new PlatformApiKeyFilter(KEY);
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(new MockHttpServletRequest("GET", "/api/health"), new MockHttpServletResponse(), chain);
        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/identity"), new MockHttpServletResponse(), chain);
        filter.doFilter(new MockHttpServletRequest("OPTIONS", "/api/agents"), new MockHttpServletResponse(), chain);
        verify(chain, times(3)).doFilter(any(), any());
    }
}
