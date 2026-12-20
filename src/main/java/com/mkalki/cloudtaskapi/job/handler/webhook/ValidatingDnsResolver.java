package com.mkalki.cloudtaskapi.job.handler.webhook;

import org.apache.hc.client5.http.DnsResolver;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * The SSRF check that cannot be bypassed by DNS tricks. Apache HttpClient asks this resolver for the
 * addresses of every host it is about to connect to (the first request and every redirect) and then
 * connects to exactly the addresses returned here. So the address that was checked is the address
 * that is used: there is no second lookup that a hostile DNS server could answer differently
 * (DNS rebinding).
 *
 * <p>If any address in the answer is refused, the whole answer is refused. A host with one public
 * and one private record is not trusted.
 */
public class ValidatingDnsResolver implements DnsResolver {

    private final HostResolver hostResolver;
    private final AddressPolicy policy;

    public ValidatingDnsResolver(HostResolver hostResolver, AddressPolicy policy) {
        this.hostResolver = hostResolver;
        this.policy = policy;
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] addresses = hostResolver.resolve(host);
        if (addresses == null || addresses.length == 0) {
            throw new UnknownHostException(host);
        }
        for (InetAddress address : addresses) {
            if (!policy.isAllowed(address)) {
                throw new BlockedAddressException();
            }
        }
        return addresses;
    }

    @Override
    public String resolveCanonicalHostname(String host) {
        return host;
    }
}
