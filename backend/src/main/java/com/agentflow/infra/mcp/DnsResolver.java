package com.agentflow.infra.mcp;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** Injectable DNS boundary so endpoint validation can be unit-tested without real sockets. */
@FunctionalInterface
public interface DnsResolver {

    InetAddress[] resolveAll(String host) throws UnknownHostException;
}
