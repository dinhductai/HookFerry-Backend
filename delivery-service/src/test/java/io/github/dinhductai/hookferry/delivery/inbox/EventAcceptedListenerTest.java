package io.github.dinhductai.hookferry.delivery.inbox;

import static io.github.dinhductai.hookferry.delivery.inbox.TestMessages.utf8;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.rabbitmq.client.Channel;
import io.github.dinhductai.hookferry.delivery.inbox.AcceptedEventStore.Outcome;
import java.io.IOException;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ChannelProxy;

/**
 * How the listener recovers when settling a message fails, with test doubles for the channel, the store and the
 * connection factory: the branches the real broker cannot be made to take on purpose. The integration tests cover the
 * same recovery against a real RabbitMQ.
 */
class EventAcceptedListenerTest {

    private final AcceptedEventStore store = mock(AcceptedEventStore.class);
    private final CachingConnectionFactory connections = mock(CachingConnectionFactory.class);
    private final ChannelProxy channel = mock(ChannelProxy.class);
    private final Channel target = mock(Channel.class);
    private final EventAcceptedListener listener =
            new EventAcceptedListener(new EventAcceptedReader(), store, duration -> {}, connections);

    @BeforeEach
    void aStoredMessageAndASpringChannel() throws Exception {
        when(store.store(any())).thenReturn(Outcome.STORED);
        when(channel.getTargetChannel()).thenReturn(target);
        doThrow(new IOException("test-only settlement failure")).when(channel).basicAck(anyLong(), anyBoolean());
    }

    @Test
    void abortsTheUnderlyingChannelOfAFailedSettlementAndSettlesNothingElse() throws Exception {
        when(target.isOpen()).thenReturn(false);

        listener.onMessage(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")), channel);

        verify(target).abort();
        verify(channel, never()).close();
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        verify(channel, never()).basicReject(anyLong(), anyBoolean());
        verify(connections, never()).resetConnection();
    }

    @Test
    void resetsTheConnectionIfTheChannelStaysOpenAfterItsAbort() throws Exception {
        doThrow(new IllegalStateException("test-only abort failure"))
                .when(target)
                .abort();
        when(target.isOpen()).thenReturn(true);

        listener.onMessage(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")), channel);

        verify(connections).resetConnection();
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void abortsAChannelThatIsNoSpringProxyItself() throws Exception {
        Channel plain = mock(Channel.class);
        doThrow(new IOException("test-only settlement failure")).when(plain).basicAck(anyLong(), anyBoolean());

        listener.onMessage(TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}")), plain);

        verify(plain).abort();
        verify(plain, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }
}
