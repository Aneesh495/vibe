# Vibe Performance, Benchmarks, and Latency Analysis

This document details the benchmarking methodology, uncoordinated arrival scheduling, throughput measurements, and latency percentiles across Vibe's transport, durability, and delivery subsystems.

## 1. Benchmarking Methodology: Avoiding Coordinated Omission

Standard load testing clients issue requests in a closed loop (`send -> wait for reply -> send next`). When the server experiences a latency stall (such as a disk fsync or GC pause), the client stops sending, artificially hiding the true latency penalty experienced by external clients during that stall.

To produce accurate latency distributions, `VibeLoadClient` enforces **uncoordinated arrival scheduling**:
- Requests are scheduled to arrive at fixed target intervals (`targetInterArrivalNanos`) derived from the target throughput.
- If a previous request is delayed, subsequent arrivals still record their latency measured from their scheduled arrival wall-clock time to acknowledgment.
- Measures full end-to-end enqueue-to-durable-commit latency under concurrent load.

## 2. Benchmark Results Summary

### Reproducible microbenchmarks

The checked-in [JMH smoke report](../reports/benchmarks/jmh-smoke.txt)
verifies the benchmark methods execute, but does not contain JMH timing
samples or independently support operations-per-second claims. The full
launcher respects each benchmark's declared configuration. In particular,
the Ratis trial uses three warmup iterations of three seconds, five
measurement iterations of three seconds, and two JVM forks. Each sample
must return a successful application command. The trial runs a real
three-member Ratis cluster on one host over loopback with local storage;
it is not a multi-host network RTT or independent-disk benchmark.

### Historical load-client output

The [raw checked-in load report](../reports/benchmarks/load-client-output.txt)
records 1,000 offered messages, 417 committed messages and 583 errors over
2.48 seconds (168.0 committed messages/s). Its recorded latency percentiles
are p50 25.05 ms, p95 29.60 ms, p99 33.62 ms and maximum 38.49 ms. This is a
partial-success run, not a 1,000-message successful durability benchmark.
Report errors and test environment alongside any new throughput result.

## 3. Backpressure and Memory Footprint

To prevent memory leaks under slow consumer conditions:
- **Connection Mailbox Cap**: Each `UserSession` enforces a ceiling of 2048 pending frames or 4 MiB of unsent data.
- **Signal Dropping**: Non-durable signals (typing status, presence pings) are safely dropped when pending count exceeds threshold, logging dropped signal metrics.
- **Slow Consumer Eviction**: If durable message fanout pushes an unresponsive client beyond the mailbox limit, the connection is cleanly closed with `ErrorCode.OVERLOAD_SLOW_CONSUMER`. The client preserves its last acknowledged sequence cursor and catches up upon reconnecting.

## 4. Reproducing Benchmarks

Run the complete benchmark suite and generate fresh evidence reports:
```bash
make benchmark
```
Raw outputs are generated in `reports/benchmarks/load-client-output.txt` and `reports/benchmarks/jmh-smoke.txt`.
