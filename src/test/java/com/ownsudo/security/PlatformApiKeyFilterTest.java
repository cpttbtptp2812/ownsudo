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
        PlatformApiKeyFilter filter = new PlatformApiKeyFilter(KEY);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/agents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(401, response.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void rejectsWrongKey() throws Exception {
        PlatformApiKeyFilter filter = new PlatformApiKeyFilter(KEY);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/settings/config");
        request.addHeader(PlatformApiKeyFilter.HEADER_NAME, "wrong-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(401, response.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void acceptsCorrectKey() throws Exception {
        PlatformApiKeyFilter filter = new PlatformApiKeyFilter(KEY);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/platform/identity");
        request.addHeader(PlatformApiKeyFilter.HEADER_NAME, KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
    }

    @Test
    void failsClosedWhenServerKeyIsNotConfigured() throws Exception {
        PlatformApiKeyFilter filter = new PlatformApiKeyFilter(" ");
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/agents");
        request.addHeader(PlatformApiKeyFilter.HEADER_NAME, KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(503, response.getStatus());
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void keepsHealthAndAgentApiOutsidePlatformKeyGate() throws Exception {
        PlatformApiKeyFilter filter = new PlatformApiKeyFilter(KEY);
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse healthResponse = new MockHttpServletResponse();
        MockHttpServletResponse agentResponse = new MockHttpServletResponse();

        filter.doFilter(new MockHttpServletRequest("GET", "/api/health"), healthResponse, chain);
        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/identity"), agentResponse, chain);

        verify(chain, times(2)).doFilter(any(), any());
    }

    @Test
    void allowsCorsPreflightWithoutPlatformKey() throws Exception {
        PlatformApiKeyFilter filter = new PlatformApiKeyFilter(KEY);
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/agents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
    }
}
