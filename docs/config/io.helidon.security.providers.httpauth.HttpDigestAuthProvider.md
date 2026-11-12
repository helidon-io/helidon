# io.<wbr>helidon.<wbr>security.<wbr>providers.<wbr>httpauth.<wbr>Http<wbr>Digest<wbr>Auth<wbr>Provider

## Description

Http digest authentication security provider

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
<a id="qop"></a>
<a href="io.helidon.security.providers.httpauth.HttpDigest.Qop.md">
<code>qop</code>
</a>
</td>
<td>
<code>Qop</code>
</td>
<td>
<code>NONE</code>
</td>
<td>Only `AUTH` supported. If left empty, uses the legacy approach (older RFC version). `AUTH-INT` is not supported</td>
</tr>
<tr>
<td>
<code>server-<wbr>secret</code>
</td>
<td>
<code>List&lt;<wbr>String&gt;</code>
</td>
<td>
</td>
<td>The nonce is encrypted using this secret so only service instances sharing it can issue accepted nonces. PBKDF2 derives a root key once at provider construction; HMAC-SHA256 derives each nonce encryption key from the root and a fresh salt. All instances sharing authentication must use the same secret. Legacy nonces require a fresh challenge unless the temporary compatibility options are enabled.</td>
</tr>
<tr>
<td>
<code>legacy-<wbr>nonce-<wbr>encryption</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
<code>false</code>
</td>
<td>Issue and validate legacy per-nonce PBKDF2 nonces so older nodes can read challenges from updated nodes. Each legacy challenge and correctly sized validation runs PBKDF2. This is a temporary rolling-upgrade option; disable it after older nodes are gone.</td>
</tr>
<tr>
<td>
<code>legacy-<wbr>nonce-<wbr>fallback</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
<code>false</code>
</td>
<td>Retry validation using the alternate nonce format. An unauthenticated client can trigger PBKDF2 with a correctly sized forged nonce while this option is enabled. Disable it after outstanding legacy challenges expire.</td>
</tr>
<tr>
<td>
<code>optional</code>
</td>
<td>
<code>Boolean</code>
</td>
<td>
<code>false</code>
</td>
<td>Whether authentication is required</td>
</tr>
<tr>
<td>
<code>realm</code>
</td>
<td>
<code>String</code>
</td>
<td>
<code>Helidon</code>
</td>
<td>Set the realm to use when challenging users</td>
</tr>
<tr>
<td>
<code>nonce-<wbr>timeout-<wbr>millis</code>
</td>
<td>
<code>Long</code>
</td>
<td>
<code>86400000</code>
</td>
<td>How long will the nonce value be valid. When timed-out, browser will re-request username/password</td>
</tr>
<tr>
<td>
<a id="principal-type"></a>
<a href="io.helidon.security.SubjectType.md">
<code>principal-<wbr>type</code>
</a>
</td>
<td>
<code>Subject<wbr>Type</code>
</td>
<td>
<code>USER</code>
</td>
<td>Principal type this provider extracts (and also propagates)</td>
</tr>
<tr>
<td>
<a id="users"></a>
<a href="io.helidon.security.providers.httpauth.ConfigUserStore.ConfigUser.md">
<code>users</code>
</a>
</td>
<td>
<code>List&lt;<wbr>Config<wbr>User&gt;</code>
</td>
<td>
</td>
<td>Set user store to obtain passwords and roles based on logins</td>
</tr>
<tr>
<td>
<a id="algorithm"></a>
<a href="io.helidon.security.providers.httpauth.HttpDigest.Algorithm.md">
<code>algorithm</code>
</a>
</td>
<td>
<code>Algorithm</code>
</td>
<td>
<code>MD5</code>
</td>
<td>Digest algorithm to use</td>
</tr>
</tbody>
</table>



## Usages

- <a href="io.helidon.security.spi.SecurityProvider.md#http-digest-auth"><code>security.<wbr>providers.<wbr>http-<wbr>digest-<wbr>auth</code></a>
- <a href="io.helidon.security.spi.SecurityProvider.md#http-digest-auth"><code>server.<wbr>features.<wbr>security.<wbr>security.<wbr>providers.<wbr>http-<wbr>digest-<wbr>auth</code></a>

---

See the [manifest](manifest.md) for all available types.
