package com.vibe.storage.ratis;

import com.vibe.domain.command.DomainCommandCodec;
import com.vibe.domain.command.RegisterUserCommand;
import com.vibe.domain.entity.User;
import com.vibe.domain.state.CommandExecutionResult;
import com.vibe.domain.state.CommandExecutionResultCodec;
import com.vibe.domain.state.DomainStateMachine;
import org.apache.ratis.proto.RaftProtos.LogEntryProto;
import org.apache.ratis.proto.RaftProtos.StateMachineLogEntryProto;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class VibeRatisStateMachineTest {

    @Test
    void testApplyTransactionAndDecodeResult(@TempDir Path tempDir) throws Exception {
        DomainStateMachine domainStateMachine = new DomainStateMachine();
        VibeRatisStateMachine ratisStateMachine = new VibeRatisStateMachine(domainStateMachine);

        UUID commandId = UUID.randomUUID();
        String userId = "user-123";
        RegisterUserCommand cmd = new RegisterUserCommand(
                commandId,
                System.currentTimeMillis(),
                userId,
                "dev-1",
                "client-msg-1",
                "alice",
                "$2a$10$hashedpasswordplaceholder",
                "Alice",
                "Bio",
                "avatar.png"
        );

        ByteBuffer encodedCmd = DomainCommandCodec.encode(cmd);
        ByteString byteString = ByteString.copyFrom(encodedCmd);

        LogEntryProto logEntry = LogEntryProto.newBuilder()
                .setTerm(1)
                .setIndex(42)
                .setStateMachineLogEntry(
                        StateMachineLogEntryProto.newBuilder()
                                .setLogData(byteString)
                                .build()
                )
                .build();

        TransactionContext trx = TransactionContext.newBuilder()
                .setStateMachine(ratisStateMachine)
                .setLogEntry(logEntry)
                .build();

        CompletableFuture<Message> future = ratisStateMachine.applyTransaction(trx);
        Message replyMessage = future.get();

        byte[] replyBytes = replyMessage.getContent().toByteArray();
        CommandExecutionResult result = CommandExecutionResultCodec.decode(ByteBuffer.wrap(replyBytes));

        assertThat(result.isSuccess()).isTrue();
        assertThat(domainStateMachine.lastAppliedIndex()).isEqualTo(42L);

        User registered = domainStateMachine.getUserById(userId);
        assertThat(registered).isNotNull();
        assertThat(registered.username()).isEqualTo("alice");
    }

    @Test
    void replicatedMembershipPolicyUsesVersionedLogBytes() throws Exception {
        var domain = new DomainStateMachine();
        var ratis = new VibeRatisStateMachine(domain);
        var conv = UUID.randomUUID();
        var create = new com.vibe.domain.command.CreateConversationCommand(UUID.randomUUID(),1L,"owner","dev","create",
                conv, com.vibe.domain.entity.ConversationType.GROUP,"Roles",java.util.List.of("owner","admin"));
        var promote = new com.vibe.domain.command.AddMemberCommand(UUID.randomUUID(),2L,"owner","dev","promote",
                conv,"admin",com.vibe.domain.entity.MemberRole.ADMIN);
        var old = new com.vibe.domain.command.AddMemberCommand(UUID.randomUUID(),3L,"admin","dev","historical",
                conv,"legacy-owner",com.vibe.domain.entity.MemberRole.OWNER);
        var denied = new com.vibe.domain.command.AddMemberCommand(UUID.randomUUID(),4L,"admin","dev","fresh",
                conv,"new-owner",com.vibe.domain.entity.MemberRole.OWNER);
        var entries = java.util.List.of(create.encode(),promote.encode(),old.encode(),DomainCommandCodec.encodeDurable(denied));
        for (int i=0;i<entries.size();i++) {
            var entry=LogEntryProto.newBuilder().setTerm(1).setIndex(i+1)
                    .setStateMachineLogEntry(StateMachineLogEntryProto.newBuilder()
                            .setLogData(ByteString.copyFrom(entries.get(i))).build()).build();
            var context=TransactionContext.newBuilder().setStateMachine(ratis).setLogEntry(entry).build();
            var result=CommandExecutionResultCodec.decode(ByteBuffer.wrap(ratis.applyTransaction(context).get().getContent().toByteArray()));
            assertThat(result.isSuccess()).isEqualTo(i<3);
            if(i==3) assertThat(result.errorCode()).isEqualTo(com.vibe.protocol.ErrorCode.AUTH_FORBIDDEN);
        }
        assertThat(domain.getConversation(conv).getMember("legacy-owner").role()).isEqualTo(com.vibe.domain.entity.MemberRole.OWNER);
        assertThat(domain.getConversation(conv).getMember("new-owner")).isNull();
        assertThat(domain.getConversation(conv).currentSeq()).isEqualTo(2L);
        assertThat(domain.lastAppliedIndex()).isEqualTo(4L);
    }
}
