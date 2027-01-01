import com.vibe.domain.entity.ConversationType;
import com.vibe.sdk.client.VibeClient;
import com.vibe.sdk.config.VibeClientConfig;
import com.vibe.sdk.storage.MessageDeliveryStatus;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Standalone source-file smoke test on the extracted desktop classpath. */
class InstalledDistributionSmoke {
    public static void main(String[] args) throws Exception {
        var config = VibeClientConfig.builder().host("127.0.0.1")
                .port(Integer.parseInt(args[0])).tlsEnabled(false)
                .deviceId("installed-smoke").storageDir(Path.of(args[1])).build();
        try (VibeClient client = new VibeClient(config)) {
            client.start().get(5, TimeUnit.SECONDS);
            var auth = client.register("installedfixture", "fixture-password", "Installed", "", "")
                    .get(5, TimeUnit.SECONDS);
            if (!auth.isSuccess()) throw new AssertionError("registration failed");
            var creation = client.createConversation(ConversationType.GROUP, "Installed package",
                    List.of(auth.userId())).get(5, TimeUnit.SECONDS);
            if (!creation.isSuccess()) throw new AssertionError("conversation creation failed");
            var conversation = client.storage().getAllConversations().getFirst().conversationId();
            var sent = client.sendMessage(conversation, "extracted distribution", null)
                    .get(5, TimeUnit.SECONDS);
            if (!sent.isSuccess() || sent.assignedSeq() <= 0 || !client.storage().getPendingOutbox().isEmpty())
                throw new AssertionError("no authoritative committed receipt");
            boolean stored = client.storage().getMessages(conversation, 10, 0).stream().anyMatch(row ->
                    row.content().equals("extracted distribution") && row.seqNumber() == sent.assignedSeq()
                    && row.status() != MessageDeliveryStatus.PENDING_OUTBOX);
            if (!stored) throw new AssertionError("receipt did not persist assigned sequence");
            System.out.println("Installed SDK registered, created conversation and committed message at sequence "
                    + sent.assignedSeq());
        }
    }
}
