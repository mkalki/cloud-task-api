package com.mkalki.cloudtaskapi.job.handler.webhook;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The only request headers a job may set. Anything else is refused, so a job cannot forge Host,
 * Cookie, X-Forwarded-For, Content-Length, Transfer-Encoding or similar headers.
 *
 * <p>Authorization is allowed because real webhooks need it. It is only ever sent to the host the job
 * named: on a redirect to another origin the client drops every header except Accept and User-Agent.
 */
public final class WebhookHeaders {

    public static final Set<String> ALLOWED = Set.of(
            "accept", "content-type", "user-agent", "authorization",
            "x-request-id", "x-webhook-signature", "x-api-key");

    public static final int MAX_HEADERS = 10;
    public static final int MAX_VALUE_LENGTH = 1024;

    private WebhookHeaders() {
    }

    /** Throws IllegalArgumentException with a message that never echoes the client's header name. */
    public static void check(String name, String value) {
        if (name == null || !ALLOWED.contains(name.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Header not allowed. Allowed headers: " + sortedAllowed());
        }
        if (value == null || value.length() > MAX_VALUE_LENGTH || hasControlCharacter(value)) {
            throw new IllegalArgumentException(
                    "Header values must be text of at most " + MAX_VALUE_LENGTH + " characters without line breaks");
        }
    }

    private static List<String> sortedAllowed() {
        return ALLOWED.stream().sorted().toList();
    }

    private static boolean hasControlCharacter(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7F) {
                return true;
            }
        }
        return false;
    }
}
