package com.mkalki.cloudtaskapi.job.handler.webhook;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Turns a host name into addresses. A seam so tests can simulate DNS answers (for example a name that
 * suddenly points at a private address). Production uses {@link #SYSTEM}.
 */
@FunctionalInterface
public interface HostResolver {

    HostResolver SYSTEM = InetAddress::getAllByName;

    InetAddress[] resolve(String host) throws UnknownHostException;
}
