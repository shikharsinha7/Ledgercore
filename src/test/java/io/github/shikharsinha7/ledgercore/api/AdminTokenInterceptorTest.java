package io.github.shikharsinha7.ledgercore.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.shikharsinha7.ledgercore.domain.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** The admin token check on its own. No database, no Spring context. */
class AdminTokenInterceptorTest {

    @Test
    void theRightBearerTokenPasses() {
        assertThat(new AdminTokenInterceptor("s3cret").preHandle(request("Bearer s3cret"), new MockHttpServletResponse(),
                new Object())).isTrue();
    }

    @Test
    void anythingElseIs401() {
        AdminTokenInterceptor check = new AdminTokenInterceptor("s3cret");

        for (String header : new String[] {null, "", "s3cret", "Bearer", "Bearer ", "Bearer s3cre", "Bearer s3cret2",
                "bearer s3cret", "Basic s3cret"}) {
            assertThat(refusal(check, header)).as("Authorization: " + header).isEqualTo(ErrorCode.UNAUTHENTICATED);
        }
    }

    /** With no token configured, nothing opens the admin endpoints, an empty token included. */
    @Test
    void withNoTokenConfiguredEveryRequestIsRefused() {
        AdminTokenInterceptor check = new AdminTokenInterceptor("");

        assertThat(refusal(check, "Bearer ")).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(refusal(check, null)).isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    private static ErrorCode refusal(AdminTokenInterceptor check, String header) {
        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> check.preHandle(request(header), new MockHttpServletResponse(), new Object()));
        assertThat(refused).as("refused: " + header).isNotNull();
        return refused.problem().code();
    }

    private static MockHttpServletRequest request(String authorization) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/admin/reconcile");
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        return request;
    }
}
