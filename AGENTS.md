# Ferry — Repository Rules

> English | [简体中文](AGENTS.zh-Hans.md)

This file is Ferry's repository-level collaboration contract and the single authority on project rules. `CLAUDE.md` must always be a symlink to this file; never maintain a second copy of its content. `AGENTS.zh-Hans.md` is a translation: when the two disagree, this English file wins, and both change in the same commit.

## Current stage

- Ferry is a self-hosted LAN clipboard and file-sharing project being prepared for the public, made of a Go Server, an embedded Web app, an iOS 26 App and an Android 8+ App. Product boundaries are defined by `docs/product-core.md`.
- All four components have an MVP. Android has real-device install and launch evidence. The full LAN journey across Web, iOS and Android has never been accepted end to end on real hardware; **Decided (2026-09-11)**: that is not a precondition for making the repository public. Do not present unit tests or simulator runs as acceptance evidence for that journey.
- Ferry does not currently do TLS, public-Internet deployment, automatic clipboard or background transfer; adding any of these requires an explicit user decision first. **Decided (2026-12-30)**: a share from another app is the one background transfer; it is uploaded after the share screen closes, on iPhone and Android alike (`docs/product-core.md`).
- **Decided (2026-09-13, issue #1)**: deployers may put Ferry behind their own TLS reverse proxy (such as Caddy) inside a private network; the Server admits that one origin only through an explicit `-trusted-origin`. Ferry itself still does no TLS and never reads `X-Forwarded-*`; public-Internet exposure remains unsupported.
- **Decided (2026-09-14)**: the listen address is the deployer's choice, offered as options rather than enforced. With `-lan`, Ferry accepts `0.0.0.0` / `[::]`; Docker exposes this as `FERRY_LISTEN_HOST`, whose default stays the container's single IP. Without `-lan`, Ferry still listens on loopback only, and hostnames and public addresses remain rejected.
- **Decided (2026-09-11)**: iOS is distributed through TestFlight. The App Store Connect record exists under the store name `FerryDrop` (`Ferry` is taken by other developer accounts in en-US and other locales), Bundle ID `com.max1874.ferrydrop`, with `1.0.0 (1)` in internal testing.
- **Decided (2026-10-08)**: the iOS home-screen name (`CFBundleDisplayName`) is `FerryDrop`, the same word as the store name and the Bundle ID. It was `Ferry` until then, so the icon and the store listing disagreed. The in-app titles and the Android app label say `FerryDrop` too. **Observed (2026-10-08)**: the project, Server, Web app and repository are still named Ferry.
- **Decided (2026-09-15)**, replacing the 2026-09-11 "not released on the App Store": iOS will be offered on the App Store in every storefront except China mainland. China mainland requires an ICP filing number; Ferry has none and is left out rather than filed. Nothing has been submitted. Submissions follow the every-merge release rule (Decided 2026-12-19, under "How to work"); App Review needs a way to use the app against a Ferry Server while Ferry does not support public-Internet exposure. **Decided (2026-09-15)**: the first submission gives App Review a demo video and review notes explaining how to run a Ferry Server, with no public demo server and no in-app demo mode. **Decided (2026-10-19)**, replacing that plan before anything was submitted: the first submission already uses the review-only demo server, a Ferry Server behind Caddy TLS at `https://ferry.doudou.website` with a shared password, given to App Review in the Sign-In Information and review notes. **Decided (2026-12-01)**, replacing "it is deleted after review": the demo server stays for every later review and is upgraded to the current Ferry Server before each submission. This is the one exception to "public-Internet exposure remains unsupported": it holds no user data and does not change what Ferry supports. **Decided (2026-12-17)**, replacing the 2026-12-01 decision: submissions no longer depend on the demo server; from FerryDrop 1.0.4 the review notes ask App Review to run a Ferry Server from the published Compose bundle, with no Sign-In Information. Its host, traffic limits and runbook are in the private knowledge base. The Team ID, ExportOptions and pipeline needed for distribution live in a private account-side knowledge base, never in this repository.
- LAN TLS and cross-device clipboard synchronisation were implemented once on 2026-09-08 and withdrawn in full on 2026-09-09. Before proposing either again, read `docs/clipboard-sync.md`, which records why they were withdrawn and the measurements already taken; do not rerun the same measurements to reach the same conclusion. Ferry writes the clipboard only when the user taps a copy control, and reads it only inside the user's own Paste command in the message field (`docs/native-image-paste.md`).

## Product core before features

- Once the product direction is clear, create `docs/product-core.md` first: target users, core problem, core actions, explicit non-goals and the criteria for judging feature proposals.
- Read `docs/product-core.md` before evaluating or implementing a feature. A feature must serve the core problem; "every common app has it" is not a reason.
- Ferry belongs to its contributors: a contributor may record a product decision as `Decided (date)` in their own pull request, and merging it accepts the decision. Record the basis of each statement: `Observed` (fact), `Decided` (a decision with its date; Git records who made it), `Recommended` (suggestion); never dress an inference up as a decision.
- When requirements change, update the product core and acceptance criteria together so code, copy and store positioning do not drift apart.

## How to work

- Before starting, read the complete current files, `git status` and the relevant history; do not judge the current state from a diff or old documents alone.
- The repository may have concurrent sessions. Change only the files this task involves; never overwrite or commit someone else's work in progress.
- **Decided (2026-12-17)**: Ferry has more than one maintainer, so every change reaches `main` through a pull request from a branch cut from a freshly fetched `origin/main`; never push to `main` directly.
- **Decided (2026-12-19)**, replacing "do not deploy or publish on your own" and the per-release authorisation: every merge to `main` is released on every platform (Server image and Compose bundle, Android APK, iOS App Store submission) following `docs/release-process.md`, and the maintainer's own deployment is then upgraded to that release. The merge is the authorisation; no separate approval is asked.
- **Recommended (Claude, 2026-12-19)**: a merge that only records a release (the release record, the README version pointers, supported-version wording) does not start another release; the next product change carries it.
- **Decided (2026-09-13)**: the repository is public and international, so commit messages, PR titles and PR bodies are always written in English.
- **Decided (2026-09-13)**: every document is provided in English and Simplified Chinese. English lives at the original path and Chinese at the sibling `*.zh-Hans.md`, each linking to the other under its title. A change to either language updates the other in the same commit.
- **Decided (2026-12-30)**: product behaviour is the same on every platform. A change asked for on one client is made on all clients that have the feature, in the same pull request, without waiting to be asked. If a platform limit or risk stands in the way, raise it as a decision before building something different there. Native look and controls may still differ (`docs/design-system.md`).
- For a complex feature, freeze a finite, verifiable ship checklist first; when a new problem appears during implementation, decide whether it belongs to the original goal before acting, and never let an investigation replace the goal.
- Fix bugs by finding the root cause and then changing the mechanism; never hide an unknown state behind retries, delays, swallowed errors or UI cover-ups.

## UI design and themes

- Read [the canonical design system](docs/design-system.md) before changing UI. It owns the palette roles, hierarchy, component conventions and intentional platform differences; Settings retains the local-preference behavior contract.
- Reuse the production theme tokens and shared components. Do not copy app-surface hexadecimal values into consumers or duplicate a style block to repair it with later overrides. Keep native controls, accessibility semantics, touch targets, text scaling and editor identity.
- Keep neutral surfaces and quiet decorative borders in both appearances. Selected menus/navigation use full-surface emphasis without a colored leading rail. A composer has one outer boundary; its nested editor stays unframed while keyboard focus remains visible.
- When a palette or shared primitive changes, update the reference and its Simplified Chinese sibling in the same commit. Refresh generated color tables with `node scripts/check-theme-palette.cjs --write`, review them, and run `node scripts/check-theme-palette.cjs` plus the relevant theme/component gates. Keep token-definition comments and contribution links pointing to that reference.
- Review the affected states in both Light and Dark, including focus, selection, disabled/error and responsive layouts. Measure actual composites; source-level contrast or simulator screenshots do not establish full accessibility or physical-device acceptance.

- Store and transport timestamps in UTC. Display follows the device OS time zone unless a local override is enabled; preserve instants, expiry arithmetic, exports and drafts. Follow the [time display contract](docs/time-display.md) for scope, IANA identifiers, local updates and fallback behavior.

## iOS engineering principles

- Prefer Apple native frameworks and SwiftUI by default; the minimum version is decided as iOS 26, and any change to the dependency policy must be recorded explicitly.
- State has a single owner and derived values are computed from source state; avoid several hand-synchronised copies of counts, arrays or caches.
- Asynchronous requests, media playback and navigation tasks must handle stale callbacks, cancellation, failure, retry and release. Use a generation/token gate when needed so old tasks have no right to rewrite new state.
- Resource lifetimes follow interface lifetimes: after leaving, being covered or switching objects, cancel requests and release observers, players and cache usage.
- Error states must be observable; a failure must never be shown forever as loading, a static poster or "looks fine".
- Dates, time zones, permissions, cloud resources and background/foreground transitions are designed against their real boundaries, not defaults that only hold on the development machine.
- Before user data leaves the device or goes to a backend or third-party AI, there must be a clear statement of purpose and authorisation that meets product requirements; minimise collection, persistence and log exposure.
- Never write keys, signing material, personal paths or App Store Connect credentials into source code or this file. Use untracked local configuration or secure storage, and provide examples without secrets.

## Xcode project

- If the project uses Xcode file-system synchronized groups (for example `objectVersion = 77`), new source files join the target through their directory; never hand-edit `project.pbxproj` just to add a file.
- Edit the project file only when build settings, targets, capabilities or resource ownership genuinely need to change; review the diff afterwards to avoid unrelated UUID or ordering noise.
- `xcodebuild clean` is forbidden. Use incremental builds with a separate `-derivedDataPath` outside the repository for each task.
- Do not install new tools or dependencies unless the project needs them and the user has agreed; a new dependency must explain why system frameworks or existing code cannot do the job.

## Simulators and machine load (hard constraints)

- Before booting a Simulator, installing on Max's iPhone, taking screenshots or measuring performance, read `~/Projects/Repo/apple-developer/knowledge/devices.md`. The machine-wide limits are kept only there: how many Simulators may be booted (other sessions' devices count), reusing an existing device instead of creating one, one `xcodebuild` at a time. Do not copy them into this file. On 2026-10-19 an outdated copy here sent a screenshot session to create fresh devices, and their first boots pushed the load average to 53.
- No parallel builds or parallel UI tests. Never delete the user's existing devices or data.
- Do not trigger `mediaanalysisd`: do not bulk-import media into the photo library, and do not import large images or video. When media acceptance is genuinely needed, reuse a one-off seed kept to the smallest count and size that proves the behaviour.
- Keep screenshots only for key acceptance points, all written to a temporary directory outside the repository or to a git-ignored artifacts directory inside it whose name ends in `.noindex`.
- Do not start heavy long-running processes unrelated to the task.

## Apple account

- For the Apple account, App Store releases and names, Developer ID signing or notarization, read `~/Projects/Repo/apple-developer/knowledge/README.md` first; for name lookups or reservations also read that repository's `.agents/skills/ios-app-name/SKILL.md`. Ferry's own build and release steps still follow this repository's rules.

## Verification standard

- "Verified" must come with reproducible evidence: command output, test results, screenshots or a real-device install receipt; "it should work" does not count.
- Verify the user behaviour itself, not a proxy signal. For example, prove playback by time advancing, not by two screenshots differing; for asynchronous completion assert the final state, not merely that a button disappeared.
- Prefer unit/integration tests for logic, state transitions, races and regressions; use the fewest simulator or real-device checks for visual layout and interaction. Do not disable tests in Ferry by default just because an earlier project removed them.
- A skipped test is never a success; failure, cancellation, empty values, stale callbacks, repeated actions and teardown are baseline cases for asynchronous features.
- Before delivery, run at least the build/tests proportionate to the risk and `git diff --check`, and do one adversarial self-review round for non-trivial changes.

## Documentation discipline

- `AGENTS.md` holds long-term constraints; `docs/product-core.md` holds product boundaries; complex design documents hold the problem, evidence, candidates, decision, counterexamples and acceptance.
- Documents record only trade-offs, external contracts and pitfalls that cannot be read from the code. Do not copy file lists, view responsibilities or API lists; they go stale, and the current code is the authority.
- Historical design documents may describe targets, tests or architecture that have since been deleted. Cross-check them against the current project and source before acting on them.

## Releases and external actions

- Data migration and external messages require explicit user authorisation. Releases follow the every-merge rule under "How to work"; a successful build is still not a release until every release surface passes its checks.
- Once release identity, language coverage, privacy answers and release policy are settled, write them into a dedicated release document, never account secrets into the repository.
- Keep reversible pre-checks separate from irreversible submissions. Before submission, check the locales actually supported, version state, build number, privacy declarations and store assets; do not copy and keep locales that have no real translation.
- When there is a companion backend, gather the release order, failure semantics and acceptance of client and compatible backend into one script; the script fails closed, and completion is claimed only when every release surface has been verified for real.
