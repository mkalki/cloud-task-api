package com.mkalki.cloudtaskapi.job.handler.digest;

/** Delivers an e-mail. The only implementation for now is {@link LoggingEmailSender}, which sends nothing. */
public interface EmailSender {

    void send(EmailMessage message);
}
