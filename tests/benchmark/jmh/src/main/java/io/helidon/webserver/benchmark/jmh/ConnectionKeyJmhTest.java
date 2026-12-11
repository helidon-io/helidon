/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.helidon.webserver.benchmark.jmh;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SSLParameters;

import io.helidon.common.tls.Tls;
import io.helidon.webclient.api.ConnectionKey;
import io.helidon.webclient.api.DefaultDnsResolver;
import io.helidon.webclient.api.DnsAddressLookup;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.spi.DnsResolver;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;

@State(Scope.Benchmark)
public class ConnectionKeyJmhTest {
    private static final String SCHEME = "https";
    private static final String HOST = "service.example";
    private static final int PORT = 443;
    private static final Tls TLS_DEFAULT = Tls.builder().build();
    private static final Tls TLS_NAMED_GROUPS = namedGroupsTls();
    private static final DnsResolver DNS_RESOLVER = DefaultDnsResolver.create();
    private static final DnsAddressLookup DNS_ADDRESS_LOOKUP = DnsAddressLookup.defaultLookup();
    private static final Proxy PROXY = Proxy.noProxy();
    private static final ConnectionKey DEFAULT_TLS_KEY = defaultTlsKey();
    private static final ConnectionKey NAMED_GROUPS_KEY = namedGroupsKey();
    private static final Map<ConnectionKey, ConnectionKey> CONNECTION_CACHE = connectionCache();

    @Benchmark
    public int defaultTlsConnectionKeyHashCode() {
        return DEFAULT_TLS_KEY.hashCode();
    }

    @Benchmark
    public int namedGroupsConnectionKeyHashCode() {
        return NAMED_GROUPS_KEY.hashCode();
    }

    @Benchmark
    public ConnectionKey defaultTlsConnectionKeyCacheHit() {
        return CONNECTION_CACHE.get(DEFAULT_TLS_KEY);
    }

    @Benchmark
    public ConnectionKey namedGroupsConnectionKeyCacheHit() {
        return CONNECTION_CACHE.get(NAMED_GROUPS_KEY);
    }

    @Benchmark
    public ConnectionKey defaultTlsConnectionKeyCreateAndCacheHit() {
        return CONNECTION_CACHE.get(defaultTlsKey());
    }

    @Benchmark
    public ConnectionKey namedGroupsConnectionKeyCreateAndCacheHit() {
        return CONNECTION_CACHE.get(namedGroupsKey());
    }

    private static Map<ConnectionKey, ConnectionKey> connectionCache() {
        Map<ConnectionKey, ConnectionKey> cache = new ConcurrentHashMap<>();
        cache.put(DEFAULT_TLS_KEY, DEFAULT_TLS_KEY);
        cache.put(NAMED_GROUPS_KEY, NAMED_GROUPS_KEY);
        return cache;
    }

    private static Tls namedGroupsTls() {
        SSLParameters parameters = new SSLParameters();
        parameters.setNamedGroups(new String[] {"X25519MLKEM768", "x25519"});
        return Tls.builder().sslParameters(parameters).build();
    }

    private static ConnectionKey defaultTlsKey() {
        return ConnectionKey.create(SCHEME, HOST, PORT, TLS_DEFAULT, DNS_RESOLVER, DNS_ADDRESS_LOOKUP, PROXY);
    }

    private static ConnectionKey namedGroupsKey() {
        return ConnectionKey.create(SCHEME, HOST, PORT, TLS_NAMED_GROUPS, DNS_RESOLVER, DNS_ADDRESS_LOOKUP, PROXY);
    }
}
