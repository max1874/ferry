# Docker deployment

> English | [简体中文](docker-deployment.zh-Hans.md)

For a new installation, start with the [README](../README.md). For an existing installation, [stop writes and back up the whole volume before updating](user-guide.md#update-and-back-up). Keep the same Compose project name, network overrides and `ferry-data:/data` mount.

- **Published release:** The [v1.0.5 bundle](releases/1.0.5.md) runs `ghcr.io/max1874/ferry:1.0.5` by default. Run `docker compose up -d` from the unpacked bundle. No source build is needed.
- **Current source (unreleased changes):** Check out the revision you intend to run. From its root, `docker compose up -d --build` builds the Server and embedded Web app from those sources instead of using a published release image. Use `git rev-parse HEAD` to check the commit and `docker compose config` to check that the `ferry` service’s `build.context` is that directory. The image name does not establish what was built.

The storage indicator reports capacity on the filesystem backing the attachment directory (`/data/blobs` with this mount), including space used by other data on that filesystem. It is not a measure of the volume’s Ferry files or a per-timeline quota.

The source build may fetch Go/Alpine base images and Go modules. It needs neither `COMPOSE_FILE` nor `FERRY_IMAGE`. The old `compose.build.yaml` override is a no-op; a stale `FERRY_IMAGE` in `.env` does not turn the checkout into a release deployment.

[AI compatibility](user-guide.md#ai-compatibility) is off by default. On an authorized joined device, check **AI compatibility** under **Settings → Integrations**, then select **Generate AI token**. Give the token only to a trusted connector implementing the [Ferry wire protocol](ai-connector-protocol.md); do not put it in `.env`. Enabling the feature needs no rebuild or restart. Compose starts neither a connector nor a model service. The browser submits to Ferry; the connector polls Ferry for work and chooses how and where to process it. Keep Ferry on the trusted private network as before.

**Existing device restrictions:** If your deployment already uses a nonempty `FERRY_AI_OPERATOR_DEVICE_IDS`, preserve it when updating. Source Compose passes it through: only the listed joined devices may operate AI. A malformed nonempty list authorizes none; an absent or blank value uses ordinary joined-device integration permissions. This policy does not enable AI.

**Phone on the LAN + host connector that needs loopback (e.g. standalone pi-ferry):** a port published only on the private LAN IP is not available on host loopback. Keep `FERRY_HOST_IP` set to the specific private LAN address and add `-f compose.yaml -f compose.ai-loopback.yaml` to the source Compose commands. Before starting, inspect `docker compose -f compose.yaml -f compose.ai-loopback.yaml config`: it should publish only the chosen private address and `127.0.0.1` on the same Ferry port. The phone uses the former; the connector uses the latter. Do not publish the model port to the LAN. Skip this override if Ferry is already published on loopback, e.g. with a private TLS proxy for browsers. A connector in a separate bridge container has its own loopback and cannot use the host mapping directly.

**Connector version:** The 16-command catalogue requires a fresh V2 connector heartbeat; a V1 connector gets only the original five commands. File turns additionally require [live media negotiation](ai-connector-protocol.md#optional-media-v1); upgrading Ferry alone does not enable them. For an optional local setup, the [standalone pi-ferry quickstart](user-guide.md#example-standalone-pi-ferry) uses a private token file and one test model on loopback. That CLI requires loopback for both Ferry and the model service, has no cloud fallback and needs no Telegram setup.

## Listen address options

| `FERRY_LISTEN_HOST` | Listener inside the container | Who can reach Ferry | Use when |
| --- | --- | --- | --- |
| unset (default) | the container's only IP | through the port published on `FERRY_HOST_IP`, plus other containers on the same Docker network | the container has one network |
| a specific private IP | that IP | as above, restricted to that network | you want to pick one of several networks |
| `0.0.0.0` or `::` | every container interface | through the published port, plus containers on every attached network | the container joins several networks, such as a proxy network |

- With the default, startup fails if the container has zero or several IP addresses; the error names `FERRY_LISTEN_HOST` as the way out.
- In the supplied bridge configuration, `0.0.0.0` widens the listener inside the container. It does not add host port mappings: the base Compose file names one host IP, which Ferry requires to be loopback, private or link-local. Other containers on the attached networks may also reach the listener.
- With `network_mode: host`, `ports:` is ignored and `0.0.0.0` means every host interface. Check host routing and firewall rules before using host networking. With bridge networking, do not rely on a host firewall alone to restrict a Docker-published port; keep each host IP mapping explicit.
- Ferry logs a warning whenever it listens on every interface.

### Behind a reverse proxy

Use an existing TLS proxy reachable only on your private network. Replace `ferry.example.com` with your private hostname, set `FERRY_TRUSTED_ORIGIN=https://ferry.example.com` in `.env` to match the browser origin exactly, and keep `FERRY_HOST_IP=127.0.0.1`. Preserve the original `Host` (Caddy’s default for HTTP backends). Ferry does not read `X-Forwarded-*`; the hop from Caddy to Ferry is plain HTTP. For uploads from the current source, any proxy body limit must allow 512 MiB plus multipart overhead.

**Caddy on the host or using host networking:** proxy to Ferry’s loopback-published port. For Ferry running directly without Docker, use `-listen 127.0.0.1:42817 -trusted-origin https://ferry.example.com` with the same Caddyfile:

```Caddyfile
ferry.example.com {
    reverse_proxy 127.0.0.1:42817
}
```

**Caddy in a bridge container:** loopback inside that container reaches Caddy itself. Keep the same origin and host publication, set `FERRY_LISTEN_HOST=0.0.0.0` inside the Ferry container via `.env`, and add this `compose.override.yaml` beside `compose.yaml`. Replace `caddy_default` with Caddy’s existing network name (`docker network ls`):

```yaml
services:
  ferry:
    networks: [default, proxy]
networks:
  default: {}
  proxy:
    external: true
    name: caddy_default
```

```Caddyfile
ferry.example.com {
    reverse_proxy ferry:42817
}
```

If you select files with `-f` or `COMPOSE_FILE`, include `compose.override.yaml` last; it is no longer loaded automatically. Check `docker compose config` with the same file selection before recreating Ferry with `docker compose up -d`.

#### Historical proxy evidence

- **Observed (2026-09-14)**: the host-proxy configuration was exercised on a Linux host with Caddy v2.11.3 on host networking and Ferry built from `382f194`: without the trusted origin the proxied page returned 421; with it, Chrome joined two sessions, exchanged text, an image and a 12 MB video, and foreign `Host` / `Origin` values were rejected.
- The bridge-container configuration has not been exercised end to end.

## Governing gates

- `go test ./...` and `go vet ./...` must remain green.
- Image build must compile the same `./cmd/ferry` entry point used outside Docker.
- Startup must fail if `FERRY_LISTEN_HOST` is unset and the container address is empty or ambiguous, or if `FERRY_HOST_IP` is not loopback/private/link-local; Ferry itself remains the final numeric/private-address judge for both listener and published host.
- Compose defaults to loopback publication; a deployment opts into a LAN address through its untracked `.env` file.
- CI must exercise both candidate architectures through the image-only manifest in `deploy/upstream-release/`, including restart and switching from a checkout build on the same volume (`scripts/image-smoke.sh`). Only CI in `max1874/ferry` packages the release templates as `compose.yaml` and `.env.example`; publication is restricted to that repository.
- `scripts/check-compose.sh` checks the resolved source, compatibility and release models. `scripts/ferry-data.sh self-test` builds the current checkout through `compose.yaml` in a disposable project; it must never test a pulled image.
- `git diff --check` and a full-file security review gate shipping.

## Decisions

- **Decided (Max, 2026-09-13, issue #1)**: an operator-run TLS reverse proxy is now supported through `FERRY_TRUSTED_ORIGIN` / `-trusted-origin`. The listener rule is unchanged: the proxy reaches the published port or the container address, so no wildcard bind is needed. For proxied browser writes, the configured origin is an additional match for `Host` and `Origin`; it does not disable normal direct LAN/loopback access. Ferry ignores `X-Forwarded-*`.
- **Decided (Max, 2026-09-14)**: the listen address is the deployer's choice. `FERRY_LISTEN_HOST` defaults to the container's single IP, as before, and may be set to a specific private IP or to `0.0.0.0` / `::`. Outside Docker, `-lan` now accepts `0.0.0.0` and `[::]`; without `-lan` Ferry still listens on loopback only. This supersedes the 2026-08-30 rejection of `0.0.0.0` below.
- **Decided (Max, 2026-09-14)**: deployment switched to the published `ghcr.io/max1874/ferry:<version>` image for `linux/amd64` and `linux/arm64`, with `compose.build.yaml` then used for source builds. `FERRY_IMAGE` still selects the version in a release bundle; the current checkout builds locally without an override. See the [release process](release-process.md).
- **Observed**: the image's build stage cross-compiles on the builder's platform (`CGO_ENABLED=0`), so the `arm64` image does not compile Go under emulation.
- **Observed**: Ferry's Go process embeds both the Web UI and API, and persists SQLite plus blobs below `-data-dir`.
- **Observed (2026-08-30; superseded 2026-09-14)**: Ferry rejected wildcard listeners even in LAN mode, so a normal bridge container could not bind `0.0.0.0`.
- **Recommended, selected under the user's execution delegation**: use a bridge network, derive the container's single IPv4 address at startup, bind Ferry to that private address, and publish only the configured host LAN address.
- **Rejected**: host networking makes OrbStack's forwarding boundary implicit and publishes without a host-IP mapping.
- **Rejected (2026-08-30; superseded 2026-09-14)**: allowing `0.0.0.0` would weaken an existing tested security boundary solely for deployment convenience. The rejection was reversed once a real deployment appeared that the single-IP listener cannot serve: a proxy container on a second Docker network (issue #1).

## History: the 2026-08-30 test-server delivery

> Admission was changed on 2026-08-30: current Ferry joins directly and optionally uses the password configured in Web settings. Pairing-code journey notes below are historical deployment evidence; `docs/password-access.md` governs the live access contract. The deployment variables do not set the product password. In the current source, `FERRY_AI_OPERATOR_DEVICE_IDS` can also restrict AI operation.

### Delivery record

- Historical status: the test server was reported as `deployed` in August 2026. This is not a current health check. Cross-device revalidation under passwordless/optional-password admission is tracked in [release readiness](release-readiness.md).
- Subject: the original container deployment; the pairing-code checklist below is retained only as historical evidence for the original container boundary.
- Requested (2026-08-30): run Ferry Server and Web on the test server in Docker on a high port rather than 8080.
- Acceptance target at the time: Web and iPhone use `http://192.168.1.20:42817`, exchange real messages, and retain data across a container restart.
- Non-goals at the time: TLS, a domain, reverse proxying, public-Internet exposure, and migration of the temporary laptop test data.
- Depth: contract, because the deployment must preserve Ferry's authenticated LAN-listener boundary.
- Budget: Dockerfile, Compose, `.dockerignore`, deployment documentation, and directly necessary tests; no API or database changes.
- **Observed**: the test server is arm64 at `192.168.1.20`, runs OrbStack Docker 29.4.0 / Compose 5.1.2, and port 42817 was unused at preflight.
- **Observed**: a predecessor project's deployment uses Compose, a named volume, `restart: unless-stopped`, and host networking.

```text
iPhone / browser
      |
      | http://192.168.1.20:42817
      v
The test server host-IP port mapping
      |
      v
Ferry container private IPv4:42817
      |
      +-- embedded Web + authenticated API
      +-- /data named volume (SQLite + blobs)
```

Plain brief: this adds a repeatable container package for the existing combined Ferry Server and Web UI. The container keeps Ferry's specific-private-address listener rule while exposing one configurable high port on the test server. If the address wiring or volume is wrong, devices cannot connect or data disappears after restart.

### Pairing-era ship checklist

1. **REQUESTED** — `docker compose config` resolves host port 42817 and a persistent `/data` volume.
2. **DESIGN_NECESSARY** — the running process binds a specific container-private IP, while Docker publishes only `192.168.1.20:42817`; wildcard binding remains rejected by existing tests.
3. **REPO_REQUIRED** — `go test ./...`, `go vet ./...`, image build, and `git diff --check` pass.
4. **REQUESTED journey** — a real browser claims the bootstrap code at `http://192.168.1.20:42817`, generates a second code, and the real iPhone claims it.
5. **REQUESTED journey** — browser-to-iPhone and iPhone-to-browser messages appear with exact bodies on both surfaces.
6. **REPO_REQUIRED** — after `docker compose restart`, paired identities, messages, and stored files remain available and no new bootstrap code is issued.
7. **DESIGN_NECESSARY kill probe** — publishing a different/unconfigured port does not make the accepted URL succeed; stopping the container makes the journey unavailable.
8. **REPO_REQUIRED** — adversarial self-review and fresh zero-context contract review have no unresolved P0/P1/P2 findings.

### Pairing-era journey expectations

- Browser entry: opening `/` renders Ferry's pairing screen, not an API error or another service.
- Bootstrap: the first successful claim returns a Web device identity; replaying that code is rejected.
- Second device: Web creates a new single-use code; iPhone pairing shows the timeline rather than an indefinite connecting state.
- Exchange: browser sends `from web via test-server 42817`; iPhone renders that exact text. iPhone sends `from iphone via test-server 42817`; Web renders that exact text.
- Restart: the same URL recovers, both tokens remain valid, and both exact messages remain present.

### Build and review records

- `docker compose config` defaults to `127.0.0.1:42817` and a named `ferry-data:/data` volume; the test server's untracked `.env` explicitly publishes `192.168.1.20:42817`.
- Local and test-server multi-stage builds passed. The running test-server container reports user `ferry`, status `running`, container IP `192.168.148.2`, and host mapping `192.168.1.20:42817->42817/tcp`.
- The rebuilt container returned HTTP 200 and the real Web session retained paired identity plus messages from the named volume. Server logs state the precise private listener and trusted-HTTP warning.
- Web/iPhone exchange before the four-digit-only UI change produced exact messages `from web via test-server 42817` and `hiho`; the updated iPhone build is installed, with the new four-digit claim awaiting manual user confirmation.
- Pairing contract attacks and the 13-item author review are recorded in `docs/four-digit-pairing.md`; fresh zero-context review remains the final pre-push gate.
- An independent review found that Docker publication could name a public host even while the process bound a private bridge IP. The runtime now validates `-published-host`; a hostile public-IP container probe exits before listening, while a valid loopback smoke container runs as `ferry` and returns HTTP 200.
- After strict no-whitespace PIN normalization landed, the test server rebuilt image `sha256:209283f…`, recreated the container with the same named volume, and returned HTTP 200 at the configured LAN URL.
