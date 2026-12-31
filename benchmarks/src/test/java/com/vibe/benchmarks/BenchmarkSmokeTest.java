package com.vibe.benchmarks;

import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Fork;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.vibe.domain.state.CommandExecutionResult;
import com.vibe.protocol.ErrorCode;

class BenchmarkSmokeTest {

    @Test
    void testRatisBenchmarkUsesMeasuredTrialsRatherThanSmokeDefaults() {
        var warmup = RatisDurabilityBenchmark.class.getAnnotation(Warmup.class);
        var measurement = RatisDurabilityBenchmark.class.getAnnotation(Measurement.class);
        var fork = RatisDurabilityBenchmark.class.getAnnotation(Fork.class);
        assertThat(warmup.iterations()).isGreaterThanOrEqualTo(3);
        assertThat(warmup.time()).isGreaterThanOrEqualTo(3);
        assertThat(warmup.timeUnit()).isEqualTo(TimeUnit.SECONDS);
        assertThat(measurement.iterations()).isGreaterThanOrEqualTo(5);
        assertThat(measurement.time()).isGreaterThanOrEqualTo(3);
        assertThat(measurement.timeUnit()).isEqualTo(TimeUnit.SECONDS);
        assertThat(fork.value()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void testRatisBenchmarkRejectsFailedOperation() {
        var rejected = CommandExecutionResult.failure(ErrorCode.UNKNOWN_ERROR, "synthetic failure");
        assertThatThrownBy(() -> RatisDurabilityBenchmark.requireSuccessful(rejected))
                .isInstanceOf(IllegalStateException.class);
        var ok = CommandExecutionResult.success(1L, new byte[0]);
        assertThat(RatisDurabilityBenchmark.requireSuccessful(ok)).isSameAs(ok);
    }

    @Test
    void testDomainCommandCodecBenchmarkExecution() {
        DomainCommandCodecBenchmark bench = new DomainCommandCodecBenchmark();
        bench.setup();

        assertThat(bench.benchEncodeSendMessage()).isNotNull();
        assertThat(bench.benchDecodeSendMessage()).isNotNull();
        assertThat(bench.benchEncodeCreateConversation()).isNotNull();
        assertThat(bench.benchDecodeCreateConversation()).isNotNull();
    }

    @Test
    void testFrameCodecBenchmarkExecution() {
        FrameCodecBenchmark bench = new FrameCodecBenchmark();
        bench.setup();

        assertThat(bench.benchEncodeFrame()).isNotNull();
        assertThat(bench.benchComputeCRC32C()).isNotZero();
        assertThat(bench.benchDecodeFrame()).isNotNull();
    }

    @Test
    void testWalAppendBenchmarkExecution() throws Exception {
        WalAppendBenchmark bench = new WalAppendBenchmark();
        bench.setupTrial();
        try {
            Long index = bench.benchWalAppend();
            assertThat(index).isNotNull().isGreaterThan(0L);
        } finally {
            bench.teardownTrial();
        }
    }

    @Test
    void testLocalDurabilityBenchmarkExecution() throws Exception {
        LocalDurabilityBenchmark bench = new LocalDurabilityBenchmark();
        bench.setupTrial();
        try {
            var res = bench.benchDurableMessageExecution();
            assertThat(res).isNotNull();
            assertThat(res.isSuccess()).isTrue();
        } finally {
            bench.teardownTrial();
        }
    }

    @Test
    void testRatisDurabilityBenchmarkExecution() throws Exception {
        RatisDurabilityBenchmark bench = new RatisDurabilityBenchmark();
        bench.setupTrial();
        try {
            var res = bench.benchRatisQuorumCommit();
            assertThat(res).isNotNull();
            assertThat(res.isSuccess()).isTrue();
        } finally {
            bench.teardownTrial();
        }
    }
}
