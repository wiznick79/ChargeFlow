package dev.chargeflow.gateway.ws;

import dev.chargeflow.common.event.StationEvent;
import dev.chargeflow.gateway.kafka.EventPublishException;
import dev.chargeflow.gateway.kafka.EventPublisher;
import dev.chargeflow.gateway.ocpp.OcppRequestHandler;
import dev.chargeflow.gateway.ocpp.TransactionIdUnavailableException;
import dev.chargeflow.gateway.redis.DedupeStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** How the handler behaves when its dependencies fail: the station gets a CALLERROR, never a dropped connection. */
class OcppWebSocketHandlerTest {

    private static final String HEARTBEAT = "[2,\"u1\",\"Heartbeat\",{}]";

    private final DedupeStore dedupe = mock(DedupeStore.class);
    private final EventPublisher publisher = mock(EventPublisher.class);
    private final WebSocketSession session = mock(WebSocketSession.class);
    private OcppWebSocketHandler handler;

    @BeforeEach
    void setUp() {
        var requestHandler = new OcppRequestHandler(Clock.fixed(Instant.parse("2026-03-01T12:00:00Z"), ZoneOffset.UTC),
                idTag -> true, () -> 1L, 60);
        var connections = new ConnectionRegistry();
        handler = new OcppWebSocketHandler(requestHandler, publisher, dedupe, connections,
                new GatewayMetrics(new SimpleMeterRegistry(), connections));
        when(session.getAttributes()).thenReturn(Map.of(StationHandshakeInterceptor.STATION_ID_ATTRIBUTE, "CF-001"));
    }

    private String sentToStation() throws Exception {
        var sent = ArgumentCaptor.forClass(TextMessage.class);
        verify(session).sendMessage(sent.capture());
        return sent.getValue().getPayload();
    }

    @Test
    void happyPathPublishesRemembersTheReplyAndAnswers() throws Exception {
        when(dedupe.findReply(anyString(), anyString(), anyString())).thenReturn(Optional.empty());

        handler.handleMessage(session, new TextMessage(HEARTBEAT));

        verify(publisher).publish(any(StationEvent.class));
        verify(dedupe).saveReply(anyString(), anyString(), anyString(), anyString());
        assertThat(sentToStation()).startsWith("[3,\"u1\",{\"currentTime\":");
    }

    @Test
    void redisFailureOnTheDuplicateLookupIsAnInternalErrorNotAnExceptionOrAPublish() throws Exception {
        when(dedupe.findReply(anyString(), anyString(), anyString()))
                .thenThrow(new RedisConnectionFailureException("redis is down"));

        handler.handleMessage(session, new TextMessage(HEARTBEAT)); // must not throw

        assertThat(sentToStation()).isEqualTo("[4,\"u1\",\"InternalError\",\"Temporary failure, please retry\",{}]");
        verifyNoInteractions(publisher);
    }

    @Test
    void kafkaFailureIsAnInternalErrorAndNoReplyIsRemembered() throws Exception {
        when(dedupe.findReply(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        doThrow(new EventPublishException("broker down", new RuntimeException())).when(publisher)
                .publish(any(StationEvent.class));

        handler.handleMessage(session, new TextMessage(HEARTBEAT));

        assertThat(sentToStation()).contains("\"InternalError\"");
        // not remembered, so the station's retry is processed normally instead of replaying an error
        verify(dedupe, never()).saveReply(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void startTransactionWhileTheCounterIsMissingIsAnInternalErrorAndNothingIsPublishedOrRemembered()
            throws Exception {
        var requestHandler = new OcppRequestHandler(Clock.fixed(Instant.parse("2026-03-01T12:00:00Z"), ZoneOffset.UTC),
                idTag -> true, () -> {
                    throw new TransactionIdUnavailableException("not seeded");
                }, 60);
        var connections = new ConnectionRegistry();
        var unseeded = new OcppWebSocketHandler(requestHandler, publisher, dedupe, connections,
                new GatewayMetrics(new SimpleMeterRegistry(), connections));
        when(dedupe.findReply(anyString(), anyString(), anyString())).thenReturn(Optional.empty());

        unseeded.handleMessage(session, new TextMessage("[2,\"u9\",\"StartTransaction\","
                + "{\"connectorId\":1,\"idTag\":\"CARD-1\",\"meterStart\":0,\"timestamp\":\"2026-03-01T11:58:00Z\"}]"));

        assertThat(sentToStation()).startsWith("[4,\"u9\",\"InternalError\",");
        verifyNoInteractions(publisher);
        verify(dedupe, never()).saveReply(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aDuplicateGetsTheStoredReplyAndNothingIsPublished() throws Exception {
        when(dedupe.findReply(anyString(), anyString(), anyString())).thenReturn(Optional.of("[3,\"u1\",{}]"));

        handler.handleMessage(session, new TextMessage(HEARTBEAT));

        assertThat(sentToStation()).isEqualTo("[3,\"u1\",{}]");
        verifyNoInteractions(publisher);
    }

    @Test
    void malformedFramesGetAFormationViolationWithoutTouchingRedisOrKafka() throws Exception {
        handler.handleMessage(session, new TextMessage("definitely not ocpp"));

        assertThat(sentToStation()).startsWith("[4,\"-1\",\"FormationViolation\"");
        verifyNoInteractions(dedupe);
        verifyNoInteractions(publisher);
    }
}
