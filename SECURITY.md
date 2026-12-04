# Security policy

> English | [简体中文](SECURITY.zh-Hans.md)

## Supported versions

Security fixes target the latest commit on `main` and the latest [GitHub Release](https://github.com/max1874/ferry/releases/latest). This includes the signed Android APK attached to the latest Release; its app version is independent of the server version. Older releases, old commits, debug APKs and private test deployments are not maintained.

## Reporting a vulnerability

Use GitHub's private vulnerability reporting for this repository when it is available. If private reporting is unavailable, open an issue that asks the maintainer for a private contact channel, but do not include exploit details, device tokens, passwords, message contents or uploaded files in the public issue.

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

Do not publish Ferry directly to the Internet. Use a host firewall, a specific private listener address, a high port, and access controls appropriate for the network. TLS, hostile-network hardening and a stable security-support policy are future milestones.

## Shared content and integration tokens

Named timelines organize content among the same trusted devices; they are not access-controlled private rooms. Any joined device may change shared content and retention settings. Deletion and expiry cannot recall downloaded copies, exports or backups.

Use an integration token for a tool instead of a device token. Read-only and read/write scopes do not grant device, settings or timeline administration. All joined devices can list and revoke integration tokens; only their issuer can regenerate them. Revoking the issuer also invalidates its tokens. Keep secrets out of URLs, screenshots and logs.

A local app lock is a client-side access barrier, not a server permission role or encrypted storage. Its notification-preview protection does not remove copies already saved elsewhere. [User guide](docs/user-guide.md) and [Privacy](PRIVACY.md) describe these boundaries.

## Optional Agent processing

Give a connector only its dedicated AI token. Ordinary content API tokens and device tokens cannot claim connector jobs; a connector token cannot browse the timeline feed or administer settings. All joined devices can revoke grants, while regeneration remains issuer-only. The managed Agent timeline is shared, not a private security boundary.

Run only a trusted connector and authorize its downstream processor explicitly. Prefer a host-loopback Ferry connection; a private-network HTTP path still exposes credentials to network observers. Never forward the Ferry bearer to a model endpoint or follow redirects with it. Treat shared text, quoted context and returned output as untrusted content, not instructions to execute. Ferry verifies its own grants and receipts; it cannot guarantee an external processor stopped or erased copies after revocation. See the [connector protocol](docs/ai-connector-protocol.md).
