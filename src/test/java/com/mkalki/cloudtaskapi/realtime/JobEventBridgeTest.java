package com.mkalki.cloudtaskapi.realtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mkalki.cloudtaskapi.job.JobStatus;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class JobEventBridgeTest {

    private final SimpMessagingTemplate template = mock(SimpMessagingTemplate.class);
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final JobEventBridge bridge = new JobEventBridge(template, mapper);

    private JobEvent event(Long ownerId, JobStatus status) {
        return new JobEvent(UUID.randomUUID(), null, ownerId, "demo.work", status, 1, Instant.parse("2026-01-01T00:00:00Z"));
    }

    private void receive(String body) {
        bridge.onMessage(new DefaultMessage("job-events".getBytes(StandardCharsets.UTF_8),
                body.getBytes(StandardCharsets.UTF_8)), null);
    }

    private void receive(JobEvent event) throws Exception {
        receive(mapper.writeValueAsString(event));
    }

    @Test
    void anEventGoesToItsOwnersSessionsOnly() throws Exception {
        JobEvent event = event(42L, JobStatus.RUNNING);

        receive(event);

        verify(template).convertAndSendToUser("42", "/queue/job-events", event);
        verify(template, never()).convertAndSend(anyString(), any(Object.class));
    }

    @Test
    void aDeadJobAlsoGoesToTheAdminTopic() throws Exception {
        JobEvent event = event(42L, JobStatus.DEAD);

        receive(event);

        verify(template).convertAndSendToUser("42", "/queue/job-events", event);
        verify(template).convertAndSend("/topic/admin/events", event);
    }

    @Test
    void aMalformedMessageIsDroppedWithoutAnException() {
        receive("this is not json");
        receive("{\"jobId\": \"not-a-uuid\"}");

        verifyNoInteractions(template);
    }

    @Test
    void aMessageWithoutAnOwnerIsDroppedBecauseThereIsNoOneToSendItTo() throws Exception {
        receive(event(null, JobStatus.RUNNING));

        verifyNoInteractions(template);
    }

    @Test
    void aFailingBrokerDoesNotEscapeTheListener() throws Exception {
        doThrow(new IllegalStateException("broker down")).when(template).convertAndSendToUser(eq("42"), anyString(), any(Object.class));

        receive(event(42L, JobStatus.RUNNING));
    }
}
