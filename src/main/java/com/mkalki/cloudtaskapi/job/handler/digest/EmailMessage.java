package com.mkalki.cloudtaskapi.job.handler.digest;

/**
 * One e-mail to a user. Users have no e-mail address yet, so a real sender would look the address up
 * from {@code ownerId}.
 *
 * <p>The text form leaves out subject and body on purpose: they are the user's data.
 */
public record EmailMessage(Long ownerId, String subject, String body) {

    @Override
    public String toString() {
        return "EmailMessage[ownerId=" + ownerId + "]";
    }
}
