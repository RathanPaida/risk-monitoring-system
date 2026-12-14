package com.rathan.riskmonitor.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RequestIdFilterTest {

    private final RequestIdFilter filter = new RequestIdFilter();

    private String run(MockHttpServletRequest request, MockHttpServletResponse response) throws Exception {
        AtomicReference<String> seenInChain = new AtomicReference<>();
        filter.doFilter(request, response, new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                seenInChain.set(MDC.get(RequestIdFilter.MDC_KEY));
            }
        });
        return seenInChain.get();
    }

    @Test
    @DisplayName("Propagates a well-formed caller id to the MDC and the response")
    void propagatesCallerId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/alerts");
        request.addHeader(RequestIdFilter.HEADER, "smoke-test-42");
        MockHttpServletResponse response = new MockHttpServletResponse();

        String inChain = run(request, response);

        assertThat(inChain).isEqualTo("smoke-test-42");
        assertThat(response.getHeader(RequestIdFilter.HEADER)).isEqualTo("smoke-test-42");
        assertThat(MDC.get(RequestIdFilter.MDC_KEY)).isNull();
        assertThat(RequestIdFilter.currentRequestId()).isEqualTo("n/a");
    }

    @Test
    @DisplayName("Generates an id when absent and replaces values that could forge log lines")
    void replacesMissingOrUnsafeIds() throws Exception {
        MockHttpServletResponse generated = new MockHttpServletResponse();
        String id = run(new MockHttpServletRequest("GET", "/"), generated);
        assertThat(id).matches("[0-9a-f-]{36}");
        assertThat(generated.getHeader(RequestIdFilter.HEADER)).isEqualTo(id);

        MockHttpServletRequest hostile = new MockHttpServletRequest("GET", "/");
        hostile.addHeader(RequestIdFilter.HEADER, "abc\n2026-01-01 ERROR forged entry");
        String replaced = run(hostile, new MockHttpServletResponse());
        assertThat(replaced).doesNotContain("forged").matches("[0-9a-f-]{36}");
    }
}
