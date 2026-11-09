# io.<wbr>helidon.<wbr>server.<wbr>features.<wbr>static<wbr>Content.<wbr>path.<wbr>hidden<wbr>Paths.<wbr>Deny<wbr>Config

## Description

Configuration for server.features.static-content.path.hidden-paths.deny

## Configuration options


<table>
<thead>
<tr>
<th>Key</th>
<th>Type</th>
<th>Description</th>
</tr>
</thead>
<tbody>
<tr>
<td>
<code>exact</code>
</td>
<td>
<code>List&lt;<wbr>String&gt;</code>
</td>
<td>Exact strings to deny</td>
</tr>
<tr>
<td>
<code>pattern</code>
</td>
<td>
<code>List&lt;<wbr>Pattern&gt;</code>
</td>
<td>Patterns specifying strings to deny</td>
</tr>
<tr>
<td>
<code>prefix</code>
</td>
<td>
<code>List&lt;<wbr>String&gt;</code>
</td>
<td>Prefixes specifying strings to deny</td>
</tr>
<tr>
<td>
<code>suffix</code>
</td>
<td>
<code>List&lt;<wbr>String&gt;</code>
</td>
<td>Suffixes specifying strings to deny</td>
</tr>
</tbody>
</table>



## Usages

- <a href="io.helidon.webserver.staticcontent.FileSystemHandlerConfig.md#hidden-paths"><code>server.<wbr>features.<wbr>static-<wbr>content.<wbr>path.<wbr>hidden-<wbr>paths.<wbr>deny</code></a>

---

See the [manifest](manifest.md) for all available types.
