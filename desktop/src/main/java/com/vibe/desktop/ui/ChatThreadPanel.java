package com.vibe.desktop.ui;

import com.vibe.desktop.model.DesktopState;
import com.vibe.desktop.theme.VibeDarkTheme;
import com.vibe.domain.entity.AttachmentInfo;
import com.vibe.sdk.client.AttachmentProgressListener;
import com.vibe.sdk.client.VibeClient;
import com.vibe.sdk.storage.SqliteClientStorage;
import com.vibe.sdk.storage.MessageDeliveryStatus;
import com.vibe.sdk.storage.StoredConversation;
import com.vibe.sdk.storage.StoredMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.io.File;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.Objects;

/**
 * Main chat thread pane displaying messages, delivery checkmarks, emoji reactions,
 * attachment streaming, and message input.
 */
public final class ChatThreadPanel extends JPanel {

    private static final Logger log = LoggerFactory.getLogger(ChatThreadPanel.class);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")
            .withZone(ZoneId.systemDefault());

    private final DesktopState state;

    private final JLabel headerTitle = new JLabel("Select a conversation");
    private final JLabel typingLabel = new JLabel(" ");
    private final JList<StoredMessage> messageList;
    private final JTextField inputField = VibeDarkTheme.createTextField();
    private final JButton sendBtn = VibeDarkTheme.createPrimaryButton("Send");
    private final JButton attachBtn = VibeDarkTheme.createSecondaryButton("📎");
    private final JProgressBar uploadProgress = new JProgressBar(0, 100);

    private volatile AttachmentInfo stagedAttachment = null;
    private volatile UUID stagedReplyToMessageId = null;
    private final JLabel attachmentPreview = new JLabel(" ");
    private final JLabel sendStatus = new JLabel(" ");
    private ComposerContext statusContext;
    private UUID statusMessageId;
    private final JLabel refreshStatus = new JLabel(" ");
    private ComposerContext refreshContext;
    private long refreshGeneration;
    private boolean refreshPending;

    private record ComposerContext(VibeClient client, SqliteClientStorage storage, UUID conversationId) {}
    private final JPanel replyBanner = new JPanel(new BorderLayout());
    private final JLabel replyBannerText = new JLabel(" ");
    private final JButton cancelReplyBtn = VibeDarkTheme.createSecondaryButton("✕");
    private final JButton emojiBtn = VibeDarkTheme.createSecondaryButton("😀");

    public ChatThreadPanel(DesktopState state) {
        this.state = state;
        setLayout(new BorderLayout());
        setBackground(VibeDarkTheme.BG_DARKEST);

        // Header
        JPanel header = new JPanel(new BorderLayout());
        header.setBackground(VibeDarkTheme.BG_PRIMARY);
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, VibeDarkTheme.BORDER_COLOR),
                new EmptyBorder(12, 16, 12, 16)
        ));

        headerTitle.setFont(VibeDarkTheme.FONT_HEADER);
        headerTitle.setForeground(VibeDarkTheme.TEXT_PRIMARY);

        typingLabel.setFont(VibeDarkTheme.FONT_SMALL);
        typingLabel.setForeground(VibeDarkTheme.ACCENT_PRIMARY);

        header.add(headerTitle, BorderLayout.WEST);
        header.add(typingLabel, BorderLayout.EAST);
        add(header, BorderLayout.NORTH);

        // Message List
        messageList = new JList<>(state.getMessageListModel());
        messageList.setBackground(VibeDarkTheme.BG_DARKEST);
        messageList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        messageList.setCellRenderer(new MessageCellRenderer(state));

        // Right-click context menu for messages (Reply & Reactions)
        JPopupMenu contextMenu = new JPopupMenu();
        JMenuItem replyItem = new JMenuItem("💬 Reply to Message");
        replyItem.addActionListener(e -> {
            StoredMessage selected = messageList.getSelectedValue();
            if (selected != null) {
                stagedReplyToMessageId = selected.messageId();
                String snippet = selected.content().length() > 35 ? selected.content().substring(0, 32) + "..." : selected.content();
                replyBannerText.setText("Replying to @" + selected.senderId() + ": \"" + snippet + "\"");
                replyBanner.setVisible(true);
                inputField.requestFocusInWindow();
            }
        });
        contextMenu.add(replyItem);
        JMenuItem refreshItem = new JMenuItem("Refresh message from server");
        refreshItem.addActionListener(e -> refreshSelectedMessage());
        contextMenu.add(refreshItem);
        contextMenu.addSeparator();

        String[] quickEmojis = {"👍", "❤️", "😂", "🎉", "🔥", "🚀"};
        for (String emoji : quickEmojis) {
            JMenuItem emojiItem = new JMenuItem("React " + emoji);
            emojiItem.addActionListener(e -> {
                StoredMessage selected = messageList.getSelectedValue();
                StoredConversation conv = state.getSelectedConversation();
                if (selected != null && conv != null && state.getClient() != null) {
                    state.getClient().addReaction(conv.conversationId(), selected.messageId(), emoji);
                }
            });
            contextMenu.add(emojiItem);
        }
        messageList.setComponentPopupMenu(contextMenu);

        JScrollPane scrollPane = new JScrollPane(messageList);
        VibeDarkTheme.customizeScrollBar(scrollPane);
        add(scrollPane, BorderLayout.CENTER);

        // Bottom Input Area
        JPanel bottomContainer = new JPanel();
        bottomContainer.setLayout(new BoxLayout(bottomContainer, BoxLayout.Y_AXIS));
        bottomContainer.setBackground(VibeDarkTheme.BG_PRIMARY);
        bottomContainer.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, VibeDarkTheme.BORDER_COLOR),
                new EmptyBorder(8, 12, 8, 12)
        ));

        // Reply banner
        replyBanner.setBackground(VibeDarkTheme.BG_SECONDARY);
        replyBanner.setBorder(new EmptyBorder(4, 8, 4, 8));
        replyBanner.setVisible(false);
        replyBannerText.setFont(VibeDarkTheme.FONT_SMALL);
        replyBannerText.setForeground(VibeDarkTheme.TEXT_SECONDARY);
        cancelReplyBtn.setPreferredSize(new Dimension(24, 20));
        cancelReplyBtn.addActionListener(e -> {
            stagedReplyToMessageId = null;
            replyBanner.setVisible(false);
        });
        replyBanner.add(replyBannerText, BorderLayout.CENTER);
        replyBanner.add(cancelReplyBtn, BorderLayout.EAST);

        uploadProgress.setVisible(false);
        uploadProgress.setMaximumSize(new Dimension(Integer.MAX_VALUE, 4));
        uploadProgress.setForeground(VibeDarkTheme.ACCENT_PRIMARY);
        uploadProgress.setBackground(VibeDarkTheme.BG_SECONDARY);

        attachmentPreview.setFont(VibeDarkTheme.FONT_SMALL);
        attachmentPreview.setForeground(VibeDarkTheme.STATUS_INFO);
        attachmentPreview.setVisible(false);

        JPanel leftBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        leftBtns.setBackground(VibeDarkTheme.BG_PRIMARY);
        leftBtns.add(attachBtn);
        leftBtns.add(emojiBtn);

        JPanel inputRow = new JPanel(new BorderLayout(8, 0));
        inputRow.setBackground(VibeDarkTheme.BG_PRIMARY);
        inputRow.add(leftBtns, BorderLayout.WEST);
        inputRow.add(inputField, BorderLayout.CENTER);
        inputRow.add(sendBtn, BorderLayout.EAST);

        bottomContainer.add(replyBanner);
        bottomContainer.add(Box.createVerticalStrut(2));
        bottomContainer.add(uploadProgress);
        bottomContainer.add(attachmentPreview);
        sendStatus.setFont(VibeDarkTheme.FONT_SMALL);
        sendStatus.setForeground(VibeDarkTheme.TEXT_SECONDARY);
        bottomContainer.add(sendStatus);
        refreshStatus.setFont(VibeDarkTheme.FONT_SMALL);
        refreshStatus.setForeground(VibeDarkTheme.TEXT_SECONDARY);
        refreshStatus.setVisible(false);
        bottomContainer.add(refreshStatus);
        bottomContainer.add(inputRow);
        add(bottomContainer, BorderLayout.SOUTH);

        // Event Bindings
        sendBtn.addActionListener(e -> sendMessage());
        attachBtn.addActionListener(e -> chooseAttachment());
        emojiBtn.addActionListener(e -> showEmojiPicker(emojiBtn));

        inputField.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ENTER && !e.isShiftDown()) {
                    e.consume();
                    sendMessage();
                } else {
                    notifyTyping();
                }
            }
        });

        state.addStateListener(this::onStateChanged);
    }

    private void showEmojiPicker(Component invoker) {
        JPopupMenu popup = new JPopupMenu();
        String[] emojis = {"👍", "❤️", "😂", "🎉", "🔥", "🚀", "👀", "✨"};
        JPanel emojiGrid = new JPanel(new GridLayout(2, 4, 4, 4));
        emojiGrid.setBackground(VibeDarkTheme.BG_SECONDARY);
        emojiGrid.setBorder(new EmptyBorder(6, 6, 6, 6));

        for (String emoji : emojis) {
            JButton btn = new JButton(emoji);
            btn.setBackground(VibeDarkTheme.BG_TERTIARY);
            btn.setForeground(Color.WHITE);
            btn.setFocusPainted(false);
            btn.addActionListener(e -> {
                inputField.setText(inputField.getText() + emoji);
                popup.setVisible(false);
                inputField.requestFocusInWindow();
            });
            emojiGrid.add(btn);
        }
        popup.add(emojiGrid);
        popup.show(invoker, 0, -popup.getPreferredSize().height - 4);
    }

    private void onStateChanged() {
        if (refreshContext != null && !isCurrentComposer(refreshContext)) {
            refreshGeneration++;
            refreshPending = false;
            refreshContext = null;
            refreshStatus.setText(" ");
            refreshStatus.setVisible(false);
        }
        if (statusContext != null && !isCurrentComposer(statusContext)) {
            sendStatus.setText(" ");
            statusContext = null;
            statusMessageId = null;
        }
        StoredConversation conv = state.getSelectedConversation();
        if (conv != null) {
            headerTitle.setText(conv.title() + " (" + conv.type() + ")");
            inputField.setEnabled(true);
            sendBtn.setEnabled(true);
            attachBtn.setEnabled(true);
            emojiBtn.setEnabled(true);
        } else {
            headerTitle.setText("Select a conversation");
            inputField.setEnabled(false);
            sendBtn.setEnabled(false);
            attachBtn.setEnabled(false);
            emojiBtn.setEnabled(false);
            stagedReplyToMessageId = null;
            replyBanner.setVisible(false);
        }
    }

    private void notifyTyping() {
        StoredConversation conv = state.getSelectedConversation();
        if (conv != null && state.getClient() != null) {
            state.getClient().sendTyping(conv.conversationId(), true);
        }
    }

    private void chooseAttachment() {
        JFileChooser chooser = new JFileChooser();
        int result = chooser.showOpenDialog(this);
        if (result == JFileChooser.APPROVE_OPTION) {
            File selected = chooser.getSelectedFile();
            uploadProgress.setValue(0);
            uploadProgress.setVisible(true);
            attachmentPreview.setText("Uploading " + selected.getName() + "...");
            attachmentPreview.setVisible(true);

            state.getClient().uploadAttachment(selected.toPath(), "application/octet-stream", new AttachmentProgressListener() {
                @Override
                public void onProgress(UUID attachmentId, long bytesTransferred, long totalBytes, double percent) {
                    SwingUtilities.invokeLater(() -> uploadProgress.setValue((int) percent));
                }

                @Override
                public void onComplete(UUID attachmentId) {
                    SwingUtilities.invokeLater(() -> {
                        uploadProgress.setVisible(false);
                        attachmentPreview.setText("Attached: " + selected.getName() + " (" + selected.length() + " bytes)");
                        stagedAttachment = new AttachmentInfo(
                                attachmentId, selected.getName(), "application/octet-stream", selected.length(), 0, true
                        );
                    });
                }

                @Override
                public void onError(UUID attachmentId, Throwable cause) {
                    SwingUtilities.invokeLater(() -> {
                        uploadProgress.setVisible(false);
                        attachmentPreview.setText("Attachment failed: " + cause.getMessage());
                        attachmentPreview.setForeground(VibeDarkTheme.STATUS_DANGER);
                    });
                }
            });
        }
    }

    private boolean isCurrentComposer(ComposerContext context) {
        StoredConversation conv = state.getSelectedConversation();
        if (state.getClient() != context.client() || conv == null ||
                !Objects.equals(conv.conversationId(), context.conversationId())) return false;
        try {
            return context.client().storage() == context.storage();
        } catch (IllegalStateException e) {
            return false;
        }
    }

    private void showSendStatus(String text, boolean failure) {
        sendStatus.setText(text);
        sendStatus.setForeground(failure ? VibeDarkTheme.STATUS_DANGER : VibeDarkTheme.TEXT_SECONDARY);
    }

    private void showRefreshStatus(String text, boolean failure) {
        refreshStatus.setText(text);
        refreshStatus.setForeground(failure ? VibeDarkTheme.STATUS_DANGER : VibeDarkTheme.TEXT_SECONDARY);
        refreshStatus.setVisible(true);
    }

    private void refreshSelectedMessage() {
        StoredMessage selected = messageList.getSelectedValue();
        StoredConversation conv = state.getSelectedConversation();
        VibeClient source = state.getClient();
        if (selected == null || conv == null || source == null ||
                !selected.conversationId().equals(conv.conversationId())) return;
        final ComposerContext context;
        try {
            context = new ComposerContext(source, source.storage(), conv.conversationId());
        } catch (IllegalStateException unavailable) {
            return;
        }
        if (!isCurrentComposer(context)) return;
        // One deliberately selected message per request. Do not turn list
        // refresh, account changes or ordinary events into query fan-out.
        if (refreshPending && context.equals(refreshContext)) return;
        long generation = ++refreshGeneration;
        refreshContext = context;
        refreshPending = false;
        if (!source.isAuthenticated()) {
            showRefreshStatus("Offline; reconnect to refresh.", true);
            return;
        }
        if (selected.seqNumber() <= 0 || !selected.replyIdentityKnown()) {
            showRefreshStatus("Message has no verified server identity yet.", true);
            return;
        }
        refreshPending = true;
        showRefreshStatus("Checking selected message...", false);
        source.refreshMessageContent(context.conversationId(), selected.messageId())
                .whenComplete((applied, failure) -> SwingUtilities.invokeLater(() -> {
                    if (generation != refreshGeneration || !isCurrentComposer(context)) return;
                    refreshPending = false;
                    if (failure != null) {
                        Throwable cause = failure;
                        while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null)
                            cause = cause.getCause();
                        if (cause instanceof UnsupportedOperationException)
                            showRefreshStatus("Server does not support selected message refresh.", true);
                        else
                            showRefreshStatus("Could not refresh; cached message retained.", true);
                    } else if (Boolean.TRUE.equals(applied)) {
                        state.refreshMessagesForSelected();
                        showRefreshStatus("Message refreshed from server.", false);
                    } else {
                        // Unavailable does not mean deleted, nor does it certify
                        // that this cached content represents the latest state.
                        showRefreshStatus("No authoritative update available.", false);
                    }
                }));
    }

    private void sendMessage() {
        StoredConversation conv = state.getSelectedConversation();
        VibeClient source = state.getClient();
        String draft = inputField.getText();
        String text = draft.trim();
        AttachmentInfo attachment = stagedAttachment;
        UUID reply = stagedReplyToMessageId;
        if ((text.isEmpty() && attachment == null) || conv == null || source == null) return;

        final ComposerContext context;
        try {
            context = new ComposerContext(source, source.storage(), conv.conversationId());
        } catch (IllegalStateException e) {
            showSendStatus("Not saved. Sign in to a verified local account.", true);
            return;
        }
        final VibeClient.MessageSubmission submission;
        try {
            submission = source.submitMessage(context.conversationId(), text, attachment, reply, context.storage());
        } catch (Exception failure) {
            if (isCurrentComposer(context)) {
                statusContext = context;
                statusMessageId = null;
                showSendStatus("Not saved. Your draft is unchanged; try again.", true);
            }
            log.warn("Unable to persist chat draft", failure);
            return;
        }

        if (!isCurrentComposer(context)) return;
        // The cache row and exact outbox command are durable together. The
        // submitted draft must not be restored even if the reply is lost.
        if (Objects.equals(inputField.getText(), draft) &&
                Objects.equals(stagedAttachment, attachment) && Objects.equals(stagedReplyToMessageId, reply)) {
            inputField.setText("");
            stagedAttachment = null;
            attachmentPreview.setVisible(false);
            stagedReplyToMessageId = null;
            replyBanner.setVisible(false);
        }
        statusContext = context;
        statusMessageId = submission.messageId();
        showSendStatus(source.isAuthenticated() ? "Saved locally; sending…" : "Queued locally", false);
        state.refreshMessagesForSelected();
        state.refreshConversations();

        submission.result().whenComplete((result, failure) -> SwingUtilities.invokeLater(() -> {
            if (!isCurrentComposer(context)) return;
            state.refreshMessagesForSelected();
            state.refreshConversations();
            if (!Objects.equals(statusMessageId, submission.messageId())) return;
            if (failure != null) {
                showSendStatus("Saved locally; delivery not confirmed.", true);
                log.warn("Chat delivery not confirmed", failure);
            } else if (result.isOutcomeUncertain()) {
                showSendStatus("Saved locally; retry after reconnection.", true);
            } else if (!result.isSuccess()) {
                showSendStatus("Saved locally; server did not confirm delivery.", true);
            } else if (result.assignedSeq() == 0) {
                showSendStatus("Queued locally", false);
            } else {
                showSendStatus("Server accepted", false);
            }
        }));
    }

    // Message Cell Renderer
    private static final class MessageCellRenderer extends JPanel implements ListCellRenderer<StoredMessage> {
        private final DesktopState state;
        private final JPanel bubble = new JPanel();
        private final JLabel senderLabel = new JLabel();
        private final JLabel textLabel = new JLabel();
        private final JLabel timeAndStatus = new JLabel();
        private final JLabel attachmentLabel = new JLabel();

        MessageCellRenderer(DesktopState state) {
            this.state = state;
            setLayout(new BorderLayout());
            setOpaque(true);
            setBackground(VibeDarkTheme.BG_DARKEST);
            setBorder(new EmptyBorder(4, 16, 4, 16));

            bubble.setLayout(new BoxLayout(bubble, BoxLayout.Y_AXIS));
            bubble.setBorder(new EmptyBorder(8, 12, 8, 12));

            senderLabel.setFont(VibeDarkTheme.FONT_SMALL);
            senderLabel.setForeground(VibeDarkTheme.TEXT_MUTED);

            textLabel.setFont(VibeDarkTheme.FONT_BODY);

            timeAndStatus.setFont(VibeDarkTheme.FONT_SMALL);
            timeAndStatus.setForeground(VibeDarkTheme.TEXT_MUTED);

            attachmentLabel.setFont(VibeDarkTheme.FONT_SMALL);
            attachmentLabel.setForeground(VibeDarkTheme.STATUS_INFO);
            attachmentLabel.setVisible(false);

            bubble.add(senderLabel);
            bubble.add(Box.createVerticalStrut(2));
            bubble.add(textLabel);
            bubble.add(Box.createVerticalStrut(4));
            bubble.add(attachmentLabel);
            bubble.add(Box.createVerticalStrut(2));
            bubble.add(timeAndStatus);
        }

        @Override
        public Component getListCellRendererComponent(
                JList<? extends StoredMessage> list,
                StoredMessage msg,
                int index,
                boolean isSelected,
                boolean cellHasFocus
        ) {
            removeAll();
            boolean isSelf = state.getClient() != null && state.getClient().authenticatedUserId() != null
                    && state.getClient().authenticatedUserId().equals(msg.senderId());

            if (isSelf) {
                bubble.setBackground(VibeDarkTheme.BG_TERTIARY);
                textLabel.setForeground(Color.WHITE);
                senderLabel.setText("You [#" + msg.seqNumber() + "]");
                add(bubble, BorderLayout.EAST);
            } else {
                bubble.setBackground(VibeDarkTheme.BG_SECONDARY);
                textLabel.setForeground(VibeDarkTheme.TEXT_PRIMARY);
                senderLabel.setText(msg.senderId() + " [#" + msg.seqNumber() + "]");
                add(bubble, BorderLayout.WEST);
            }

            textLabel.setText("<html><p style=\"width: 320px;\">" + escapeHtml(msg.content()) + "</p></html>");

            String timeStr = TIME_FMT.format(Instant.ofEpochMilli(msg.timestamp()));
            String statusIcon = switch (msg.status()) {
                case PENDING_OUTBOX -> " ⏳";
                case COMMITTED -> " ✓";
                case DELIVERED -> " ✓✓";
                case READ -> " ✓✓";
                case FAILED -> " ⚠️ Failed";
            };
            timeAndStatus.setText(timeStr + (isSelf ? statusIcon : ""));

            if (msg.attachmentId() != null) {
                attachmentLabel.setText("📎 " + msg.attachmentName() + " (" + (msg.attachmentSize() / 1024) + " KB)");
                attachmentLabel.setVisible(true);
            } else {
                attachmentLabel.setVisible(false);
            }

            return this;
        }

        private String escapeHtml(String text) {
            return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }
    }
}
