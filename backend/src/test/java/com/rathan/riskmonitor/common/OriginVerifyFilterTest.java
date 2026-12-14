package com.rathan.riskmonitor.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class OriginVerifyFilterTest {

    private static MockHttpServletResponse run(OriginVerifyFilter filter, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    @Test
    @DisplayName("Requests carrying the CloudFront token pass through")
    void allowsCloudFrontRequests() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/alerts");
        request.addHeader(OriginVerifyFilter.HEADER, "s3cr3t-token");

        assertThat(run(new OriginVerifyFilter("s3cr3t-token"), request).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("Direct requests without or with a wrong token are rejected")
    void rejectsDirectAccess() throws Exception {
        OriginVerifyFilter filter = new OriginVerifyFilter("s3cr3t-token");

        MockHttpServletResponse missing = run(filter, new MockHttpServletRequest("GET", "/api/alerts"));
        assertThat(missing.getStatus()).isEqualTo(403);
        assertThat(missing.getContentAsString()).contains("Direct access to the origin is not allowed");

        MockHttpServletRequest wrong = new MockHttpServletRequest("GET", "/swagger-ui.html");
        wrong.addHeader(OriginVerifyFilter.HEADER, "guess");
        assertThat(run(filter, wrong).getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("Health probes and unconfigured environments are not checked")
    void exemptions() throws Exception {
        assertThat(run(new OriginVerifyFilter("s3cr3t-token"),
                new MockHttpServletRequest("GET", "/actuator/health/liveness")).getStatus()).isEqualTo(200);
        assertThat(run(new OriginVerifyFilter(""),
                new MockHttpServletRequest("GET", "/api/alerts")).getStatus()).isEqualTo(200);
        assertThat(run(new OriginVerifyFilter(null),
                new MockHttpServletRequest("GET", "/api/alerts")).getStatus()).isEqualTo(200);
    }
}
