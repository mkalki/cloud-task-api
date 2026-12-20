package com.mkalki.cloudtaskapi.job.handler.cleanup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mkalki.cloudtaskapi.entity.User;
import com.mkalki.cloudtaskapi.enums.Role;
import com.mkalki.cloudtaskapi.job.JobAttemptRepository;
import com.mkalki.cloudtaskapi.job.JobStatus;
import com.mkalki.cloudtaskapi.job.exception.InvalidJobRequestException;
import com.mkalki.cloudtaskapi.job.exception.JobForbiddenException;
import com.mkalki.cloudtaskapi.job.handler.JobContext;
import com.mkalki.cloudtaskapi.job.handler.PermanentJobFailure;
import com.mkalki.cloudtaskapi.job.handler.SubmitContext;
import com.mkalki.cloudtaskapi.repository.TaskRepository;
import com.mkalki.cloudtaskapi.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class CleanupHandlerTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final Set<JobStatus> FINISHED = Set.of(
            JobStatus.SUCCEEDED, JobStatus.DEAD, JobStatus.CANCELLED, JobStatus.UPSTREAM_FAILED);
    private static final SubmitContext USER = new SubmitContext(false);
    private static final SubmitContext ADMIN = new SubmitContext(true);

    private final TaskRepository tasks = mock(TaskRepository.class);
    private final JobAttemptRepository attempts = mock(JobAttemptRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final CleanupHandler handler =
            new CleanupHandler(tasks, attempts, users, Clock.fixed(NOW, ZoneOffset.UTC));

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"olderThanDays\": 1}",
            "{\"olderThanDays\": 3650}",
            "{\"scope\": \"OWNER\"}",
            "{\"scope\": \"global\"}",
            "{\"scope\": \"GLOBAL\", \"olderThanDays\": 7}"
    })
    void validPayloadsAreAccepted(String json) throws Exception {
        JsonNode payload = mapper.readTree(json);

        assertThatCode(() -> handler.validatePayload(payload)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]",
            "\"text\"",
            "{\"olderThanDays\": 0}",
            "{\"olderThanDays\": -5}",
            "{\"olderThanDays\": 3651}",
            "{\"olderThanDays\": 1.5}",
            "{\"olderThanDays\": \"30\"}",
            "{\"olderThanDays\": 99999999999}",
            "{\"olderThanDays\": true}",
            "{\"scope\": \"ALL\"}",
            "{\"scope\": 1}",
            "{\"extra\": 1}"
    })
    void invalidPayloadsAreRejectedWithATextThatStartsWithTheType(String json) throws Exception {
        JsonNode payload = mapper.readTree(json);

        assertThatThrownBy(() -> handler.validatePayload(payload))
                .isInstanceOf(InvalidJobRequestException.class)
                .hasMessageStartingWith("maintenance.cleanup ");
    }

    @Test
    void errorTextsDoNotEchoWhatTheClientSent() throws Exception {
        JsonNode badScope = mapper.readTree("{\"scope\": \"secret-value-77\"}");
        JsonNode badField = mapper.readTree("{\"secret-field-33\": 1}");

        assertThatThrownBy(() -> handler.validatePayload(badScope)).hasMessageNotContaining("secret-value-77");
        assertThatThrownBy(() -> handler.validatePayload(badField)).hasMessageNotContaining("secret-field-33");
    }

    @Test
    void anOrdinaryUserMayAskForTheOwnerScope() throws Exception {
        assertThatCode(() -> handler.validateSubmit(mapper.readTree("{}"), USER)).doesNotThrowAnyException();
        assertThatCode(() -> handler.validateSubmit(mapper.readTree("{\"scope\": \"OWNER\"}"), USER))
                .doesNotThrowAnyException();
    }

    @Test
    void theGlobalScopeNeedsTheAdminRoleAtSubmit() throws Exception {
        JsonNode global = mapper.readTree("{\"scope\": \"GLOBAL\"}");

        assertThatThrownBy(() -> handler.validateSubmit(global, USER))
                .isInstanceOf(JobForbiddenException.class)
                .hasMessage("maintenance.cleanup with scope GLOBAL requires the ADMIN role");
        assertThatCode(() -> handler.validateSubmit(global, ADMIN)).doesNotThrowAnyException();
    }

    @Test
    void aBadPayloadIsA400BeforeItCanBeA403() throws Exception {
        JsonNode badGlobal = mapper.readTree("{\"scope\": \"GLOBAL\", \"olderThanDays\": 0}");

        assertThatThrownBy(() -> handler.validateSubmit(badGlobal, USER))
                .isInstanceOf(InvalidJobRequestException.class);
    }

    @Test
    void theOwnerScopeTouchesOnlyTheOwnersRowsAndOnlyFinishedJobs() throws Exception {
        Instant cutoff = NOW.minus(10, ChronoUnit.DAYS);

        handler.handle(context(5L, "{\"olderThanDays\": 10}"));

        verify(tasks).hardDeleteSoftDeletedBefore(5L, LocalDateTime.ofInstant(cutoff, ZoneId.systemDefault()));
        verify(attempts).deleteOldAttemptsOfOwner(
                eq(5L), eq(cutoff), argThat((Collection<JobStatus> statuses) -> Set.copyOf(statuses).equals(FINISHED)));
        // No other method was called, so the global deletes were not used.
        verifyNoMoreInteractions(tasks, attempts);
        verifyNoInteractions(users);
    }

    @Test
    void theDefaultIsThirtyDaysAndTheOwnerScope() throws Exception {
        handler.handle(context(5L, "{}"));

        verify(tasks).hardDeleteSoftDeletedBefore(
                5L, LocalDateTime.ofInstant(NOW.minus(30, ChronoUnit.DAYS), ZoneId.systemDefault()));
    }

    @Test
    void theGlobalScopeRunsForAnOwnerWhoIsStillAdmin() throws Exception {
        when(users.findById(9L)).thenReturn(Optional.of(user(9L, Role.ADMIN)));
        Instant cutoff = NOW.minus(30, ChronoUnit.DAYS);

        handler.handle(context(9L, "{\"scope\": \"GLOBAL\"}"));

        verify(tasks).hardDeleteAllSoftDeletedBefore(LocalDateTime.ofInstant(cutoff, ZoneId.systemDefault()));
        verify(attempts).deleteOldAttempts(
                eq(cutoff), argThat((Collection<JobStatus> statuses) -> Set.copyOf(statuses).equals(FINISHED)));
        verifyNoMoreInteractions(tasks, attempts);
    }

    @Test
    void theGlobalScopeFailsForAnOwnerWhoLostTheAdminRoleAfterSubmit() throws Exception {
        when(users.findById(9L)).thenReturn(Optional.of(user(9L, Role.USER)));

        assertThatThrownBy(() -> handler.handle(context(9L, "{\"scope\": \"GLOBAL\"}")))
                .isInstanceOf(PermanentJobFailure.class)
                .hasMessageContaining("requires the ADMIN role");
        verifyNoInteractions(tasks, attempts);
    }

    @Test
    void theGlobalScopeFailsForAnOwnerWhoNoLongerExists() throws Exception {
        when(users.findById(9L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> handler.handle(context(9L, "{\"scope\": \"GLOBAL\"}")))
                .isInstanceOf(PermanentJobFailure.class);
        verifyNoInteractions(tasks, attempts);
    }

    @Test
    void aBadPayloadAtRunTimeIsAPermanentFailure() throws Exception {
        assertThatThrownBy(() -> handler.handle(context(5L, "{\"olderThanDays\": 0}")))
                .isInstanceOf(PermanentJobFailure.class);
        verifyNoInteractions(tasks, attempts);
    }

    @Test
    void aCancelledRunDeletesNothing() throws Exception {
        JobContext cancelled = new JobContext(UUID.randomUUID(), 5L, "maintenance.cleanup", 1,
                mapper.readTree("{}"), () -> true);

        handler.handle(cancelled);

        verifyNoInteractions(tasks, attempts);
    }

    private JobContext context(long ownerId, String json) throws Exception {
        return new JobContext(UUID.randomUUID(), ownerId, "maintenance.cleanup", 1,
                mapper.readTree(json), () -> false);
    }

    private static User user(long id, Role role) {
        User user = new User();
        user.setId(id);
        user.setRole(role);
        return user;
    }
}
