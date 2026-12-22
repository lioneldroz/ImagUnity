package com.imagunity.relay.access;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.relay.common.RelayException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** Échecs de signature comptés par adresse. Adresses de documentation. */
class RequestLimitsTest {

    private final RequestLimits limits = new RequestLimits(new RateLimiter(Clock.fixed(Instant.now(), ZoneOffset.UTC)),
            new RateLimitProperties(600, 120, 2));

    private static MockHttpServletRequest from(String address) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(address);
        return request;
    }

    private boolean refused(String address) {
        try {
            limits.checkFailures(from(address));
            return false;
        } catch (RelayException e) {
            return true;
        }
    }

    @Test
    void anIpv6NetworkIsCountedAsOneAddress() {
        limits.failed(from("2001:db8:1:2::1"));
        assertThat(refused("2001:db8:1:2::1")).isFalse();
        limits.failed(from("2001:db8:1:2:a:b:c:d"));

        assertThat(refused("2001:db8:1:2:ffff::7")).as("même réseau /64").isTrue();
        assertThat(refused("2001:db8:1:3::1")).as("autre réseau").isFalse();
    }

    @Test
    void ipv4AddressesAreCountedOneByOne() {
        for (String address : new String[] {"203.0.113.7", "illisible:"}) {
            limits.failed(from(address));
            limits.failed(from(address));
            assertThat(refused(address)).isTrue();
        }
        assertThat(refused("203.0.113.8")).isFalse();
        assertThat(refused("::ffff:203.0.113.7")).as("la même adresse, écrite en IPv6").isTrue();
        assertThat(refused("::ffff:203.0.113.8")).isFalse();
    }
}
