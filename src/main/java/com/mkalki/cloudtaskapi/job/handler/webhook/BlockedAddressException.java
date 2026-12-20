package com.mkalki.cloudtaskapi.job.handler.webhook;

import java.net.UnknownHostException;

/**
 * A host resolved to an address the {@link AddressPolicy} refuses. It extends UnknownHostException
 * because that is what a DnsResolver may throw. The message never contains the address, so a caller
 * cannot use it to find out what an internal name points to.
 */
public class BlockedAddressException extends UnknownHostException {

    public BlockedAddressException() {
        super("Target address is not allowed");
    }
}
