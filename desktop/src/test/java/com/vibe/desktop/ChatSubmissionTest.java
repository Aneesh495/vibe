package com.vibe.desktop;

import com.vibe.desktop.model.DesktopState;
import com.vibe.desktop.ui.ChatThreadPanel;
import com.vibe.domain.command.DomainCommandCodec;
import com.vibe.domain.command.SendMessageCommand;
import com.vibe.domain.entity.ConversationType;
import com.vibe.sdk.client.VibeClient;
import com.vibe.sdk.config.VibeClientConfig;
import com.vibe.sdk.storage.MessageDeliveryStatus;
import com.vibe.sdk.storage.SqliteClientStorage;
import com.vibe.server.VibeServer;
import com.vibe.server.VibeServerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.*;
import java.awt.Component;
import java.awt.Container;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

class ChatSubmissionTest {
    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static <T extends Component> T find(Container root, Class<T> type) {
        for (Component child : root.getComponents()) {
            if (type.isInstance(child)) return type.cast(child);
            if (child instanceof Container c) {
                T match = find(c, type);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static JButton sendButton(Container root) {
        for (Component child : root.getComponents()) {
            if (child instanceof JButton button && "Send".equals(button.getText())) return button;
            if (child instanceof Container c) {
                JButton result = sendButton(c);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static boolean labelContains(Container root, String content) {
        for (Component child : root.getComponents()) {
            if (child instanceof JLabel label && label.getText() != null && label.getText().contains(content)) {
                return true;
            }
            if (child instanceof Container c && labelContains(c, content)) return true;
        }
        return false;
    }

    @Test
    void failedLocalTransactionKeepsDraftAndOfflineRetryQueuesExactReply(@TempDir Path dir) throws Exception {
        int tcp = freePort();
        int ws = freePort();
        VibeServer server = new VibeServer(VibeServerConfig.builder()
                .mode(VibeServerConfig.ServerMode.STANDALONE).tcpPort(tcp).wsPort(ws)
                .tlsEnabled(false).storageDir(dir.resolve("server")).deliveryLanes(2).build());
        server.start();
        boolean stopped = false;
        try (VibeClient client = new VibeClient(VibeClientConfig.builder()
                .host("127.0.0.1").port(tcp).tlsEnabled(false).deviceId("desktop-reply-test")
                .storageDir(dir.resolve("client")).build())) {
            client.start().get(5, TimeUnit.SECONDS);
            assertThat(client.register("desktopuser", "fixture-pass", "Desktop", "Fixture", "avatar.png")
                    .get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            assertThat(client.createConversation(ConversationType.GROUP, "Draft test",
                    List.of(client.authenticatedUserId())).get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            var conv = client.storage().getAllConversations().get(0);
            assertThat(client.sendMessage(conv.conversationId(), "Parent", null)
                    .get(5, TimeUnit.SECONDS).isSuccess()).isTrue();
            var parent = client.storage().getMessages(conv.conversationId(), 10, 0).get(0);
            DesktopState state = new DesktopState();
            AtomicReference<ChatThreadPanel> panelRef = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> {
                state.setClient(client);
                panelRef.set(new ChatThreadPanel(state));
            });
            SwingUtilities.invokeAndWait(() -> state.selectConversation(conv));
            SwingUtilities.invokeAndWait(() -> {});
            ChatThreadPanel panel = panelRef.get();
            JTextField input = find(panel, JTextField.class);
            JButton send = sendButton(panel);
            JList<?> messages = find(panel, JList.class);
            assertThat(input).isNotNull();
            assertThat(send).isNotNull();
            assertThat(messages).isNotNull();
            String db = "jdbc:sqlite:" + client.storage().databasePath().toAbsolutePath();
            try (var conn = DriverManager.getConnection(db); var stmt = conn.createStatement()) {
                stmt.execute("CREATE TRIGGER reject_desktop_outbox BEFORE INSERT ON outbox "
                        + "BEGIN SELECT RAISE(ABORT, 'fixture desktop outbox rejected'); END");
            }
            SwingUtilities.invokeAndWait(() -> {
                messages.setSelectedIndex(0);
                ((JMenuItem) messages.getComponentPopupMenu().getComponent(0)).doClick();
                input.setText("Keep this draft");
                send.doClick();
            });
            SwingUtilities.invokeAndWait(() -> {});
            String draftAfterFailure = input.getText();
            boolean errorAfterFailure = labelContains(panel, "Not saved");
            var before = client.storage().getMessages(conv.conversationId(), 10, 0);
            var outboxBefore = client.storage().getPendingOutbox();
            try (var conn = DriverManager.getConnection(db); var stmt = conn.createStatement()) {
                stmt.execute("DROP TRIGGER reject_desktop_outbox");
            }
            try (var foreignStore = new SqliteClientStorage(dir.resolve("foreign"), "other-account")) {
                assertThatThrownBy(() -> client.submitMessage(conv.conversationId(), "wrong account", null,
                        parent.messageId(), foreignStore)).isInstanceOf(IllegalStateException.class);
                assertThat(client.storage().getMessages(conv.conversationId(), 10, 0)).hasSize(1);
                assertThat(client.storage().getPendingOutbox()).isEmpty();
                assertThat(foreignStore.getPendingOutbox()).isEmpty();
            }
            server.close();
            stopped = true;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (client.isConnected() && System.nanoTime() < deadline) Thread.sleep(20);
            assertThat(client.isConnected()).isFalse();
            assertThat(client.authenticatedUserId()).isNotNull();
            // Re-entering text only on the old broken implementation allows
            // both the failure and positive-control assertions to be observed.
            SwingUtilities.invokeAndWait(() -> {
                if (input.getText().isEmpty()) input.setText("Keep this draft");
                send.doClick();
            });
            SwingUtilities.invokeAndWait(() -> {});
            SwingUtilities.invokeAndWait(() -> {});
            var pending = client.storage().getPendingOutbox();
            assertThat(pending).hasSize(1);
            var command = (SendMessageCommand) DomainCommandCodec.decode(ByteBuffer.wrap(pending.get(0).payload()));
            assertSoftly(soft -> {
                soft.assertThat(draftAfterFailure).as("Failed local save keeps the original draft").isEqualTo("Keep this draft");
                soft.assertThat(errorAfterFailure).as("Failure is visible beside the composer").isTrue();
                soft.assertThat(before).hasSize(1);
                soft.assertThat(outboxBefore).isEmpty();
                soft.assertThat(input.getText()).as("Successful durable acceptance clears the draft").isEmpty();
                soft.assertThat(command.replyToMessageId()).as("Failed attempt keeps the reply target").isEqualTo(parent.messageId());
                soft.assertThat(command.content()).isEqualTo("Keep this draft");
                soft.assertThat(state.getMessageListModel().size()).isEqualTo(2);
                soft.assertThat(state.getMessageListModel().getElementAt(1).status())
                        .isEqualTo(MessageDeliveryStatus.PENDING_OUTBOX);
            });
        } finally {
            if (!stopped) server.close();
        }
    }

    private static JMenuItem menuItem(JList<?> messages,String text) {
        for (Component c:messages.getComponentPopupMenu().getComponents())
            if (c instanceof JMenuItem item && text.equals(item.getText())) return item;
        return null;
    }

    private static void await(java.util.function.BooleanSupplier condition) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        var matched=new java.util.concurrent.atomic.AtomicBoolean();
        do {
            SwingUtilities.invokeAndWait(() -> matched.set(condition.getAsBoolean()));
            if (matched.get()) return;
            Thread.sleep(20);
        } while (System.nanoTime()<end);
        assertThat(matched.get()).isTrue();
    }

    private static void edit(VibeClient owner,java.util.UUID conv,java.util.UUID message,long correlation,
                             String text) throws Exception {
        var cmd=new com.vibe.domain.command.EditMessageCommand(java.util.UUID.randomUUID(),
                System.currentTimeMillis(),owner.authenticatedUserId(),owner.config().deviceId(),
                "desktop-edit-"+java.util.UUID.randomUUID(),message,conv,text);
        var encoded=cmd.encode(); byte[] payload=new byte[encoded.remaining()]; encoded.get(payload);
        var frame=com.vibe.protocol.Frame.create(com.vibe.protocol.FrameType.COMMAND,correlation,
                new com.vibe.protocol.payload.CommandPayload(com.vibe.protocol.payload.CommandType.EDIT_MESSAGE,
                        cmd.clientMessageId(),conv,payload).encode());
        assertThat(com.vibe.protocol.payload.CommandResultPayload.decode(
                owner.sendRequest(frame,correlation).get(5,TimeUnit.SECONDS).payload().duplicate()).isSuccess()).isTrue();
    }

    @Test
    void desktopSelectedRefreshUsesRealOfflineEditAndDiscardsStaleUiCompletion(@TempDir Path dir) throws Exception {
        int tcp=freePort(),ws=freePort();
        try (var server=new VibeServer(VibeServerConfig.builder().mode(VibeServerConfig.ServerMode.STANDALONE)
                .tcpPort(tcp).wsPort(ws).tlsEnabled(false).storageDir(dir.resolve("server")).deliveryLanes(2).build())) {
            server.start();
            var ownerCfg=VibeClientConfig.builder().host("127.0.0.1").port(tcp).tlsEnabled(false)
                    .deviceId("desktop-refresh-owner").storageDir(dir.resolve("owner")).build();
            var readerCfg=VibeClientConfig.builder().host("127.0.0.1").port(tcp).tlsEnabled(false)
                    .deviceId("desktop-refresh-reader").storageDir(dir.resolve("reader")).build();
            try (var owner=new VibeClient(ownerCfg)) {
                owner.start().get(5,TimeUnit.SECONDS);
                var auth=owner.register("desktoprefresh","fixture-pass","Desktop","Refresh","").get(5,TimeUnit.SECONDS);
                assertThat(auth.isSuccess()).isTrue();
                assertThat(owner.createConversation(ConversationType.GROUP,"Refresh fixture",List.of(auth.userId()))
                        .get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                var conv=owner.storage().getAllConversations().getFirst();
                java.util.UUID changed,unchanged,switched;
                long before;
                try (var reader=new VibeClient(readerCfg)) {
                    reader.start().get(5,TimeUnit.SECONDS);
                    assertThat(reader.login("desktoprefresh","fixture-pass").get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                    reader.storage().saveConversation(new com.vibe.sdk.storage.StoredConversation(conv.conversationId(),
                            ConversationType.GROUP,"Refresh fixture",1L,0L,0));
                    var one=owner.submitMessage(conv.conversationId(),"original",null,null);
                    assertThat(one.result().get(5,TimeUnit.SECONDS).isSuccess()).isTrue(); changed=one.messageId();
                    var two=owner.submitMessage(conv.conversationId(),"unchanged",null,null);
                    assertThat(two.result().get(5,TimeUnit.SECONDS).isSuccess()).isTrue(); unchanged=two.messageId();
                    var three=owner.submitMessage(conv.conversationId(),"switch original",null,null);
                    assertThat(three.result().get(5,TimeUnit.SECONDS).isSuccess()).isTrue(); switched=three.messageId();
                    long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                    while (reader.storage().getMessages(conv.conversationId(),10,0).size()!=3 && System.nanoTime()<end)
                        Thread.sleep(20);
                    assertThat(reader.storage().getMessages(conv.conversationId(),10,0)).hasSize(3);
                    before=reader.storage().getConversation(conv.conversationId()).orElseThrow().lastSeq();
                }
                edit(owner,conv.conversationId(),changed,910001L,"offline edited");
                edit(owner,conv.conversationId(),switched,910002L,"switch edited");
                try (var reader=new VibeClient(readerCfg)) {
                    reader.start().get(5,TimeUnit.SECONDS);
                    assertThat(reader.login("desktoprefresh","fixture-pass").get(5,TimeUnit.SECONDS).isSuccess()).isTrue();
                    assertThat(reader.storage().getConversation(conv.conversationId()).orElseThrow().lastSeq()).isEqualTo(before);
                    DesktopState state=new DesktopState();
                    AtomicReference<ChatThreadPanel> panelRef=new AtomicReference<>();
                    SwingUtilities.invokeAndWait(() -> {
                        state.setClient(reader); panelRef.set(new ChatThreadPanel(state));
                        state.selectConversation(conv);
                    });
                    await(() -> state.getMessageListModel().size()==3);
                    ChatThreadPanel panel=panelRef.get();
                    JList<?> messages=find(panel,JList.class);
                    assertThat(messages).isNotNull();
                    JMenuItem refresh=menuItem(messages,"Refresh message from server");
                    assertThat(refresh).as("Desktop exposes a deliberate selected-message refresh").isNotNull();
                    SwingUtilities.invokeAndWait(() -> { messages.setSelectedIndex(0); refresh.doClick(); });
                    await(() -> labelContains(panel,"Message refreshed from server") &&
                            state.getMessageListModel().size()==3 &&
                            state.getMessageListModel().getElementAt(0).content().equals("offline edited"));
                    SwingUtilities.invokeAndWait(() ->
                            assertThat(state.getMessageListModel().getElementAt(1).messageId()).isEqualTo(unchanged));
                    assertThat(reader.storage().getConversation(conv.conversationId()).orElseThrow().lastSeq()).isEqualTo(before);
                    SwingUtilities.invokeAndWait(() -> { messages.setSelectedIndex(1); refresh.doClick(); });
                    await(() -> labelContains(panel,"No authoritative update available"));
                    SwingUtilities.invokeAndWait(() ->
                            assertThat(state.getMessageListModel().getElementAt(1).content()).isEqualTo("unchanged"));
                    SwingUtilities.invokeAndWait(() -> {
                        messages.setSelectedIndex(2); refresh.doClick();
                        state.selectConversation(null);
                    });
                    long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                    while (reader.storage().getMessages(conv.conversationId(),10,0).stream()
                            .noneMatch(row -> row.messageId().equals(switched) && row.content().equals("switch edited"))
                            && System.nanoTime()<until) Thread.sleep(20);
                    assertThat(reader.storage().getMessages(conv.conversationId(),10,0).stream()
                            .anyMatch(row -> row.messageId().equals(switched) && row.content().equals("switch edited"))).isTrue();
                    SwingUtilities.invokeAndWait(() -> {
                        assertThat(state.getSelectedConversation()).isNull();
                        assertThat(state.getMessageListModel().size()).isZero();
                        assertThat(labelContains(panel,"Message refreshed from server")).isFalse();
                    });
                    assertThat(reader.storage().getConversation(conv.conversationId()).orElseThrow().lastSeq()).isEqualTo(before);
                }
            }
        }
    }
}
