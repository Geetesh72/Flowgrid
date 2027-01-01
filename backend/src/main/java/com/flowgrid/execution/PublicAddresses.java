package com.flowgrid.execution;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

import org.apache.hc.client5.http.DnsResolver;

/**
 * Resolves names for outgoing calls and refuses anything that is not on the public internet.
 * The client connects to exactly the addresses returned here, so a DNS answer that changes
 * after the check cannot redirect the call to an internal service.
 */
class PublicAddresses implements DnsResolver {
    static final class BlockedException extends UnknownHostException {
        BlockedException() {
            super("Address not allowed");
        }
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        var addresses = lookup(host);
        // One internal answer is enough to refuse the name.
        for (var address : addresses) if (!isPublic(address)) throw new BlockedException();
        return addresses;
    }

    InetAddress[] lookup(String host) throws UnknownHostException {
        return InetAddress.getAllByName(host);
    }

    @Override
    public String resolveCanonicalHostname(String host) {
        return host;
    }

    static boolean isPublic(InetAddress address) {
        byte[] raw = address.getAddress();
        int a = raw[0] & 255, b = raw[1] & 255, c = raw[2] & 255, d = raw[3] & 255;
        if (address instanceof Inet4Address) {
            return !(a == 0 || a == 10 || a == 127 || a >= 224   // this network, private, loopback, multicast and reserved
                    || a == 100 && b >= 64 && b < 128            // carrier NAT, also used for cloud metadata
                    || a == 169 && b == 254                      // link local, including cloud metadata
                    || a == 172 && b >= 16 && b < 32
                    || a == 192 && b == 168
                    || a == 192 && b == 0 && (c == 0 || c == 2)  // protocol assignments, documentation
                    || a == 192 && b == 88 && c == 99            // 6to4 relay
                    || a == 198 && (b == 18 || b == 19)          // benchmarking
                    || a == 198 && b == 51 && c == 100
                    || a == 203 && b == 0 && c == 113
                    || a == 168 && b == 63 && c == 129 && d == 16); // Azure host services
        }
        // Java already turns IPv4-mapped IPv6 into IPv4. Of the rest, only global unicast 2000::/3 is
        // acceptable, without the ranges that embed or tunnel IPv4, or are reserved for documentation.
        int first = a << 8 | b, second = c << 8 | d;
        return (a & 0xe0) == 0x20
                && first != 0x2002
                && !(first == 0x2001 && (second < 0x200 || second == 0xdb8))
                && !(first == 0x3fff && second < 0x1000);
    }
}
