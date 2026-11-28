# Security policy

> English | [简体中文](SECURITY.zh-Hans.md)

## Supported versions

For this fork, report against the current [Xalalau/ferry `main`](https://github.com/Xalalau/ferry/tree/main) and include the exact commit. Upstream’s security policy covers its own `main` and latest [GitHub Release](https://github.com/max1874/ferry/releases/latest), including the attached signed Android APK; its app version is independent of the server version. Older releases, old commits, debug APKs and private test deployments are not maintained.

## Reporting a vulnerability

For this fork, use [private vulnerability reporting](https://github.com/Xalalau/ferry/security/advisories/new) if enabled. For a flaw in an upstream release, use [upstream’s security policy](https://github.com/max1874/ferry/security/policy). If private reporting is unavailable, ask the affected maintainer for a private contact channel without disclosing the vulnerability. Keep exploit details, tokens (device, API or AI), passwords, message contents and uploaded files out of the public issue.

Include the affected release or source commit, component, deployment shape, reproduction conditions and impact. Please allow the maintainer time to reproduce and prepare a coordinated fix before public disclosure.

## Deployment boundary

The current Ferry milestone is designed for a trusted private or link-local network:

- transport is HTTP, not HTTPS;
- LAN users able to observe traffic may read content or credentials;
- the optional shared password controls admission but is not an administrator account;
- admitted devices can manage the shared password, revoke other devices and recall any message without a time limit;
- backups contain private messages, files, hashed device tokens and the password verifier.

A TLS reverse proxy on a private network or VPN is supported through `-trusted-origin` (`FERRY_TRUSTED_ORIGIN` in Docker). It encrypts only the browser-to-proxy hop; the proxy-to-Ferry hop stays HTTP and should stay on loopback or a private network. The proxy does not make public exposure supported.

Listening on every interface (`-lan -listen 0.0.0.0:…`, or `FERRY_LISTEN_HOST=0.0.0.0` in Docker) is an explicit opt-in. In a bridge container it is still limited by the published port; on a host, or with host networking, every interface the firewall allows can reach Ferry.

Do not expose Ferry directly to the Internet. Use a host firewall, a specific private listener address, a high port, and access controls appropriate for the network.

## Additional considerations for the current source (after v1.0.5)

v1.0.5 has one shared history. Named timelines in the current source organize history; they do not isolate users. Every joined device can access any timeline or clear its history with confirmation. Only ordinary named timelines can be renamed or removed. Default and the managed AI timeline are protected by immutable ID, not by display name. Hiding the managed timeline from the catalog when AI compatibility is off does not change permissions for direct history access by ID. A local opening password gates the interface on one installation; it does not change these permissions or encrypt files.

API tokens (`read` and `read_write`) delegate access across timelines, not to a single timeline. Use `read` unless the tool needs to change content: `read_write` can edit text and recall individual messages, including other devices’ messages. Neither scope grants device or settings access, download-ticket issuance or access to the server storage meter. The meter reveals the attachment filesystem’s total and available capacity only to joined devices, not the path or a file listing. The owning device’s authenticated bearer is sufficient to manage its own API tokens. If a local app lock is configured, Web prompts for fresh proof before displaying a newly issued secret; neither the local password nor proof is sent to or enforced by the server. This prompt does not protect against theft of a device bearer.

Both API and AI token secrets start with `ferry_int_` followed by 43 URL-safe characters. The server stores its hash and last four characters, not the full value. Keep the bearer out of URLs, logs and issue reports. If it leaks, regenerate or revoke it on the owning device; the old value stops authorizing new requests immediately. If the device bearer leaks, revoke the device to invalidate all its integration tokens. Restarting the server does not revoke them.

**AI compatibility** is off by default. Under the standard policy a joined device can enable it, generate the dedicated AI token and submit work. An [existing restrictive device policy](docs/docker-deployment.md) still limits those actions. The `ai_bridge` token is bound to the managed timeline’s immutable ID. It can claim explicit submissions, read the exact admitted file set for a live negotiated media prompt, publish results for its leases and update its own menus. It cannot submit work as a user, browse history or read arbitrary files, manage settings, register arbitrary endpoints or add commands outside the negotiated protocol. A `read_write` API token can change shared text but cannot enqueue work.

The browser submits to Ferry. A connector polls Ferry over the trusted network; the token limits its access to Ferry, not what it can do with input it receives. Give the secret only to a connector you trust that implements the [Ferry protocol](docs/ai-connector-protocol.md). Check its processing destinations and retention policy. For example, standalone pi-ferry enforces loopback origins, disables tools and has no cloud fallback; these are not server guarantees for other connectors. If you choose the [pi-ferry](https://github.com/Xalalau/pi-ferry) live Pi Web connector, it instead uses the shared session’s existing tools, workspace and model provider. Do not share a session with operators you would not trust to use those tools or read the answers. A private token file is not a sandbox against a tool running as that user. Protect the token on the connector host, keep private services off the public network, and [disable AI and disconnect before restoring a backup](docs/user-guide.md#ai-compatibility). Review device access and credentials before reconnecting.

Outside the managed AI timeline, in card mode, a joined device can automatically ask the server to preview a visible public HTTP(S) link from an existing message. Fetches are bounded, check the destination before connecting, follow no redirects, forward no Ferry credentials and accept website images only from the same origin. For a recognized YouTube video, the server constructs fixed YouTube URLs from the validated ID for the title (oEmbed) and optional description (public watch-page metadata). It does not render the page, follow provider-supplied embed HTML or use a provider-supplied thumbnail URL. Blocking outbound web access on the server prevents these lookups without disabling chat; it does **not** block browser-side requests.

The Web app can request a thumbnail directly from `i.ytimg.com`. Only a user activating a thumbnail loads a sandboxed, privacy-enhanced iframe. The Web page’s frame policy admits `https://www.youtube-nocookie.com/embed/`, not arbitrary publishers, embeds or player scripts in Ferry itself. The page retains `no-referrer`; only the player frame uses `strict-origin`, so its request can identify the Ferry origin (including a private hostname/IP and port), not the page path or query. The thumbnail omits the referrer and credentials, but may carry an `Origin` header. Disable **Show YouTube video previews** for videos or choose **Address only** for all links. See [Privacy](PRIVACY.md).

Treat file and ZIP ticket URLs as credentials. Anyone who can reach Ferry and has a live single-file ticket can request the original without a device bearer, including playback ranges; `?play=1` does not confer access to another file. ZIP tickets have a different scope: a full-export link grants temporary access to its timeline’s transcript and attachments; a group link grants access only to the requested live files from that batch. Neither requires the recipient of the link to know your device token. The ZIP is streamed from the originals; Ferry does not store an archive file. Keep caches and disk buffering disabled for export responses in any reverse proxy you control, and do not log download tokens. Ferry cannot enforce retention rules in a third-party proxy or on the downloading device.
