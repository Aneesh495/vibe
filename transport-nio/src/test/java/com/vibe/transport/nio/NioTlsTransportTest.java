package com.vibe.transport.nio;

import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import java.io.ByteArrayOutputStream;
import java.nio.channels.WritableByteChannel;
import java.util.Arrays;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NioTlsTransportTest {

    private NioServerTransport server;
    private NioClientTransport clientTransport;

    @AfterEach
    void tearDown() {
        if (clientTransport != null) {
            clientTransport.stop();
        }
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void testTlsHandshakeAndSecureFrameEcho(@TempDir Path tempDir) throws Exception {
        String password = "vibe-test-password";
        KeyStore serverKeyStore = TlsContextFactory.generateDevKeyStore(tempDir, password);
        Path trustStorePath = tempDir.resolve("truststore.p12");
        KeyStore clientTrustStore = TlsContextFactory.loadKeyStore(trustStorePath, password.toCharArray());

        SSLContext serverSsl = TlsContextFactory.createSSLContext(serverKeyStore, password.toCharArray(), null);
        SSLContext clientSsl = TlsContextFactory.createSSLContext(null, null, clientTrustStore);

        BlockingQueue<Frame> serverReceived = new LinkedBlockingQueue<>();
        BlockingQueue<Frame> clientReceived = new LinkedBlockingQueue<>();

        server = new NioServerTransport(
                "127.0.0.1",
                0,
                2,
                (conn, frame) -> {
                    serverReceived.offer(frame);
                    conn.send(Frame.create(FrameType.COMMAND_RESULT, frame.correlationId() + 500, frame.payload()));
                },
                null,
                serverSsl,
                ForkJoinPool.commonPool()
        );
        server.start();

        clientTransport = new NioClientTransport(clientSsl, ForkJoinPool.commonPool());
        clientTransport.start();

        NioConnection clientConn = clientTransport.connect(
                "127.0.0.1",
                server.boundPort(),
                (conn, frame) -> clientReceived.offer(frame),
                null
        ).get(5, TimeUnit.SECONDS);

        assertThat(clientConn).isNotNull();

        byte[] securePayload = "Encrypted TLS 1.3 payload".getBytes(StandardCharsets.UTF_8);
        clientConn.send(Frame.create(FrameType.COMMAND, 777L, ByteBuffer.wrap(securePayload)));

        Frame sFrame = serverReceived.poll(5, TimeUnit.SECONDS);
        assertThat(sFrame).isNotNull();
        assertThat(sFrame.correlationId()).isEqualTo(777L);

        Frame cFrame = clientReceived.poll(5, TimeUnit.SECONDS);
        assertThat(cFrame).isNotNull();
        assertThat(cFrame.correlationId()).isEqualTo(1277L);

        byte[] cPayload = new byte[cFrame.payloadLength()];
        cFrame.payload().get(cPayload);
        assertThat(cPayload).isEqualTo(securePayload);
    }

    private static final class ControlledWire implements WritableByteChannel {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private int allowance = Integer.MAX_VALUE;
        void limit(int count) { allowance = count; }
        @Override public int write(ByteBuffer src) {
            int n = Math.min(src.remaining(), allowance);
            byte[] data = new byte[n];
            src.get(data);
            bytes.writeBytes(data);
            allowance -= n;
            return n;
        }
        byte[] take() {
            byte[] data = bytes.toByteArray();
            bytes.reset();
            return data;
        }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
    }

    @Test
    void partialTlsRecordSurvivesZeroWriteAndEmptyPlaintextRetry(@TempDir Path tempDir) throws Exception {
        String password = "vibe-test-password";
        KeyStore keys = TlsContextFactory.generateDevKeyStore(tempDir, password);
        KeyStore trust = TlsContextFactory.loadKeyStore(tempDir.resolve("truststore.p12"), password.toCharArray());
        SSLEngine serverEngine = TlsContextFactory.createSSLContext(keys, password.toCharArray(), null).createSSLEngine();
        SSLEngine clientEngine = TlsContextFactory.createSSLContext(null, null, trust).createSSLEngine("localhost", 443);
        serverEngine.setUseClientMode(false);
        clientEngine.setUseClientMode(true);
        SslEngineHandler serverHandler = new SslEngineHandler(serverEngine, Runnable::run);
        SslEngineHandler clientHandler = new SslEngineHandler(clientEngine, Runnable::run);
        ControlledWire toServer = new ControlledWire();
        ControlledWire toClient = new ControlledWire();
        clientHandler.beginHandshake();
        serverHandler.beginHandshake();
        clientHandler.processHandshakeStatus(toServer, clientEngine.getHandshakeStatus());
        serverHandler.processHandshakeStatus(toClient, serverEngine.getHandshakeStatus());
        for (int i = 0; i < 100; i++) {
            byte[] c = toServer.take();
            byte[] s = toClient.take();
            if (c.length != 0) serverHandler.unwrap(toClient, ByteBuffer.wrap(c), ignored -> {});
            if (s.length != 0) clientHandler.unwrap(toServer, ByteBuffer.wrap(s), ignored -> {});
            if (clientHandler.isHandshakeFinished() && serverHandler.isHandshakeFinished()
                    && c.length == 0 && s.length == 0) break;
        }
        assertThat(clientHandler.isHandshakeFinished()).isTrue();
        assertThat(serverHandler.isHandshakeFinished()).isTrue();
        // A single TLS record consumes all the plaintext but cannot finish
        // writing ciphertext. The retry must send only the pending suffix.
        byte[] data = new byte[1024];
        Arrays.fill(data, (byte) 0x5a);
        ByteBuffer plaintext = ByteBuffer.wrap(data);
        toServer.limit(17);
        assertThat(clientHandler.wrap(plaintext, toServer)).isFalse();
        assertThat(plaintext.hasRemaining()).isFalse();
        assertThat(clientHandler.hasPendingOutput()).isTrue();
        toServer.limit(Integer.MAX_VALUE);
        assertThat(clientHandler.wrap(plaintext, toServer)).isTrue();
        assertThat(clientHandler.hasPendingOutput()).isFalse();
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        serverHandler.unwrap(toClient, ByteBuffer.wrap(toServer.take()), plain -> {
            byte[] part = new byte[plain.remaining()];
            plain.get(part);
            decoded.writeBytes(part);
        });
        assertThat(decoded.toByteArray()).isEqualTo(data);
    }

    @Test
    void coalescedTlsRecordsGrowInputBuffer(@TempDir Path tempDir) throws Exception {
        verifyCoalescedTlsRecords(tempDir, 0);
    }

    @Test
    void partialTlsRecordSurvivesInputGrowth(@TempDir Path tempDir) throws Exception {
        verifyCoalescedTlsRecords(tempDir, 137);
    }

    private void verifyCoalescedTlsRecords(Path tempDir, int prefix) throws Exception {
        String password = "vibe-test-password";
        KeyStore keys = TlsContextFactory.generateDevKeyStore(tempDir, password);
        KeyStore trust = TlsContextFactory.loadKeyStore(tempDir.resolve("truststore.p12"), password.toCharArray());
        SSLEngine serverEngine = TlsContextFactory.createSSLContext(keys, password.toCharArray(), null).createSSLEngine();
        SSLEngine clientEngine = TlsContextFactory.createSSLContext(null, null, trust).createSSLEngine("localhost", 443);
        serverEngine.setUseClientMode(false);
        clientEngine.setUseClientMode(true);
        SslEngineHandler serverHandler = new SslEngineHandler(serverEngine, Runnable::run);
        SslEngineHandler clientHandler = new SslEngineHandler(clientEngine, Runnable::run);
        ControlledWire toServer = new ControlledWire();
        ControlledWire toClient = new ControlledWire();
        clientHandler.beginHandshake();
        serverHandler.beginHandshake();
        clientHandler.processHandshakeStatus(toServer, clientEngine.getHandshakeStatus());
        serverHandler.processHandshakeStatus(toClient, serverEngine.getHandshakeStatus());
        for (int i = 0; i < 100; i++) {
            byte[] c = toServer.take();
            byte[] s = toClient.take();
            if (c.length != 0) serverHandler.unwrap(toClient, ByteBuffer.wrap(c), ignored -> {});
            if (s.length != 0) clientHandler.unwrap(toServer, ByteBuffer.wrap(s), ignored -> {});
            if (clientHandler.isHandshakeFinished() && serverHandler.isHandshakeFinished()
                    && c.length == 0 && s.length == 0) break;
        }
        assertThat(clientHandler.isHandshakeFinished()).isTrue();
        assertThat(serverHandler.isHandshakeFinished()).isTrue();

        byte[] data = new byte[100 * 1024];
        new java.util.Random(149).nextBytes(data);
        ByteBuffer plaintext = ByteBuffer.wrap(data);
        assertThat(clientHandler.wrap(plaintext, toServer)).isTrue();
        assertThat(plaintext.hasRemaining()).isFalse();
        byte[] ciphertext = toServer.take();
        assertThat(ciphertext.length).isGreaterThan(100 * 1024);

        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        SslEngineHandler.PlainTextConsumer collect = plain -> {
            byte[] part = new byte[plain.remaining()];
            plain.get(part);
            decoded.writeBytes(part);
        };
        if (prefix > 0) {
            serverHandler.unwrap(toClient, ByteBuffer.wrap(ciphertext, 0, prefix), collect);
            assertThat(decoded.size()).isZero();
        }
        // A rejected oversized append must not consume input or discard a held record.
        ByteBuffer oversized = ByteBuffer.allocate(2 * 1024 * 1024 + 1);
        assertThatThrownBy(() -> serverHandler.unwrap(toClient, oversized, collect))
                .isInstanceOf(IllegalStateException.class);
        assertThat(oversized.position()).isZero();
        serverHandler.unwrap(toClient, ByteBuffer.wrap(ciphertext, prefix, ciphertext.length - prefix), collect);
        assertThat(decoded.toByteArray()).isEqualTo(data);
        assertThat(serverHandler.unwrap(toClient, ByteBuffer.allocate(0), collect)).isTrue();
        assertThat(decoded.toByteArray()).isEqualTo(data);
    }

    @Test
    void testUntrustedCertificateRejection(@TempDir Path tempDir, @TempDir Path otherTempDir) throws Exception {
        String password = "vibe-test-password";
        KeyStore serverKeyStore = TlsContextFactory.generateDevKeyStore(tempDir, password);

        // Generate a completely different, unrelated CA/truststore
        TlsContextFactory.generateDevKeyStore(otherTempDir, password);
        Path otherTrustStorePath = otherTempDir.resolve("truststore.p12");
        KeyStore untrustedStore = TlsContextFactory.loadKeyStore(otherTrustStorePath, password.toCharArray());

        SSLContext serverSsl = TlsContextFactory.createSSLContext(serverKeyStore, password.toCharArray(), null);
        SSLContext untrustedClientSsl = TlsContextFactory.createSSLContext(null, null, untrustedStore);

        server = new NioServerTransport(
                "127.0.0.1",
                0,
                1,
                (conn, frame) -> {},
                null,
                serverSsl,
                ForkJoinPool.commonPool()
        );
        server.start();

        clientTransport = new NioClientTransport(untrustedClientSsl, ForkJoinPool.commonPool());
        clientTransport.start();

        CompletableFuture<NioConnection> connFuture = clientTransport.connect(
                "127.0.0.1",
                server.boundPort(),
                (conn, frame) -> {},
                null
        );

        // Untrusted cert should fail connection
        assertThatThrownBy(() -> connFuture.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class);
    }
}
