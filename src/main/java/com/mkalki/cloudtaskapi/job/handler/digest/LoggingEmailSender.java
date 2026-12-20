package com.mkalki.cloudtaskapi.job.handler.digest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Stands in for a real e-mail provider (out of scope, AGENTS.md section 8). It delivers nothing and
 * writes one log line with the owner id and the size of the body, never the subject or the body.
 */
@Component
public class LoggingEmailSender implements EmailSender {

    private static final Logger log = LoggerFactory.getLogger(LoggingEmailSender.class);

    @Override
    public void send(EmailMessage message) {
        log.info("email not delivered, log-only sender ownerId={} bodyChars={}",
                message.ownerId(), message.body().length());
    }
}
