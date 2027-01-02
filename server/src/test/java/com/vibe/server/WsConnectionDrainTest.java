package com.vibe.server;

import com.vibe.protocol.Frame;
import com.vibe.protocol.FrameType;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WsConnectionDrainTest {
    private static final class WriteGate extends ChannelOutboundHandlerAdapter {
        ChannelHandlerContext context;
        Object held;
        ChannelPromise promise;

        @Override
        public void write(ChannelHandlerContext ctx, Object message, ChannelPromise completion) {
            context = ctx;
            held = message;
            promise = completion;
        }

        void complete() {
            Object message = held;
            held = null;
            context.writeAndFlush(message, promise);
        }

        void fail() {
            ReferenceCountUtil.release(held);
            held = null;
            promise.setFailure(new IOException("controlled write failure"));
        }
    }

    @Test
    void completionFollowsActualNettyWritePromise() {
        WriteGate gate = new WriteGate();
        AtomicReference<ChannelHandlerContext> inbound = new AtomicReference<>();
        EmbeddedChannel channel = new EmbeddedChannel(gate, new ChannelInboundHandlerAdapter() {
            @Override
            public void handlerAdded(ChannelHandlerContext ctx) {
                inbound.set(ctx);
            }
        });
        WsConnection connection = new WsConnection(inbound.get());
        AtomicInteger drained = new AtomicInteger();
        try {
            Frame first = Frame.empty(FrameType.CONVERSATION_EVENT, 10L);
            assertThat(connection.sendTracked(first, drained::incrementAndGet)).isTrue();
            assertThat(gate.promise.isDone()).isFalse();
            assertThat(drained.get()).isZero();
            gate.complete();
            channel.runPendingTasks();
            assertThat(drained.get()).isEqualTo(1);
            BinaryWebSocketFrame wire = channel.readOutbound();
            assertThat(wire).isNotNull();
            wire.release();

            Frame second = Frame.empty(FrameType.CONVERSATION_EVENT, 11L);
            assertThat(connection.sendTracked(second, drained::incrementAndGet)).isTrue();
            assertThat(drained.get()).isEqualTo(1);
            gate.fail();
            channel.runPendingTasks();
            assertThat(connection.isClosed()).isTrue();
            assertThat(drained.get()).isEqualTo(1);
            assertThat(connection.sendTracked(second, drained::incrementAndGet)).isFalse();
            assertThat(drained.get()).isEqualTo(1);
        } finally {
            if (gate.held != null) ReferenceCountUtil.release(gate.held);
            channel.finishAndReleaseAll();
        }
    }
}
