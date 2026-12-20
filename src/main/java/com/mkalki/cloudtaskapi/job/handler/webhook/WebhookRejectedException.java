package com.mkalki.cloudtaskapi.job.handler.webhook;

/**
 * The request was refused before or while it was sent: bad scheme, blocked address, forbidden header,
 * too many redirects. Retrying cannot help, so the handler turns it into a permanent failure.
 */
public class WebhookRejectedException extends RuntimeException {

    public WebhookRejectedException(String message) {
        super(message);
    }
}
