package com.mkalki.cloudtaskapi.job.handler.digest;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkalki.cloudtaskapi.enums.Status;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.repository.TaskRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class DailyDigestHandlerTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private final TaskRepository tasks = mock(TaskRepository.class);
    private final EmailSender sender = mock(EmailSender.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final DailyDigestHandler handler =
            new DailyDigestHandler(tasks, sender, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void anEmptyObjectIsTheOnlyValidPayload() {
        assertThatCode(() -> handler.validatePayload(mapper.createObjectNode())).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"text\"", "5", "{\"hour\": 9}"})
    void anythingElseIsRejected(String json) throws Exception {
        JsonNode payload = mapper.readTree(json);

        assertThatThrownBy(() -> handler.validatePayload(payload))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessageStartingWith("tasks.daily-digest");
    }

    @Test
    void aMissingPayloadIsRejectedAndTheMessageDoesNotEchoTheClientsFieldName() throws Exception {
        assertThatThrownBy(() -> handler.validatePayload(null)).isInstanceOf(InvalidJobRequestException.class);

        JsonNode payload = mapper.readTree("{\"secret-field-33\": 1}");
        assertThatThrownBy(() -> handler.validatePayload(payload))
                .hasMessageNotContaining("secret-field-33");
    }

    @Test
    void theBodyHasTheOwnersCountsAndOnlyTheOwnerIsQueried() {
        when(tasks.countByStatusForOwner(5L)).thenReturn(Arrays.asList(new Object[][]{
                {Status.TODO, 3L},
                {Status.COMPLETED, 1L}
        }));
        when(tasks.countOverdueForOwner(eq(5L), eq(EnumSet.of(Status.TODO, Status.IN_PROGRESS)),
                eq(LocalDateTime.ofInstant(NOW, ZoneId.systemDefault())))).thenReturn(2L);

        handler.handle(context(5L));

        ArgumentCaptor<EmailMessage> sent = ArgumentCaptor.forClass(EmailMessage.class);
        verify(sender).send(sent.capture());
        assertThat(sent.getValue().ownerId()).isEqualTo(5L);
        assertThat(sent.getValue().subject()).isEqualTo(DailyDigestHandler.SUBJECT);
        assertThat(sent.getValue().body())
                .isEqualTo("Task digest\nTODO: 3\nIN_PROGRESS: 0\nCOMPLETED: 1\nCANCELLED: 0\nOverdue: 2");
        verify(tasks).countByStatusForOwner(5L);
        verify(tasks).countOverdueForOwner(eq(5L), eq(EnumSet.of(Status.TODO, Status.IN_PROGRESS)),
                eq(LocalDateTime.ofInstant(NOW, ZoneId.systemDefault())));
        verifyNoMoreInteractions(tasks);
    }

    @Test
    void aCancelledRunSendsNothing() {
        JobContext cancelled = new JobContext(UUID.randomUUID(), 5L, "tasks.daily-digest", 1,
                mapper.createObjectNode(), () -> true);

        handler.handle(cancelled);

        verifyNoInteractions(sender, tasks);
    }

    @Test
    void theLogLineHasNeitherTheSubjectNorTheCounts() {
        when(tasks.countByStatusForOwner(5L)).thenReturn(Arrays.asList(new Object[][]{{Status.TODO, 3L}}));
        when(tasks.countOverdueForOwner(eq(5L), eq(EnumSet.of(Status.TODO, Status.IN_PROGRESS)),
                eq(LocalDateTime.ofInstant(NOW, ZoneId.systemDefault())))).thenReturn(2L);
        Logger logger = (Logger) LoggerFactory.getLogger(DailyDigestHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            handler.handle(context(5L));
        } finally {
            logger.detachAppender(appender);
        }

        List<String> lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0))
                .startsWith("digest sent jobId=")
                .doesNotContain(DailyDigestHandler.SUBJECT, "Task digest", "TODO", "Overdue");
    }

    private JobContext context(long ownerId) {
        return new JobContext(UUID.randomUUID(), ownerId, "tasks.daily-digest", 1,
                mapper.createObjectNode(), () -> false);
    }
}
