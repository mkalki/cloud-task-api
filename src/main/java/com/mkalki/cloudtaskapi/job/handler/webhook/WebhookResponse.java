package com.mkalki.cloudtaskapi.job.handler.webhook;

/**
 * The outcome of a webhook call. The body itself is not kept: only its size matters here.
 *
 * @param status        HTTP status of the last response
 * @param bodyTruncated true if the body was longer than the cap and the connection was dropped
 * @param bodyBytesRead bytes of the body that were read (at most the cap plus one)
 * @param redirects     redirects that were followed
 */
public record WebhookResponse(int status, boolean bodyTruncated, long bodyBytesRead, int redirects) {
}
