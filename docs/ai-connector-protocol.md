# Ferry AI connector protocol

> English | [简体中文](ai-connector-protocol.zh-Hans.md)

AI compatibility setup reserves a managed Agent timeline and issues a dedicated connector credential. This step of the source port introduces setup only: the reserved timeline stays hidden, its content routes are unavailable, and connector jobs are introduced by the following Agent conversation change. Enabling setup creates neither a token nor work.

## Operator setup

AI compatibility is off by default. On a joined device, open **Settings → Integrations**, check **AI compatibility**, then choose **Generate AI token**. Any joined device using its own device token can configure the shared binding. No enrollment, startup option or restart is needed.

The token's scope is `ai_bridge`. It is bound to the managed timeline's immutable ID, never its display name. An ordinary timeline named Agent is not adopted; Ferry allocates a different name if needed. At most one connector token exists for a managed ID. Disabling keeps the identity and history. Re-enabling uses that same identity.

Every joined device lists all API and AI tokens, including their issuer's current shared name (or connection name) and last use when recorded. No list returns a secret. **Any joined device can revoke any token**, including an AI token while compatibility is disabled. **Only the issuing device can regenerate it**; regeneration of an AI token additionally requires the same binding to be enabled. The replacement secret is shown once, the old secret stops authenticating new requests, and last use resets. Revoking the issuing device also revokes its tokens. A lost acknowledgement is not a reason to issue a second token.

The `X-Ferry-Local-AI: 1` join/session header advertises the settings endpoint. It does not mean compatibility is enabled, a connector is online, or inference is local. Keep the returned binding revision for updates; a stale update must refresh settings instead of silently changing another device's decision. See the [OpenAPI contract](../api/openapi.yaml) for the exact request and response shapes.

## Credential boundaries

Give only the dedicated AI token to a trusted connector. Ordinary `read` and `read_write` tokens are for shared content; the AI token cannot read history, administer Ferry, submit user interactions or become the issuer's device session. This setup stage exposes no connector job route.

The browser communicates with Ferry. A connector chooses how and where it processes explicitly submitted input. Ferry's wire identifier `local-ai` makes no promise about the model's origin, tools or fallback policy. The operator must authorize that processing before sending input. Link previews remain an independent server-wide switch, off by default; enabling AI compatibility does not enable them.

Keep the secret out of URLs, command arguments, logs and the checkout. For a service, use a secret store or a one-line `0600` token file in an owner-only directory. Do not place it in `.env`. Prefer a connector on the Ferry host using loopback. Other deployments remain within the operator's trusted private network; a private TLS reverse proxy uses Ferry's existing `-trusted-origin` setting.

## Host loopback with a LAN deployment

A host connector cannot reach a Ferry port published only on one LAN IP through `127.0.0.1`. For a source build that also serves phones, keep `FERRY_HOST_IP` set to the chosen private address and add the optional overlay:

```sh
docker compose -f compose.yaml -f compose.build.yaml -f compose.ai-loopback.yaml config
docker compose -f compose.yaml -f compose.build.yaml -f compose.ai-loopback.yaml up -d
```

The checkout check `sh scripts/check-compose-ai.sh` renders and checks these mappings without starting a service. Inspect the rendered configuration before starting: it must publish the same Ferry port only on the chosen private address and `127.0.0.1`. The overlay changes network mapping only; it enables no AI setting and starts neither a connector nor a model. Skip it when Ferry is already published on loopback. A connector in a separate bridge container has its own loopback and cannot use this host mapping directly. Do not publish a model port to the LAN.
