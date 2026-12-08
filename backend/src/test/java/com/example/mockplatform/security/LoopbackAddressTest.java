package com.example.mockplatform.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LoopbackAddressTest {

    @Test
    void recognisesLoopbackClientAddresses() {
        assertThat(LoopbackAddress.isRemoteAddress("127.0.0.1")).isTrue();
        assertThat(LoopbackAddress.isRemoteAddress("127.0.0.2")).isTrue();
        assertThat(LoopbackAddress.isRemoteAddress("localhost")).isTrue();
        assertThat(LoopbackAddress.isRemoteAddress("::1")).isTrue();
        assertThat(LoopbackAddress.isRemoteAddress("0:0:0:0:0:0:0:1")).isTrue();
        assertThat(LoopbackAddress.isRemoteAddress("::ffff:127.0.0.1")).isTrue();
    }

    @Test
    void rejectsRemoteOrUnknownClientAddresses() {
        assertThat(LoopbackAddress.isRemoteAddress("10.1.2.3")).isFalse();
        assertThat(LoopbackAddress.isRemoteAddress("192.168.1.20")).isFalse();
        assertThat(LoopbackAddress.isRemoteAddress("not-an-address")).isFalse();
        assertThat(LoopbackAddress.isRemoteAddress(null)).isFalse();
        assertThat(LoopbackAddress.isRemoteAddress(" ")).isFalse();
    }
}
