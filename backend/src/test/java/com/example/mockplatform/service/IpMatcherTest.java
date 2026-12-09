package com.example.mockplatform.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IpMatcherTest {

    @Test
    void blankConditionMatchesEveryPeer() {
        assertThat(IpMatcher.matches(null, "127.0.0.1")).isTrue();
        assertThat(IpMatcher.matches("  ", "127.0.0.1")).isTrue();
        assertThat(IpMatcher.normalize("  ")).isNull();
    }

    @Test
    void exactAddressOnlyMatchesTheSamePeer() {
        assertThat(IpMatcher.matches("127.0.0.2", "127.0.0.2")).isTrue();
        assertThat(IpMatcher.matches("127.0.0.2", "127.0.0.1")).isFalse();
        assertThat(IpMatcher.matches("127.0.0.1", null)).isFalse();
    }

    @Test
    void cidrBlocksMatchAnyAddressInsideTheNetwork() {
        assertThat(IpMatcher.matches("10.0.0.0/8", "10.20.30.40")).isTrue();
        assertThat(IpMatcher.matches("10.0.0.0/8", "11.0.0.1")).isFalse();
        assertThat(IpMatcher.matches("192.168.1.128/25", "192.168.1.200")).isTrue();
        assertThat(IpMatcher.matches("192.168.1.128/25", "192.168.1.10")).isFalse();
    }

    @Test
    void multipleSeparatedAddressesMatchWhenAnyTokenMatches() {
        String spec = IpMatcher.normalize("127.0.0.9, 127.0.0.2;10.0.0.0/30");
        assertThat(spec).isEqualTo("127.0.0.9,127.0.0.2,10.0.0.0/30");
        assertThat(IpMatcher.matches(spec, "127.0.0.2")).isTrue();
        assertThat(IpMatcher.matches(spec, "10.0.0.2")).isTrue();
        assertThat(IpMatcher.matches(spec, "10.0.0.8")).isFalse();
    }

    @Test
    void ipv4MappedIpv6PeersMatchPlainIpv4Tokens() {
        assertThat(IpMatcher.matches("127.0.0.2", "::ffff:127.0.0.2")).isTrue();
        assertThat(IpMatcher.matches("127.0.0.2", "::ffff:127.0.0.3")).isFalse();
    }

    @Test
    void hostnamesAndInvalidCidrsAreRejectedAtSaveTime() {
        assertThatThrownBy(() -> IpMatcher.normalize("localhost"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IpMatcher.normalize("10.0.0.0/33"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IpMatcher.normalize("10.0.0.0/8/9"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IpMatcher.normalize("10.0.0.256"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
