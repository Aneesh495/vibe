package com.vibe.domain.search;

import com.vibe.domain.command.AddMemberCommand;
import com.vibe.domain.command.CreateConversationCommand;
import com.vibe.domain.command.EditMessageCommand;
import com.vibe.domain.command.DeleteMessageCommand;
import com.vibe.domain.command.RemoveMemberCommand;
import com.vibe.domain.command.RegisterUserCommand;
import com.vibe.domain.command.SendMessageCommand;
import com.vibe.domain.entity.ConversationType;
import com.vibe.domain.entity.HistoryVisibility;
import com.vibe.domain.entity.MemberRole;
import com.vibe.domain.state.DomainStateMachine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationSearchIndexTest {

    private DomainStateMachine stateMachine;
    private ConversationSearchIndex searchIndex;

    @BeforeEach
    void setUp() {
        stateMachine = new DomainStateMachine();
        searchIndex = stateMachine.searchIndex();

        // Register users alice, bob, charlie
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), 1000L, "alice", "device1", "req1", "alice", "hash", "Alice", "", ""));
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), 1001L, "bob", "device2", "req2", "bob", "hash", "Bob", "", ""));
        stateMachine.apply(new RegisterUserCommand(UUID.randomUUID(), 1002L, "charlie", "device3", "req3", "charlie", "hash", "Charlie", "", ""));
    }

    @Test
    void testSearchFindsRelevantMessagesWithAuthorizationFiltering() {
        UUID groupConvId = UUID.randomUUID();
        stateMachine.apply(new CreateConversationCommand(
                UUID.randomUUID(), 1005L, "alice", "device1", "req4",
                groupConvId, ConversationType.GROUP, "Engineering", List.of("alice", "bob")
        ));

        // Alice sends distributed consensus message
        stateMachine.apply(new SendMessageCommand(
                UUID.randomUUID(), 1010L, "alice", "device1", "m1",
                UUID.randomUUID(), groupConvId, "We need to verify Raft distributed consensus and commit log quorum", null
        ));

        // Bob searches for "consensus"
        SearchQuery bobQuery = SearchQuery.of("bob", "consensus");
        SearchResult bobResult = searchIndex.search(bobQuery, stateMachine);

        assertThat(bobResult.matches()).hasSize(1);
        assertThat(bobResult.matches().get(0).senderUserId()).isEqualTo("alice");
        assertThat(bobResult.matches().get(0).contentSnippet()).contains("consensus");

        // Charlie is NOT a member of Engineering conversation, so must get 0 results
        SearchQuery charlieQuery = SearchQuery.of("charlie", "consensus");
        SearchResult charlieResult = searchIndex.search(charlieQuery, stateMachine);

        assertThat(charlieResult.matches()).isEmpty();
    }

    @Test
    void testSearchOmitsBlockedUsers() {
        UUID convId = UUID.randomUUID();
        stateMachine.apply(new CreateConversationCommand(
                UUID.randomUUID(), 1005L, "alice", "device1", "req4",
                convId, ConversationType.GROUP, "General", List.of("alice", "bob")
        ));

        stateMachine.apply(new SendMessageCommand(
                UUID.randomUUID(), 1010L, "alice", "device1", "m1",
                UUID.randomUUID(), convId, "Important announcement regarding deployment schedule", null
        ));

        // Bob blocks Alice
        stateMachine.socialGraph().blockUser("bob", "alice");

        // Bob searches
        SearchResult result = searchIndex.search(SearchQuery.of("bob", "announcement"), stateMachine);
        assertThat(result.matches()).isEmpty();
    }

    @Test
    void testRebuildIndexesHistoricalMessagesAfterSnapshotRestore() {
        UUID convId = UUID.randomUUID();
        stateMachine.apply(new CreateConversationCommand(
                UUID.randomUUID(), 1005L, "alice", "device1", "req4",
                convId, ConversationType.GROUP, "Tech", List.of("alice", "bob")
        ));

        stateMachine.apply(new SendMessageCommand(
                UUID.randomUUID(), 1010L, "alice", "device1", "m1",
                UUID.randomUUID(), convId, "Database index optimization and query execution plans", null
        ));

        // Create snapshot and restore into new machine
        var snapshot = stateMachine.createSnapshot();
        DomainStateMachine restored = new DomainStateMachine();
        restored.restoreFromSnapshot(snapshot);

        SearchResult result = restored.searchIndex().search(SearchQuery.of("bob", "optimization"), restored);
        assertThat(result.matches()).hasSize(1);
        assertThat(result.matches().get(0).contentSnippet()).contains("optimization");
    }

    private UUID restrictedConversation() {
        UUID conv = UUID.randomUUID();
        assertThat(stateMachine.apply(new CreateConversationCommand(UUID.randomUUID(), 1005L,
                "alice", "device1", "restricted-create", conv, ConversationType.GROUP,
                "Restricted", List.of("alice", "bob"))).isSuccess()).isTrue();
        stateMachine.getConversation(conv).setHistoryVisibility(HistoryVisibility.FROM_JOIN);
        assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 1010L,
                "alice", "device1", "old-history", UUID.randomUUID(), conv,
                "privateoldhistory", null)).assignedSeq()).isEqualTo(1);
        assertThat(stateMachine.apply(new AddMemberCommand(UUID.randomUUID(), 1020L,
                "alice", "device1", "charlie-join", conv, "charlie", MemberRole.MEMBER))
                .assignedSeq()).isEqualTo(2);
        assertThat(stateMachine.apply(new SendMessageCommand(UUID.randomUUID(), 1000L,
                "alice", "device1", "new-history", UUID.randomUUID(), conv,
                "visibleafterjoin", null)).assignedSeq()).isEqualTo(3);
        return conv;
    }

    @Test
    void restrictedSearchUsesCommittedJoinSequenceRatherThanClientTime() {
        UUID conv = restrictedConversation();
        assertThat(searchIndex.search(SearchQuery.of("charlie", "privateoldhistory"),
                stateMachine).matches()).isEmpty();
        assertThat(searchIndex.search(SearchQuery.of("charlie", "visibleafterjoin"),
                stateMachine).matches()).hasSize(1);
        assertThat(searchIndex.search(SearchQuery.of("bob", "privateoldhistory"),
                stateMachine).matches()).hasSize(1);
        assertThat(stateMachine.getConversation(conv).getMember("charlie").joinedSeq()).isEqualTo(2);
        assertThat(stateMachine.apply(new RemoveMemberCommand(UUID.randomUUID(), 1030L,
                "charlie", "device3", "charlie-leave", conv, "charlie")).isSuccess()).isTrue();
        assertThat(stateMachine.apply(new AddMemberCommand(UUID.randomUUID(), 1040L,
                "alice", "device1", "charlie-rejoin", conv, "charlie", MemberRole.MEMBER))
                .assignedSeq()).isEqualTo(5);
        assertThat(searchIndex.search(SearchQuery.of("charlie", "visibleafterjoin"),
                stateMachine).matches()).isEmpty();
    }

    @Test
    void restrictedSearchPreservesPolicyAndJoinBoundaryAfterRestore() throws Exception {
        UUID conv = restrictedConversation();
        var restored = new DomainStateMachine();
        restored.restore(com.vibe.domain.state.SnapshotCodec.deserialize(
                com.vibe.domain.state.SnapshotCodec.serialize(stateMachine)));
        assertThat(restored.getConversation(conv).historyVisibility()).isEqualTo(HistoryVisibility.FROM_JOIN);
        assertThat(restored.getConversation(conv).getMember("charlie").joinedSeq()).isEqualTo(2);
        assertThat(restored.searchIndex().search(SearchQuery.of("charlie", "privateoldhistory"),
                restored).matches()).isEmpty();
        assertThat(restored.searchIndex().search(SearchQuery.of("charlie", "visibleafterjoin"),
                restored).matches()).hasSize(1);
    }

    @Test
    void missingLegacyJoinSequenceCannotAuthorizeRestrictedHistory() throws Exception {
        UUID conv = restrictedConversation();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var snapshot = mapper.readTree(com.vibe.domain.state.SnapshotCodec.serialize(stateMachine));
        for (var member : snapshot.path("conversations").get(0).path("members")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) member).remove("joinedSeq");
        }
        var restored = new DomainStateMachine();
        restored.restore(com.vibe.domain.state.SnapshotCodec.deserialize(mapper.writeValueAsBytes(snapshot)));
        assertThat(restored.getConversation(conv).historyVisibility()).isEqualTo(HistoryVisibility.FROM_JOIN);
        assertThat(restored.searchIndex().search(SearchQuery.of("charlie", "visibleafterjoin"),
                restored).matches()).isEmpty();
    }

    @Test
    void existingRoleUpdateDoesNotResetJoinBoundaryOrCursor() {
        UUID conv = restrictedConversation();
        var member = stateMachine.getConversation(conv).getMember("charlie");
        member.setLastDeliveredSeq(3);
        assertThat(stateMachine.apply(new AddMemberCommand(UUID.randomUUID(), 1030L,
                "alice", "device1", "charlie-role", conv, "charlie", MemberRole.ADMIN))
                .assignedSeq()).isEqualTo(4);
        assertThat(stateMachine.getConversation(conv).getMember("charlie").joinedSeq()).isEqualTo(2);
        assertThat(stateMachine.getConversation(conv).getMember("charlie").lastDeliveredSeq()).isEqualTo(3);
        assertThat(stateMachine.searchIndex().search(SearchQuery.of("charlie", "visibleafterjoin"),
                stateMachine).matches()).hasSize(1);
    }

    @Test
    void selectedContentSnapshotUsesKnownParentVisibilityAndDurableMutation() throws Exception {
        UUID conv = restrictedConversation();
        var messages = stateMachine.getMessages(conv, 1, 10);
        UUID old = messages.get(0).messageId(), current = messages.get(1).messageId();
        assertThat(stateMachine.contentSnapshot(conv, "charlie", current)).isEmpty();
        assertThat(stateMachine.apply(new EditMessageCommand(UUID.randomUUID(), 500L,
                "alice", "device1", "edit-old", old, conv, "changedold")).assignedSeq()).isEqualTo(4);
        assertThat(stateMachine.apply(new EditMessageCommand(UUID.randomUUID(), 400L,
                "alice", "device1", "edit-current", current, conv, "changednew")).assignedSeq()).isEqualTo(5);
        assertThat(stateMachine.contentSnapshot(conv, "charlie", old)).isEmpty();
        var selected = stateMachine.contentSnapshot(conv, "charlie", current).orElseThrow();
        assertThat(selected.sendSeq()).isEqualTo(3);
        assertThat(selected.mutationSeq()).isEqualTo(5);
        assertThat(selected.watermark()).isEqualTo(5);
        assertThat(selected.content()).isEqualTo("changednew");
        assertThat(stateMachine.contentSnapshot(UUID.randomUUID(), "charlie", current)).isEmpty();
        assertThat(stateMachine.contentSnapshot(conv, "not-a-member", current)).isEmpty();

        assertThat(stateMachine.apply(new DeleteMessageCommand(UUID.randomUUID(), 300L,
                "alice", "device1", "delete-current", current, conv)).assignedSeq()).isEqualTo(6);
        var restored = new DomainStateMachine();
        restored.restore(com.vibe.domain.state.SnapshotCodec.deserialize(
                com.vibe.domain.state.SnapshotCodec.serialize(stateMachine)));
        var tombstone = restored.contentSnapshot(conv, "charlie", current).orElseThrow();
        assertThat(tombstone.sendSeq()).isEqualTo(3);
        assertThat(tombstone.mutationSeq()).isEqualTo(6);
        assertThat(tombstone.deleted()).isTrue();
        assertThat(tombstone.content()).isEmpty();
        assertThat(tombstone.mutationActorUserId()).isEqualTo("alice");
        assertThat(selected.content()).isEqualTo("changednew");
        assertThat(restored.contentSnapshot(conv, "charlie", old)).isEmpty();
        restored.socialGraph().blockUser("charlie", "alice");
        assertThat(restored.contentSnapshot(conv, "charlie", current)).isEmpty();
    }
}
