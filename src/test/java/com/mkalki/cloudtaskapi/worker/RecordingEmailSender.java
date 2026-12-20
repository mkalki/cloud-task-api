package com.mkalki.cloudtaskapi.worker;

import com.mkalki.cloudtaskapi.job.handler.digest.EmailMessage;
import com.mkalki.cloudtaskapi.job.handler.digest.EmailSender;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Test sender: keeps every message so a test can see what the digest handler would have mailed. */
class RecordingEmailSender implements EmailSender {

    private final List<EmailMessage> messages = new CopyOnWriteArrayList<>();

    @Override
    public void send(EmailMessage message) {
        messages.add(message);
    }

    List<EmailMessage> messages() {
        return List.copyOf(messages);
    }

    void clear() {
        messages.clear();
    }
}
