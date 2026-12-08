package io.github.shikharsinha7.ledgercore.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** Addresses as literals, so no test depends on DNS. */
class WebhookUrlsTest {

    private final WebhookUrls urls = new WebhookUrls(false);

    @ParameterizedTest
    @ValueSource(strings = {"https://93.184.215.14/hooks", "http://8.8.8.8:8080/x", "https://[2606:4700::1111]/h",
            "http://[64:ff9b::808:808]/x"})   // NAT64 for 8.8.8.8: public
    void aPublicAddressIsAllowed(String url) {
        assertThat(urls.refusal(url)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1:8080/admin/reconcile",   // loopback: this very server
            "http://[::1]/x",
            "http://10.0.0.5/x", "http://172.16.0.1/x", "http://192.168.1.1/x",   // private networks
            "http://169.254.169.254/latest/meta-data/",   // link-local: a cloud's metadata service
            "http://100.64.0.1/x",                        // shared address space (carrier-grade NAT)
            "http://0.0.0.0/x",
            "http://224.0.0.1/x",                         // multicast
            "http://[fd00::1]/x",                         // IPv6 unique local
            "http://[fe80::1]/x",                         // IPv6 link-local
            "http://[::ffff:10.0.0.5]/x",                 // IPv4 inside IPv6, judged as IPv4: mapped,
            "http://[::10.0.0.5]/x",                      // compatible,
            "http://[64:ff9b::a00:5]/x",                  // and NAT64 (64:ff9b::10.0.0.5)
            "http://[::]/x"})                             // any-local
    void anInternalAddressIsRefused(String url) {
        assertThat(urls.refusal(url)).hasValueSatisfying(why -> assertThat(why).contains("not a public address"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://93.184.215.14/x", "file:///etc/passwd", "93.184.215.14/x", "javascript:alert(1)",
            "http:///x", "https://user:pw@93.184.215.14/x", "http://exa mple.com/"})
    void aUrlThatIsNotAPlainHttpUrlIsRefused(String url) {
        assertThat(urls.refusal(url)).isPresent();
    }

    @Test
    void aHostThatDoesNotResolveIsRefused() {
        assertThat(urls.refusal("https://no-such-host.invalid/hooks")).hasValue("has a host that doesn't resolve");
    }

    @Test
    void loopbackIsAllowedOnlyWhenTheTestsAskForIt() {
        assertThat(new WebhookUrls(true).refusal("http://127.0.0.1:9999/x")).isEmpty();
        assertThat(new WebhookUrls(true).refusal("http://10.0.0.5/x")).isPresent();
        assertThat(urls.refusal("http://127.0.0.1:9999/x")).isPresent();
    }
}
