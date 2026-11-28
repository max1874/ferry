# Contributing to Ferry

> English | [简体中文](CONTRIBUTING.zh-Hans.md)

Build from [Xalalau/ferry `main`](https://github.com/Xalalau/ferry/tree/main) to test this fork. The published Server, embedded Web app and signed Android APK are [upstream releases](https://github.com/max1874/ferry/releases); iOS is distributed separately. For this fork, see the [README](README.md) for platform status and verification limits. Use the [v1.0.5 release notes](docs/releases/1.0.5.md) when describing what shipped in that version. Treat contributions as publicly visible. For vulnerabilities, follow the [security policy](SECURITY.md) for the affected repository.

## Before changing code

1. Read `AGENTS.md` and `docs/product-core.md`.
2. Keep the change tied to Ferry's core LAN clipboard/file journey.
3. Do not add TLS, Internet exposure, automatic clipboard capture, background transfer, accounts or store-release behavior without an explicit product decision.
4. Never commit device tokens, passwords, signing files, local Server data or build artifacts.

## Development expectations

- Prefer platform-native code and existing repository mechanisms.
- **Web message rendering:** change the shared `messageFrame` in `internal/webui/assets/app.js` for bubble layout and `fileBatchLayout` in `file-batches.js` for groups. Search, Favorites and the timeline’s category filter use `message-results.js` to navigate from a match to the original. Search and Favorites group only matching members. The category filter queries the server across the selected timeline and shows a flat, newest-first list without group or bulk actions. Test with a matching file outside the first 50 chat messages and a nonmatching sibling in its batch; neither paging nor **Go to message** should send the draft or advance the live-feed cursor.
- Keep Server/OpenAPI/Web/iOS/Android contracts aligned when a wire behavior changes. To change the current attachment limit, edit `FileSizeBytes.maximum` in `api/openapi.yaml`, then run `python3 scripts/sync-file-limit.py` and commit the generated bindings. The legacy v1.0.5 read limit is fixed independently.
- Add a regression test for every confirmed defect.
- Report failures visibly; do not hide them behind retries or loading states.
- Preserve `CLAUDE.md` as a symlink to `AGENTS.md`.
- Keep documentation in English and Simplified Chinese: English at the original path, Chinese at the sibling `*.zh-Hans.md`, both updated in the same commit.

Run the gates relevant to your change; see the [CI workflow](.github/workflows/ci.yml). At minimum run `scripts/check-repo.sh`, `git diff --check`, and the tests/build for every touched component. Physical-device claims require physical-device evidence and must remain explicitly unverified when that evidence is unavailable.

- **Independent text connector:** Set `FERRY_BIN` to the local Ferry executable and run `node --test scripts/local-ai/protocol-client.test.mjs` (Node 22+, Python 3). It runs the Python quickstart from the docs, verifies the two translations use identical code and exercises a text-only activation without Pi or a model.
- **AI connector round trip (pi-ferry example):** For the [Ferry connector protocol](docs/ai-connector-protocol.md), this fixture exercises one implementation. Export `FERRY_BIN` (just-built server) and `FERRY_AGENT_CLI` (pi-ferry’s `ferry/connect.mjs`) as absolute paths, then run `node --test scripts/local-ai/real-connector.test.mjs`. It uses a disposable Pi session and a loopback model stub, not a personal session or real provider. Set `FERRY_BROWSER_DRIVER` to an installed Playwright-compatible module to include two browser profiles; `FERRY_CHROMIUM` optionally selects the browser executable.
- **Web regressions:** Set `FERRY_BIN` to the built server and use the Chromium driver as above. `scripts/web-local-ai.test.cjs` covers the Agent UI; `scripts/web-storage.test.cjs` covers the storage indicator. Run the relevant fixture with `node --test`. For history and category filtering, use `scripts/web-paging.test.cjs` and `scripts/web-timeline-filter.test.cjs`. Run `python3 scripts/local-ai/upgrade-rehearsal.py /path/to/pre-ai-ferry "$FERRY_BIN"` with a pre-AI binary supporting named timelines and integration tokens to rehearse migration and rollback on disposable data.

## Changes and reviews

Write commit messages and pull requests in English. Use a focused commit message that explains the observable change. In a pull request, include:

- what user problem it addresses;
- which components and contracts changed;
- exact verification commands and results;
- screenshots only when visual behavior materially changed;
- remaining external or device-only validation.

By contributing, you agree that your contribution is licensed under the MIT License.
