# io.<wbr>helidon.<wbr>json.<wbr>smile.<wbr>Smile<wbr>Config

## Description

Configuration of Smile encoding and decoding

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
<code>max-<wbr>replay-<wbr>size</code>
</td>
<td>
<code>Size</code>
</td>
<td>
</td>
<td>Maximum capacity to which a marked Smile stream input buffer may grow (unlimited when absent)</td>
</tr>
<tr>
<td>
<code>raw-<wbr>binary-<wbr>enabled</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
</td>
<td>The writer emits raw binary when enabled and uses 7-bit encoding by default (false), while readers use the incoming Smile header to determine whether raw binary is permitted</td>
</tr>
<tr>
<td>
<code>emit-<wbr>end-<wbr>mark</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
</td>
<td>Whether to emit the optional Smile end marker when closing a generator (disabled by default)</td>
</tr>
<tr>
<td>
<code>shared-<wbr>key-<wbr>strings</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
<code>true</code>
</td>
<td>Whether to enable shared key string references</td>
</tr>
<tr>
<td>
<code>shared-<wbr>value-<wbr>strings</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
</td>
<td>Whether to enable shared value string references (disabled by default)</td>
</tr>
</tbody>
</table>



## Usages

- <a href="io.helidon.http.media.json.smile.SmileSupport.md#smile-config"><code>clients.<wbr>media-<wbr>context.<wbr>media-<wbr>supports.<wbr>smile.<wbr>smile-<wbr>config</code></a>
- <a href="io.helidon.http.media.json.smile.SmileSupport.md#smile-config"><code>security.<wbr>providers.<wbr>idcs-<wbr>role-<wbr>mapper.<wbr>oidc-<wbr>config.<wbr>webclient.<wbr>media-<wbr>context.<wbr>media-<wbr>supports.<wbr>smile.<wbr>smile-<wbr>config</code></a>
- <a href="io.helidon.http.media.json.smile.SmileSupport.md#smile-config"><code>security.<wbr>providers.<wbr>oidc.<wbr>webclient.<wbr>media-<wbr>context.<wbr>media-<wbr>supports.<wbr>smile.<wbr>smile-<wbr>config</code></a>
- <a href="io.helidon.http.media.json.smile.SmileSupport.md#smile-config"><code>server.<wbr>features.<wbr>security.<wbr>security.<wbr>providers.<wbr>idcs-<wbr>role-<wbr>mapper.<wbr>oidc-<wbr>config.<wbr>webclient.<wbr>media-<wbr>context.<wbr>media-<wbr>supports.<wbr>smile.<wbr>smile-<wbr>config</code></a>
- <a href="io.helidon.http.media.json.smile.SmileSupport.md#smile-config"><code>server.<wbr>features.<wbr>security.<wbr>security.<wbr>providers.<wbr>oidc.<wbr>webclient.<wbr>media-<wbr>context.<wbr>media-<wbr>supports.<wbr>smile.<wbr>smile-<wbr>config</code></a>
- <a href="io.helidon.http.media.json.smile.SmileSupport.md#smile-config"><code>server.<wbr>media-<wbr>context.<wbr>media-<wbr>supports.<wbr>smile.<wbr>smile-<wbr>config</code></a>
- <a href="io.helidon.http.media.json.smile.SmileSupport.md#smile-config"><code>server.<wbr>sockets.<wbr>media-<wbr>context.<wbr>media-<wbr>supports.<wbr>smile.<wbr>smile-<wbr>config</code></a>

---

See the [manifest](manifest.md) for all available types.
