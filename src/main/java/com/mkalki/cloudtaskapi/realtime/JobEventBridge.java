package com.mkalki.cloudtaskapi.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkalki.cloudtaskapi.job.JobStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * Redis Pub/Sub to STOMP, on every API instance. Each message of {@code job-events} goes to the sessions of the job's
 * owner only (destination {@code /user/queue/job-events}). A job that became DEAD also goes to
 * {@code /topic/admin/events}, which only administrators may subscribe to (see {@link StompAuthInterceptor}).
 *
 * <p>A malformed message is dropped with a warning. Nothing is stored or retried: see ADR 009.
 */
@Component
@Profile("api")
public class JobEventBridge implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(JobEventBridge.class);

    private static final String USER_QUEUE = "/queue/job-events";

    private final SimpMessagingTemplate messagingTemplate;
    private final ObjectMapper objectMapper;

    public JobEventBridge(SimpMessagingTemplate messagingTemplate, ObjectMapper objectMapper) {
        this.messagingTemplate = messagingTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        JobEvent event;
        try {
            event = objectMapper.readValue(new String(message.getBody(), StandardCharsets.UTF_8), JobEvent.class);
        } catch (JsonProcessingException e) {
            log.warn("dropped malformed job event: {}", e.getOriginalMessage());
            return;
        }
        if (event.jobId() == null || event.ownerId() == null || event.status() == null) {
            log.warn("dropped incomplete job event");
            return;
        }

        try {
            messagingTemplate.convertAndSendToUser(String.valueOf(event.ownerId()), USER_QUEUE, event);
            if (event.status() == JobStatus.DEAD) {
                messagingTemplate.convertAndSend(StompAuthInterceptor.ADMIN_DESTINATION, event);
            }
        } catch (RuntimeException e) {
            log.warn("could not forward event jobId={} status={}: {}", event.jobId(), event.status(), e.toString());
        }
    }
}
