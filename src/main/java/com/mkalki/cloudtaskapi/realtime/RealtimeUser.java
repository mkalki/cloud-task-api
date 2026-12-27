package com.mkalki.cloudtaskapi.realtime;

import java.security.Principal;

/**
 * Who is behind a STOMP session. {@link #getName()} is the numeric user id as text, the same value as
 * {@link JobEvent#ownerId()}, so {@code convertAndSendToUser(ownerId, ...)} reaches exactly this user's sessions.
 * Set once, on CONNECT, after the JWT has been checked.
 */
public record RealtimeUser(long userId, boolean admin) implements Principal {

    @Override
    public String getName() {
        return String.valueOf(userId);
    }
}
