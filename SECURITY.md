# Security policy

> English | [简体中文](SECURITY.zh-Hans.md)

## Supported versions

Security fixes target the latest commit on `main` and the latest [GitHub Release](https://github.com/max1874/ferry/releases/latest). This includes the signed Android APK attached to the latest Release; its app version is independent of the server version. Older releases, old commits, debug APKs and private test deployments are not maintained.

## Reporting a vulnerability

Use [GitHub’s private vulnerability reporting](https://github.com/max1874/ferry/security/advisories/new) when available. If private reporting is unavailable, [open an issue](https://github.com/max1874/ferry/issues) asking the maintainer for a private contact channel. Keep exploit details, tokens (device, API or AI), passwords, message contents and uploaded files out of the public issue.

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

v1.0.5 has one shared history. Named timelines in the current source organize history; they do not isolate users. Every joined device can access any timeline or clear its history with confirmation. Only ordinary named timelines can be renamed or removed. Default and the managed Agent timeline are protected by ID, not by display name. Hiding the managed timeline from the catalog when local AI is off does not change permissions for direct history access by ID. A local opening password gates the interface on one installation; it does not change these permissions or encrypt files.

API tokens (`read` and `read_write`) delegate access across timelines, not to a single timeline. Use `read` unless the tool needs to change content: `read_write` can edit text and recall individual messages, including other devices’ messages. Neither scope grants device or settings access. The owning device’s authenticated bearer is sufficient to manage its own API tokens. If a local app lock is configured, Web prompts for fresh proof before displaying a newly issued secret; neither the local password nor proof is sent to or enforced by the server. This prompt does not protect against theft of a device bearer.

Both API and AI token secrets start with `ferry_int_` followed by 43 URL-safe characters. The server stores its hash and last four characters, not the full value. Keep the bearer out of URLs, logs and issue reports. If it leaks, regenerate or revoke it on the owning device; the old value stops authorizing new requests immediately. If the device bearer leaks, revoke the device to invalidate all its integration tokens. Restarting the server does not revoke them.

Local AI is off by default. Under the standard policy a joined device can enable **AI compatibility**, generate the dedicated AI token for pi-ferry and submit work. An [existing restrictive device policy](docs/docker-deployment.md) still limits those actions. The AI token (`ai_bridge`) is bound to the enabled timeline’s ID. It can claim explicitly submitted work, publish its result and update its own menus, not read history/files, invoke Pi as a user or manage settings. A `read_write` API token can still change shared text but cannot enqueue work. Keep the AI token in a private file on the connector host and protect the model endpoint on the private network. Disable AI and disconnect before restoring a backup; review device access and credentials before reconnecting. See [Local AI](docs/user-guide.md#local-ai).

Outside the managed AI timeline, in card mode, a joined device can automatically ask the server to preview a visible public HTTP(S) link from an existing message. Fetches are bounded, check the destination before connecting, follow no redirects, forward no Ferry credentials and accept website images only from the same origin. For a recognized YouTube video, the server constructs fixed YouTube URLs from the validated ID for the title (oEmbed) and optional description (public watch-page metadata). It does not render the page, follow provider-supplied embed HTML or use a provider-supplied thumbnail URL. Blocking outbound web access on the server prevents these lookups without disabling chat; it does **not** block browser-side requests.

The Web app can request a thumbnail directly from `i.ytimg.com`. Only a user activating a thumbnail loads a sandboxed, privacy-enhanced iframe. The Web page’s frame policy admits `https://www.youtube-nocookie.com/embed/`, not arbitrary publishers, embeds or player scripts in Ferry itself. The page retains `no-referrer`; only the player frame uses `strict-origin`, so its request can identify the Ferry origin (including a private hostname/IP and port), not the page path or query. The thumbnail omits the referrer and credentials, but may carry an `Origin` header. Disable **Show YouTube video previews** for videos or choose **Address only** for all links. See [Privacy](PRIVACY.md).

Treat an unexpired ZIP download link as a secret: a full-export link grants temporary access to its timeline’s transcript and attachments; a group link grants access only to the requested live files from that batch. Neither requires the recipient of the link to know your device token. The ZIP is streamed from the originals; Ferry does not store an archive file. Keep caches and disk buffering disabled for export responses in any reverse proxy you control, and do not log download tokens. Ferry cannot enforce retention rules in a third-party proxy or on the downloading device.
