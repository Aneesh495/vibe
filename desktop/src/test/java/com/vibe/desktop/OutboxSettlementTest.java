package com.vibe.desktop;

import com.vibe.desktop.model.DesktopState;
import com.vibe.domain.entity.ConversationType;
import com.vibe.protocol.FrameHeader;
import com.vibe.protocol.FrameType;
import com.vibe.protocol.ProtocolConstants;
import com.vibe.protocol.payload.CommandPayload;
import com.vibe.protocol.payload.CommandResultPayload;
import com.vibe.protocol.payload.CommandType;
import com.vibe.sdk.client.VibeClient;
import com.vibe.sdk.config.VibeClientConfig;
import com.vibe.sdk.storage.MessageDeliveryStatus;
import com.vibe.server.VibeServer;
import com.vibe.server.VibeServerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxSettlementTest {
    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    // The real standalone server commits normally. This fixture suppresses
    // fanout and holds the actual command result until the Swing model is loaded.
    private static final class ReceiptOnlyProxy implements AutoCloseable {
        final ServerSocket listener;
        final ExecutorService workers = Executors.newCachedThreadPool();
        final java.util.Set<Socket> peers = ConcurrentHashMap.newKeySet();
        final AtomicBoolean armed = new AtomicBoolean();
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicLong selected = new AtomicLong(-1);
        final CompletableFuture<CommandResultPayload> receipt = new CompletableFuture<>();
        final CountDownLatch release = new CountDownLatch(1);

        ReceiptOnlyProxy(int upstreamPort) throws IOException {
            listener = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
            workers.submit(() -> {
                while (!closed.get()) {
                    Socket downstream = null;
                    try {
                        downstream = listener.accept();
                        Socket upstream = new Socket(InetAddress.getLoopbackAddress(), upstreamPort);
                        peers.add(downstream);
                        peers.add(upstream);
                        Socket client = downstream;
                        workers.submit(() -> relay(client, upstream, true));
                        workers.submit(() -> relay(upstream, client, false));
                    } catch (IOException error) {
                        if (downstream != null) closePeer(downstream);
                        if (!closed.get()) receipt.completeExceptionally(error);
                    }
                }
            });
        }

        void disconnectPeers() {
            for (Socket peer : peers) closePeer(peer);
        }

        private void closePeer(Socket socket) {
            peers.remove(socket);
            try { socket.close(); } catch (IOException ignored) { }
        }

        private void relay(Socket source, Socket target, boolean toServer) {
            try {
                var input = source.getInputStream();
                var output = target.getOutputStream();
                while (!closed.get()) {
                    byte[] headerBytes = input.readNBytes(ProtocolConstants.HEADER_SIZE);
                    if (headerBytes.length == 0) return;
                    if (headerBytes.length != ProtocolConstants.HEADER_SIZE)
                        throw new IOException("Short fixture header");
                    var header = FrameHeader.decode(ByteBuffer.wrap(headerBytes));
                    byte[] body = input.readNBytes(header.payloadLength());
                    if (body.length != header.payloadLength()) throw new IOException("Short fixture body");
                    if (armed.get() && toServer && header.type() == FrameType.COMMAND) {
                        var command = CommandPayload.decode(ByteBuffer.wrap(body));
                        if (command.commandType() == CommandType.SEND_MESSAGE)
                            selected.compareAndSet(-1, header.correlationId());
                    }
                    if (armed.get() && !toServer) {
                        if (header.type() == FrameType.CONVERSATION_EVENT) continue;
                        if (header.type() == FrameType.COMMAND_RESULT && header.correlationId() == selected.get()) {
                            receipt.complete(CommandResultPayload.decode(ByteBuffer.wrap(body)));
                            if (!release.await(8, TimeUnit.SECONDS))
                                throw new IOException("Fixture receipt not released");
                        }
                    }
                    output.write(headerBytes);
                    output.write(body);
                    output.flush();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException ignoredOnClosure) {
            } catch (RuntimeException invalid) {
                receipt.completeExceptionally(invalid);
            } finally {
                closePeer(source);
                closePeer(target);
            }
        }

        public void close() throws Exception {
            closed.set(true);
            release.countDown();
            listener.close();
            disconnectPeers();
            workers.shutdownNow();
            if (!workers.awaitTermination(5, TimeUnit.SECONDS))
                throw new IOException("Fixture proxy workers did not stop");
        }
    }

    @Test
    @Timeout(30)
    void receiptOnlyBackgroundSettlementRefreshesSelectedConversation(@TempDir Path directory) throws Exception {
        int tcp = freePort();
        int ws = freePort();
        try (VibeServer server = new VibeServer(VibeServerConfig.builder()
                .mode(VibeServerConfig.ServerMode.STANDALONE).tcpPort(tcp).wsPort(ws)
                .tlsEnabled(false).storageDir(directory.resolve("server")).deliveryLanes(2).build())) {
            server.start();
            try (var proxy = new ReceiptOnlyProxy(tcp)) {
                var cfg = VibeClientConfig.builder().host("127.0.0.1").port(proxy.listener.getLocalPort())
                        .tlsEnabled(false).deviceId("desktop-receipt-only").storageDir(directory.resolve("client"))
                        .reconnectInitialDelayMs(60_000).reconnectMaxDelayMs(60_000).build();
                UUID convId;
                try (VibeClient first = new VibeClient(cfg)) {
                    first.start().get(5, TimeUnit.SECONDS);
                    assertThat(first.register("receiptmodel", "fixture-pass", "Receipt", "Model", "avatar.png")
                            .get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                    assertThat(first.createConversation(ConversationType.GROUP, "Receipt-only",
                            List.of(first.authenticatedUserId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                    convId = first.storage().getAllConversations().getFirst().conversationId();
                    proxy.disconnectPeers();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (first.isConnected() && System.nanoTime() < deadline) Thread.sleep(10);
                    assertThat(first.isConnected()).isFalse();
                    assertThat(first.sendMessage(convId, "durable offline draft", null)
                            .get(5, TimeUnit.SECONDS).assignedSeq()).isZero();
                    assertThat(first.storage().getPendingOutbox()).hasSize(1);
                }
                proxy.armed.set(true);
                try (VibeClient reopened = new VibeClient(cfg)) {
                    DesktopState model = new DesktopState();
                    SwingUtilities.invokeAndWait(() -> model.setClient(reopened));
                    reopened.start().get(5, TimeUnit.SECONDS);
                    assertThat(reopened.login("receiptmodel", "fixture-pass").get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
                    var real = proxy.receipt.get(5, TimeUnit.SECONDS);
                    assertThat(real.isSuccess()).isTrue();
                    var conversation = reopened.storage().getConversation(convId).orElseThrow();
                    SwingUtilities.invokeAndWait(() -> model.selectConversation(conversation));
                    SwingUtilities.invokeAndWait(() -> {});
                    SwingUtilities.invokeAndWait(() -> assertThat(model.getMessageListModel().getElementAt(0).status())
                            .isEqualTo(MessageDeliveryStatus.PENDING_OUTBOX));
                    proxy.release.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (!reopened.storage().getPendingOutbox().isEmpty() && System.nanoTime() < deadline)
                        Thread.sleep(10);
                    assertThat(reopened.storage().getPendingOutbox()).isEmpty();
                    assertThat(reopened.storage().getMessages(convId, 10, 0).getFirst().status())
                            .isEqualTo(MessageDeliveryStatus.COMMITTED);
                    // No explicit UI reload or event fanout is allowed.
                    boolean refreshed = false;
                    while (System.nanoTime() < deadline && !refreshed) {
                        var displayed = new java.util.concurrent.atomic.AtomicReference<MessageDeliveryStatus>();
                        SwingUtilities.invokeAndWait(() -> displayed.set(model.getMessageListModel()
                                .getElementAt(0).status()));
                        refreshed = displayed.get() == MessageDeliveryStatus.COMMITTED;
                        if (!refreshed) Thread.sleep(10);
                    }
                    assertThat(refreshed).as("The actual receipt should refresh the pending desktop row").isTrue();
                    SwingUtilities.invokeAndWait(() -> assertThat(model.getMessageListModel().getElementAt(0).seqNumber())
                            .isEqualTo(real.assignedSeq()));
                    assertThat(server.stateMachine().getMessages(convId, 1, 10)).hasSize(1);
                }
            }
        }
    }
}
