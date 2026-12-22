/*
 * Copyright (c) 2022, 2026 Oracle and/or its affiliates.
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

package io.helidon.webclient.api;

import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import io.helidon.common.Api;
import io.helidon.common.GenericType;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.media.type.MediaType;
import io.helidon.common.tls.Tls;
import io.helidon.common.uri.UriEncoding;
import io.helidon.common.uri.UriFragment;
import io.helidon.common.uri.UriInfo;
import io.helidon.http.ClientRequestHeaders;
import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderValues;
import io.helidon.http.Headers;
import io.helidon.http.HttpException;
import io.helidon.http.HttpMediaType;
import io.helidon.http.HttpPrologue;
import io.helidon.http.Status;

/**
 * Request can be reused within a single thread, but it remembers all explicitly configured headers and URI.
 * Implementation is not expected to be thread safe!
 *
 * @param <T> type of the implementation, to support fluent API
 */
@Api.Stable
public interface ClientRequest<T extends ClientRequest<T>> {
    /**
     * Configure URI.
     * The string is encoded before it is resolved. To forward a server request target,
     * use {@link #requestTarget(io.helidon.http.HttpPrologue)}.
     *
     * @param uri uri to resolve against base URI, or to use if absolute
     * @return updated request
     */
    default T uri(String uri) {
        return uri(URI.create(UriEncoding.encodeUri(uri)));
    }

    /**
     * Configure path to call.
     *
     * @param uri path
     * @return updated request
     */
    default T path(String uri) {
        return uri(URI.create(UriEncoding.encodeUri(uri)));
    }

    /**
     * TLS configuration for this specific request.
     *
     * @param tls tls configuration
     * @return updated request
     */
    T tls(Tls tls);

    /**
     * Configure client-side TLS SNI for this request.
     * <p>
     * Request-level SNI overrides client-level SNI. A configured SNI host is also used as the TLS peer host for
     * endpoint identification.
     *
     * @param sni SNI configuration
     * @return updated request
     */
    default T sni(SniConfig sni) {
        Objects.requireNonNull(sni, "sni");
        throw new UnsupportedOperationException("SNI configuration is not supported by this request implementation");
    }

    /**
     * Configure client-side TLS SNI for this request.
     * <p>
     * Request-level SNI overrides client-level SNI. A configured SNI host is also used as the TLS peer host for
     * endpoint identification.
     *
     * @param sni SNI configuration builder
     * @return updated request
     */
    default T sni(Consumer<SniConfig.Builder> sni) {
        Objects.requireNonNull(sni, "sni");
        SniConfig.Builder builder = SniConfig.builder();
        sni.accept(builder);
        return sni(builder.buildPrototype());
    }

    /**
     * Proxy configuration for this specific request.
     *
     * @param proxy proxy configuration
     * @return updated request
     */
    T proxy(Proxy proxy);

    /**
     * Configure an existing URI.
     *
     * @param uri uri to resolve against base URI, or to use if absolute
     * @return updated request
     */
    T uri(URI uri);

    /**
     * Replace the request path and query with the target from an HTTP prologue.
     * This can be used to forward a server request using its {@code prologue()} while retaining this client's
     * destination scheme, host, and port. The configured base path, query, fragment, and URI template are replaced;
     * the method, headers, and URI encoding setting are unchanged.
     * <p>
     * With URI encoding enabled (the default), the raw path and query are preserved, including percent-escape spelling,
     * matrix parameters, query ordering, repeated parameters, and an empty query delimiter. Reading query parameters
     * does not change the target. Explicit query parameter mutations rebuild the query; changing the path leaves an
     * unmodified query intact. The prologue's fragment is not copied.
     * <p>
     * Origin-form targets must start with {@code /}. For absolute-form HTTP or HTTPS targets, only the raw path and query
     * are copied; an empty path is sent as {@code /}. Asterisk-form and authority-form targets are not supported.
     * <p>
     * The default implementation throws {@link UnsupportedOperationException}. Implementations that support forwarding
     * must override this method.
     *
     * @param prologue prologue containing the request target to forward
     * @return updated request
     * @throws IllegalArgumentException if the target form is unsupported or the raw path or query is invalid
     * @throws UnsupportedOperationException if this request implementation does not support request-target forwarding
     */
    default T requestTarget(HttpPrologue prologue) {
        Objects.requireNonNull(prologue, "prologue");
        throw new UnsupportedOperationException("Request target forwarding is not supported by this request implementation");
    }

    /**
     * Socket address to use. This can be used to connect to a UNIX domain socket.
     * Note that if UNIX domain socket address is configured, all other address configuration is ignored.
     * This includes if it is configured as a base address on the client.
     * <p>
     * An {@link java.net.InetSocketAddress} updates the logical URI host and port. A {@link UnixDomainSocketAddress}
     * overrides the physical transport only, so the request URI, resolved against the client base URI, still provides
     * the logical HTTP authority. For TLS over a UNIX domain socket, the resolved URI host and port are used for SNI
     * and endpoint identification, while the UNIX domain socket path is used only for transport.
     *
     * @param socketAddress socket address to use, this will override any other address configuration
     * @return updated request
     */
    @SuppressWarnings("unchecked")
    default T address(SocketAddress socketAddress) {
        return (T) this;
    }

    /**
     * Configure request URI. This always replaces the existing URI (even if base URI is configured).
     *
     * @param uri uri to resolve against base URI, or to use if absolute
     * @return updated request
     */
    T uri(ClientUri uri);

    /**
     * Set an HTTP header.
     *
     * @param header header to set
     * @return updated request
     */
    T header(Header header);

    /**
     * Set an HTTP header.
     *
     * @param name   header name
     * @param values header values
     * @return updated request
     */
    default T header(HeaderName name, String... values) {
        return header(HeaderValues.create(name, true, false, values));
    }

    /**
     * Set an HTTP header with multiple values.
     *
     * @param name   header name
     * @param values header values
     * @return updated request
     */
    default T header(HeaderName name, List<String> values) {
        return header(HeaderValues.create(name, values));
    }

    /**
     * Configure headers. Copy all headers from supplied {@link Headers} instance.
     *
     * @param headers to copy
     * @return updated request
     */
    T headers(Headers headers);

    /**
     * Update headers.
     *
     * @param headersConsumer consumer of client request headers
     * @return updated request
     */
    T headers(Consumer<ClientRequestHeaders> headersConsumer);

    /**
     * Accepted media types. Supports quality factor and wildcards.
     *
     * @param accepted media types to accept
     * @return updated request
     */
    default T accept(HttpMediaType... accepted) {
        return headers(it -> it.accept(accepted));
    }

    /**
     * Accepted media types. Supports quality factor and wildcards.
     *
     * @param acceptedTypes media types to accept
     * @return updated request
     */
    default T accept(MediaType... acceptedTypes) {
        return headers(it -> it.accept(acceptedTypes));
    }

    /**
     * Sets the content type of the request.
     *
     * @param contentType content type of the request.
     * @return updated request
     */
    default T contentType(MediaType contentType) {
        return headers(it -> it.contentType(contentType));
    }

    /**
     * Replace a placeholder in URI with an actual value.
     *
     * @param name  name of parameter
     * @param value value of parameter
     * @return updated request
     */
    T pathParam(String name, String value);

    /**
     * Add query parameter.
     *
     * @param name   name of parameter
     * @param values value(s) of parameter
     * @return updated request
     */
    T queryParam(String name, String... values);

    /**
     * Set fragment of the URI.
     *
     * @param fragment fragment
     * @return updated request
     */
    default T fragment(String fragment) {
        return fragment(UriFragment.createFromDecoded(fragment));
    }

    /**
     * Set fragment of the URI.
     *
     * @param fragment fragment
     * @return updated request
     */
    T fragment(UriFragment fragment);

    /**
     * Whether to follow redirects.
     *
     * @param followRedirects follow redirects
     * @return updated request
     */
    T followRedirects(boolean followRedirects);

    /**
     * Max number of the followed redirects.
     *
     * @param maxRedirects max followed redirects
     * @return updated request
     */
    T maxRedirects(int maxRedirects);

    /**
     * Whether to follow redirects.
     *
     * @return follow redirects
     */
    boolean followRedirects();

    /**
     * Maximal number of redirects to follow. This is to prevent infinite redirects.
     *
     * @return max number of redirects
     */
    int maxRedirects();

    /**
     * Request without an entity.
     *
     * @return response
     */
    default HttpClientResponse request() {
        return submit(BufferData.EMPTY_BYTES);
    }

    /**
     * Get a (mutable) instance of outgoing headers.
     *
     * @return client request headers
     */
    ClientRequestHeaders headers();

    /**
     * Request without sending an entity.
     *
     * @param type type of entity
     * @param <E>  type of entity
     * @return correctly typed response
     * @see #request()
     */
    default <E> ClientResponseTyped<E> request(Class<E> type) {
        HttpClientResponse response = request();
        return new ClientResponseTypedImpl<>(response, type);
    }

    /**
     * Request without sending an entity.
     *
     * @param type generic type of entity
     * @param <E>  type of entity
     * @return correctly typed response
     * @see #request()
     */
    default <E> ClientResponseTyped<E> request(GenericType<E> type) {
        HttpClientResponse response = request();
        return new ClientResponseTypedImpl<>(response, type);
    }

    /**
     * Request entity without sending a request entity, asking for entity only.
     * This method will fail if the status is not in successful family.
     *
     * @param type type of requested entity
     * @return correctly typed entity
     * @throws io.helidon.http.HttpException in case the response status is not success
     * @param <E> type of the entity to read from the response
     */
    default <E> E requestEntity(Class<E> type) throws HttpException {
        ClientResponseTyped<E> typedResponse = request(type);
        if (typedResponse.status().family() == Status.Family.SUCCESSFUL) {
            return typedResponse.entity();
        }
        if (typedResponse.status() == Status.BAD_REQUEST_400) {
            throw new IllegalArgumentException("Failed to read entity, received bad request");
        }
        throw new IllegalStateException(typedResponse.status() + ": Failed to read entity, as response status is not success");
    }

    /**
     * Request entity without sending a request entity, asking for entity only.
     * This method will fail if the status is not in successful family.
     *
     * @param type generic type of requested entity
     * @return correctly typed entity
     * @throws io.helidon.http.HttpException in case the response status is not success
     * @param <E> type of the entity to read from the response
     */
    default <E> E requestEntity(GenericType<E> type) throws HttpException {
        ClientResponseTyped<E> typedResponse = request(type);
        if (typedResponse.status().family() == Status.Family.SUCCESSFUL) {
            return typedResponse.entity();
        }
        if (typedResponse.status() == Status.BAD_REQUEST_400) {
            throw new IllegalArgumentException("Failed to read entity, received bad request");
        }
        throw new IllegalStateException(typedResponse.status() + ": Failed to read entity, as response status is not success");
    }

    /**
     * Submit an entity.
     * For HTTP/1.1 streamed entities, entity writing can run on a helper virtual thread using the current Helidon context.
     * This includes {@link io.helidon.http.media.InstanceWriter#write(java.io.OutputStream)} and
     * {@link io.helidon.http.media.EntityWriter} implementations without instance-writer support.
     * The writer can prepare request headers before its first output, and this method waits for the writer to terminate,
     * including when an early response cancels the upload. Writers must release owned resources when output fails.
     * Custom writers must not assume caller-thread affinity or propagation of arbitrary thread-local state.
     *
     * @param entity request entity
     * @return response
     */
    HttpClientResponse submit(Object entity);

    /**
     * Submit an entity and request a specific type.
     * The entity-writing behavior described by {@link #submit(Object)} also applies.
     *
     * @param entity        request entity
     * @param requestedType type of response entity
     * @param <E>           type of response entity
     * @return correctly typed response
     */
    default <E> ClientResponseTyped<E> submit(Object entity, Class<E> requestedType) {
        HttpClientResponse response = submit(entity);
        return new ClientResponseTypedImpl<>(response, requestedType);
    }

    /**
     * Submit an entity and request a specific type.
     * The entity-writing behavior described by {@link #submit(Object)} also applies.
     *
     * @param entity        request entity
     * @param requestedType generic type of response entity
     * @param <E>           type of response entity
     * @return correctly typed response
     */
    default <E> ClientResponseTyped<E> submit(Object entity, GenericType<E> requestedType) {
        HttpClientResponse response = submit(entity);
        return new ClientResponseTypedImpl<>(response, requestedType);
    }

    /**
     * Handle output stream and submit the request.
     * For HTTP/1.1, request headers are sent before invoking the handler when negotiating {@code Expect: 100-continue}.
     * An early final response or a redirect that discards the request entity can therefore bypass the handler entirely.
     * Configure request headers before calling this method, rather than inside the handler.
     * <p>
     * A handler that writes no bytes can still trigger the HTTP/1.1 handshake when the content length is unknown.
     * An explicit content length of zero bypasses the handshake. A method-preserving redirect received after an upload
     * can invoke the handler again to replay the entity. Account for both bypass and replay when the handler has side
     * effects or consumes a one-shot source.
     * <p>
     * With HTTP/2, a write or close can throw {@link RequestBodyStoppedException} if the server completes its
     * response and stops the upload. This can also happen if the client receives final response headers while
     * waiting for {@code 100 Continue}. In that case, the response body and trailers may still be pending.
     * Release any resources held by the handler and let the exception propagate so the client can continue
     * processing the response.
     *
     * @param outputStreamConsumer handler that writes and closes the request output stream
     * @return response
     */
    HttpClientResponse outputStream(OutputStreamHandler outputStreamConsumer);

    /**
     * Handle output stream and request a specific type.
     * The handler behavior described by {@link #outputStream(OutputStreamHandler)} also applies.
     *
     * @param outputStreamConsumer output stream consumer to write request entity
     * @param requestedType        type of response entity
     * @param <T>                  type of response entity
     * @return correctly typed response
     */
    default <T> ClientResponseTyped<T> outputStream(OutputStreamHandler outputStreamConsumer, Class<T> requestedType) {
        HttpClientResponse response = outputStream(outputStreamConsumer);
        return new ClientResponseTypedImpl<>(response, requestedType);
    }

    /**
     * Resolved URI that will be used to invoke this request.
     *
     * @return URI to invoke
     */
    UriInfo resolvedUri();

    /**
     * This method is for explicit connection use by this request.
     *
     * @param connection connection to use for this request
     * @return updated client request
     */
    @Api.Internal
    T connection(ClientConnection connection);

    /**
     * Disable uri encoding.
     *
     * @param skip set to {@code true} to disable URI encoding ({@code false} by default)
     * @return updated client request
     */
    T skipUriEncoding(boolean skip);

    /**
     * Add a property to be used by this request.
     *
     * @param propertyName  property name
     * @param propertyValue property value
     * @return updated builder instance
     */
    T property(String propertyName, String propertyValue);

    /**
     * Whether to use keep alive with this request.
     *
     * @param keepAlive use keep alive
     * @return updated client request
     */
    T keepAlive(boolean keepAlive);

    /**
     * Read timeout for this request.
     *
     * @param readTimeout response read timeout
     * @return updated client request
     */
    T readTimeout(Duration readTimeout);

    /**
     * Set how long to wait for a response to {@code Expect: 100-continue} before sending the request body.
     * <p>
     * For HTTP/1.1, if a transport write or close fails during {@link #outputStream(OutputStreamHandler)}
     * after the server sends {@code 100 Continue}, the client also uses this timeout to read the final
     * response headers. If it receives a 4xx or 5xx response in time, it returns that response.
     * Otherwise, it propagates the original write or close failure.
     * This second wait is capped at one second and shortened by a smaller nonzero {@link #readTimeout(Duration)
     * read timeout}, with a minimum of one millisecond.
     *
     * @param readContinueTimeout timeout for this request
     * @return updated client request
     * @see HttpClientConfig#readContinueTimeout()
     */
    T readContinueTimeout(Duration readContinueTimeout);

    /**
     * Whether Expect 100-Continue header is sent to verify server availability before sending an entity.
     * Can be used to override the setting inherited from {@link HttpClientConfig#sendExpectContinue()}
     * on a per-request basis.
     *
     * @param sendExpectContinue value to override behavior for a single request
     * @return updated client request
     */
    T sendExpectContinue(boolean sendExpectContinue);

    /**
     * Handle output stream.
     */
    interface OutputStreamHandler {
        /**
         * Handle the output stream.
         * A write can end the upload early as described by {@link ClientRequest#outputStream(OutputStreamHandler)}.
         * Use try-with-resources or a {@code finally} block for cleanup. Let unchecked exceptions from writes,
         * including {@link RequestBodyStoppedException}, propagate out of the handler.
         *
         * @param out output stream to write data to
         * @throws java.io.IOException in case the write fails
         */
        void handle(OutputStream out) throws IOException;
    }
}
