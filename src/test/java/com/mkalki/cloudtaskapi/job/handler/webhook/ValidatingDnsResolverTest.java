package com.mkalki.cloudtaskapi.job.handler.webhook;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The resolver is the DNS-rebinding defence: it judges every answer, every time. */
class ValidatingDnsResolverTest {

    private static InetAddress ip(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal);
    }

    private static ValidatingDnsResolver resolverAnswering(InetAddress... answer) {
        return new ValidatingDnsResolver(host -> answer, AddressPolicy.strict());
    }

    @Test
    void publicAddressesPassThroughUnchanged() throws Exception {
        InetAddress[] answer = {ip("8.8.8.8"), ip("1.1.1.1")};

        assertThat(resolverAnswering(answer).resolve("example.test")).containsExactly(answer);
    }

    @Test
    void aPrivateAddressIsRefused() throws Exception {
        assertThatThrownBy(() -> resolverAnswering(ip("10.0.0.1")).resolve("internal.test"))
                .isInstanceOf(BlockedAddressException.class)
                .isInstanceOf(UnknownHostException.class);
    }

    @Test
    void oneBadAddressAmongGoodOnesRefusesTheWholeAnswer() throws Exception {
        assertThatThrownBy(() -> resolverAnswering(ip("8.8.8.8"), ip("169.254.169.254")).resolve("mixed.test"))
                .isInstanceOf(BlockedAddressException.class);
    }

    @Test
    void everyLookupIsJudgedAgainSoARebindingNameIsCaughtOnItsSecondAnswer() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ValidatingDnsResolver resolver = new ValidatingDnsResolver(
                host -> new InetAddress[]{calls.getAndIncrement() == 0 ? ip("8.8.8.8") : ip("10.0.0.1")},
                AddressPolicy.strict());

        assertThat(resolver.resolve("rebind.test")).hasSize(1);
        assertThatThrownBy(() -> resolver.resolve("rebind.test")).isInstanceOf(BlockedAddressException.class);
    }

    @Test
    void theErrorMessageDoesNotRevealTheAddress() throws Exception {
        assertThatThrownBy(() -> resolverAnswering(ip("10.1.2.3")).resolve("internal.test"))
                .hasMessageNotContaining("10.1.2.3");
    }

    @Test
    void anEmptyAnswerIsAnOrdinaryUnknownHost() {
        ValidatingDnsResolver resolver = new ValidatingDnsResolver(host -> new InetAddress[0], AddressPolicy.strict());

        assertThatThrownBy(() -> resolver.resolve("nothing.test"))
                .isInstanceOf(UnknownHostException.class)
                .isNotInstanceOf(BlockedAddressException.class);
    }

    @Test
    void aLookupFailureIsPassedOn() {
        ValidatingDnsResolver resolver = new ValidatingDnsResolver(host -> {
            throw new UnknownHostException(host);
        }, AddressPolicy.strict());

        assertThatThrownBy(() -> resolver.resolve("gone.test"))
                .isInstanceOf(UnknownHostException.class)
                .isNotInstanceOf(BlockedAddressException.class);
    }

    @Test
    void theHostAndPortFormThatApacheCallsAlsoChecksEveryAddress() throws Exception {
        List<InetSocketAddress> allowed = resolverAnswering(ip("8.8.8.8")).resolve("example.test", 443);

        assertThat(allowed).hasSize(1);
        assertThat(allowed.get(0).getPort()).isEqualTo(443);
        assertThatThrownBy(() -> resolverAnswering(ip("127.0.0.1")).resolve("local.test", 80))
                .isInstanceOf(BlockedAddressException.class);
    }
}
