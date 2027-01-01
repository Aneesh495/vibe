package com.vibe.sdk.client;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxProcessorTicketTest {
    private static OutboxProcessor.Ticket ticket() {
        return new OutboxProcessor.Ticket("fixture",UUID.randomUUID(),null,
                new CompletableFuture<>(),new AtomicInteger());
    }

    @Test
    void claimedReceiptCannotBeReplacedByDeferredLocalAcknowledgement() {
        var ticket=ticket();
        assertThat(ticket.claim()).isTrue();
        assertThat(ticket.decideLocal()).isFalse();
        assertThat(ticket.decideOutcome()).isTrue();
        assertThat(ticket.decideOutcome()).isFalse();
    }

    @Test
    void transportHandoffAndLocalDeferralHaveExactlyOneWinner() throws Exception {
        try(var executor=Executors.newFixedThreadPool(2)) {
            for(int i=0;i<200;++i) {
                var ticket=ticket();
                var barrier=new CyclicBarrier(2);
                var claim=executor.submit(() -> { barrier.await(); return ticket.claim(); });
                var local=executor.submit(() -> { barrier.await(); return ticket.decideLocal(); });
                boolean claimed=claim.get(5,TimeUnit.SECONDS);
                boolean deferred=local.get(5,TimeUnit.SECONDS);
                assertThat(claimed ^ deferred).as("Exactly one ownership transition").isTrue();
                assertThat(ticket.decideOutcome()).isEqualTo(claimed);
                assertThat(ticket.decideLocal()).isFalse();
            }
        }
    }
}
