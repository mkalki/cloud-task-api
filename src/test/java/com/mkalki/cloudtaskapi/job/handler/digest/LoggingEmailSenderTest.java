package com.mkalki.cloudtaskapi.job.handler.digest;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class LoggingEmailSenderTest {

    private static final String SUBJECT = "secret-subject-91";
    private static final String BODY = "secret-body-55";

    @Test
    void logsTheOwnerAndTheSizeButNeverTheSubjectOrTheBody() {
        Logger logger = (Logger) LoggerFactory.getLogger(LoggingEmailSender.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new LoggingEmailSender().send(new EmailMessage(7L, SUBJECT, BODY));
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("ownerId=7")
                .contains("bodyChars=14")
                .doesNotContain(SUBJECT, BODY);
    }

    @Test
    void theTextFormOfAMessageLeavesOutSubjectAndBody() {
        assertThat(new EmailMessage(7L, SUBJECT, BODY).toString())
                .contains("ownerId=7")
                .doesNotContain(SUBJECT, BODY);
    }
}
