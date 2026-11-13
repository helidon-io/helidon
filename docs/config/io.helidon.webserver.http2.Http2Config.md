# io.<wbr>helidon.<wbr>webserver.<wbr>http2.<wbr>Http2Config

## Description

HTTP/2 server configuration

## Configuration options


<table>
<thead>
<tr>
<th>Key</th>
<th>Type</th>
<th>Default</th>
<th>Description</th>
</tr>
</thead>
<tbody>
<tr>
<td>
<code>validate-<wbr>response-<wbr>headers</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
<code>true</code>
</td>
<td>Whether to validate response headers</td>
</tr>
<tr>
<td>
<a id="log"></a>
<a href="io.helidon.http.HttpLogConfig.md">
<code>log</code>
</a>
</td>
<td>
<code>Http<wbr>LogConfig</code>
</td>
<td>
</td>
<td>HTTP Log configuration</td>
</tr>
<tr>
<td>
<code>max-<wbr>frame-<wbr>size</code>
</td>
<td>
<code>Integer</code>
</td>
<td>
<code>16384</code>
</td>
<td>The size of the largest frame payload that the sender is willing to receive in bytes</td>
</tr>
<tr>
<td>
<code>flow-<wbr>control-<wbr>timeout</code>
</td>
<td>
<code>Duration</code>
</td>
<td>
<code>PT15S</code>
</td>
<td>Outbound flow control stall timeout for each data fragment, configured as <code>java.<wbr>time.<wbr>Duration</code> or ISO-8601 text; expiration closes the entire HTTP/2 connection, including other active streams</td>
</tr>
<tr>
<td>
<code>send-<wbr>error-<wbr>details</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
<code>false</code>
</td>
<td>Whether to send error message over HTTP to client</td>
</tr>
<tr>
<td>
<code>initial-<wbr>window-<wbr>size</code>
</td>
<td>
<code>Integer</code>
</td>
<td>
<code>1048576</code>
</td>
<td>Initial window size in bytes advertised for stream-level flow control</td>
</tr>
<tr>
<td>
<code>validate-<wbr>path</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
<code>true</code>
</td>
<td>Whether to validate path characters and the HTTP/2 <code>:path</code> pseudo-header</td>
</tr>
<tr>
<td>
<code>max-<wbr>headers-<wbr>size</code>
</td>
<td>
<code>Integer</code>
</td>
<td>
<code>16384</code>
</td>
<td>Configure the maximum allowed headers size, which must be greater than <code>0</code></td>
</tr>
<tr>
<td>
<code>max-<wbr>empty-<wbr>frames</code>
</td>
<td>
<code>Integer</code>
</td>
<td>
<code>10</code>
</td>
<td>Maximum number of consecutive empty frames allowed on connection</td>
</tr>
<tr>
<td>
<code>max-<wbr>buffered-<wbr>entity-<wbr>size</code>
</td>
<td>
<code>Size</code>
</td>
<td>
<code>1 Mi<wbr>B</code>
</td>
<td>Configure the maximum size of a decoded entity materialized in memory, including <code>byte[]</code>, strings, forms, JSON, and explicit <code>io.<wbr>helidon.<wbr>http.<wbr>media.<wbr>Readable<wbr>Entity.<wbr>buffer(<wbr>)</code> calls</td>
</tr>
<tr>
<td>
<code>max-<wbr>rapid-<wbr>resets</code>
</td>
<td>
<code>Integer</code>
</td>
<td>
<code>50</code>
</td>
<td>Maximum number of rapid client resets within the check period and server-side resets for rejected or invalid requests over the connection lifetime before GOAWAY is sent, or <code>-1</code> to disable both reset-count checks; fixed internal bounds still apply to frames received after the server has locally reset a stream. Unread request data after a normal completed response is drained without resetting the stream.</td>
</tr>
<tr>
<td>
<code>max-<wbr>concurrent-<wbr>streams</code>
</td>
<td>
<code>Long</code>
</td>
<td>
<code>8192</code>
</td>
<td>Maximum number of concurrent streams that the server will allow</td>
</tr>
<tr>
<td>
<code>rapid-<wbr>reset-<wbr>check-<wbr>period</code>
</td>
<td>
<code>Duration</code>
</td>
<td>
<code>PT10S</code>
</td>
<td>Period for counting rapid resets(stream RST sent by client before any data have been sent by server)</td>
</tr>
<tr>
<td>
<code>validate-<wbr>request-<wbr>headers</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
<code>true</code>
</td>
<td>Whether to validate request headers</td>
</tr>
<tr>
<td>
<a id="requested-uri-discovery"></a>
<a href="io.helidon.http.RequestedUriDiscoveryContext.md">
<code>requested-<wbr>uri-<wbr>discovery</code>
</a>
</td>
<td>
<code>Requested<wbr>UriDiscovery<wbr>Context</code>
</td>
<td>
</td>
<td>Requested URI discovery settings</td>
</tr>
<tr>
<td>
<code>max-<wbr>header-<wbr>field-<wbr>count</code>
</td>
<td>
<code>Integer</code>
</td>
<td>
<code>1024</code>
</td>
<td>Maximum number of decoded request header fields, including pseudo-header fields and repeated fields; must be greater than zero</td>
</tr>
<tr>
<td>
<code>max-<wbr>header-<wbr>list-<wbr>size</code>
</td>
<td>
<code>Long</code>
</td>
<td>
<code>8192</code>
</td>
<td>The maximum field section size the server advertises to clients using the HTTP/2 <code>SETTINGS_<wbr>MAX_<wbr>HEADER_<wbr>LIST_<wbr>SIZE</code> setting</td>
</tr>
<tr>
<td>
<code>alt-<wbr>svc</code>
</td>
<td>
<code>Alt<wbr>SvcConfig</code>
</td>
<td>
</td>
<td>Explicit <code>Alt-<wbr>Svc</code> advertisement for responses handled by HTTP routing, excluding HTTP/2 subprotocol responses such as gRPC</td>
</tr>
</tbody>
</table>



## Usages

- <a href="io.helidon.webserver.spi.ProtocolConfig.md#http_2"><code>server.<wbr>protocols.<wbr>http_<wbr>2</code></a>
- <a href="io.helidon.webserver.spi.ProtocolConfig.md#http_2"><code>server.<wbr>sockets.<wbr>protocols.<wbr>http_<wbr>2</code></a>

---

See the [manifest](manifest.md) for all available types.
