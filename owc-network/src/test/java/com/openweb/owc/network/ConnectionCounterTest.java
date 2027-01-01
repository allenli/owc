package com.openweb.owc.network;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ConnectionCounterTest {

    @Test
    void respectsMaximumAndReleases() {
        ConnectionCounter counter = new ConnectionCounter(2);
        assertThat(counter.tryAcquire()).isTrue();
        assertThat(counter.tryAcquire()).isTrue();
        assertThat(counter.tryAcquire()).isFalse();
        assertThat(counter.active()).isEqualTo(2);
        counter.release();
        assertThat(counter.active()).isEqualTo(1);
        assertThat(counter.tryAcquire()).isTrue();
        assertThat(counter.active()).isEqualTo(2);
    }

    @Test
    void recordsRejections() {
        ConnectionCounter counter = new ConnectionCounter(1);
        counter.tryAcquire();
        counter.tryAcquire();
        counter.recordRejected();
        assertThat(counter.rejectedCount()).isEqualTo(1);
    }
}
