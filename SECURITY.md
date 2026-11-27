# Security policy

> English | [简体中文](SECURITY.zh-Hans.md)

## Supported versions

For this fork, report against the current [`Xalalau/ferry` main](https://github.com/Xalalau/ferry) and include the commit. Upstream releases and their signed Android APKs are a different distribution. Older commits, debug APKs and private test deployments are not maintained.

## Reporting a vulnerability

Use GitHub's private vulnerability reporting for this repository when it is available. If private reporting is unavailable, request a private contact channel from the fork maintainer before sharing details. Never disclose device tokens, passwords, message contents or uploaded files publicly.

Include the affected commit, component, deployment shape, reproduction conditions and impact. Please allow the maintainer time to reproduce and prepare a coordinated fix before public disclosure.

## Deployment boundary

The current Ferry milestone is designed for a trusted private or link-local network:

- transport is HTTP, not HTTPS;
- LAN users able to observe traffic may read content or credentials;
- the optional shared password controls admission but is not an administrator account;
- admitted devices can manage the shared password, revoke other devices and recall any message without a time limit;
- backups contain private messages, files, hashed device tokens and the password verifier.

A TLS reverse proxy on a private network or VPN is supported through `-trusted-origin` (`FERRY_TRUSTED_ORIGIN` in Docker). It encrypts only the browser-to-proxy hop; the proxy-to-Ferry hop stays HTTP and should stay on loopback or a private network. The proxy does not make public exposure supported.

Listening on every interface (`-lan -listen 0.0.0.0:…`, or `FERRY_LISTEN_HOST=0.0.0.0` in Docker) is an explicit opt-in. In a bridge container it is still limited by the published port; on a host, or with host networking, every interface the firewall allows can reach Ferry.

In card mode, a joined device can automatically ask the server to preview a visible public HTTP(S) link from an existing message. Fetches are bounded, check the destination before connecting, follow no redirects, forward no Ferry credentials and accept website images only from the same origin. A recognized YouTube video ID can be sent to YouTube’s fixed oEmbed endpoint for its title. The server ignores embed HTML and provider-supplied image URLs. Blocking outbound web access on the server prevents these lookups without disabling chat; a separate client-side request can load the YouTube thumbnail. To suppress both paths, choose **Address only**. See [Privacy](PRIVACY.md).

Treat an unexpired ZIP download link as a secret: it grants temporary access to an export. The ZIP is streamed from the originals; Ferry does not store an archive file. Keep caches and disk buffering disabled for export responses in any reverse proxy you control, and do not log download tokens. Ferry cannot enforce retention rules in a third-party proxy or on the downloading device.

Do not publish Ferry directly to the Internet. Use a host firewall, a specific private listener address, a high port, and access controls appropriate for the network. TLS, hostile-network hardening and a stable security-support policy are future milestones.
