# OpenCode Android: agent rules

<!-- tallow -->

OpenCode for Android (Kotlin, Jetpack Compose, Material 3 Expressive), github.com/anomalyco/opencode-android. Feature branch → squash-merged PR into `dev` (default). CI (`.github/workflows/ci.yml`) runs the same checks as `scripts/check.sh` in parallel jobs on every PR and push to `dev`; with explicit user approval, pushing `dev` publishes signed `sideload` build as release `vX.Y.Z` (Settings › Update installs it). Release flow, versionCode contract, signing-key stability, local sideload (`scripts/sideload-local.sh`, never published): `MEMORY.md`. Only release: sideload; no Google Play pipeline.

## iOS app is a reference

- Port of iOS app; most code mirrors it. Android may differ where it makes a better Android app (e.g. translations). iOS repo `/Users/vogel/dev/opencode-ios` (read-only; never modify). Porting/comparing: read Swift, not docs (docs drift, code doesn't).
- Ported code keeps iOS type/function names where still meaningful, so both codebases diff side by side. Copy: one voice, same UI vocabulary, “Couldn’t …” error copy with typographic apostrophe, Title Case rules.
- Track every iOS file in `docs/parity/<area>.md` ([docs/parity/README.md](docs/parity/README.md)); update row in same commit; state deliberate Android differences there.
- Visuals follow OpenCode desktop design system (`packages/ui` in opencode repo), not iOS: Inter (UI text), OpenMono (code, tool output; bundled, OFL, licence texts shipped from `core/src/main/assets/licenses/`; refresh `scripts/update-openmono.py`), desktop type scale in sp, flat surfaces + hairline borders (not tonal elevation/glass), small radii (`OpenCodeRadius`, `OpenCodeShape.control`), desktop palette as default theme (`BrandPalette`). `core/ui` tokens and `OpenCodeSurfaces` (`OpenCodeAlertDialog`, floating fill + `openCodeHairline`), not raw Material colours/capsules. Behaviour stays Android: Material components' structure, system/predictive back, sheets, IME, TalkBack semantics, ≥48 dp targets, font scaling. SF Symbols → Material Symbols via `OpenCodeIcons`. No glass/blur imitation, no web views as app shell, no React Native/Flutter/KMP UI.
- Android-native motions on purpose (don't port iOS's; behaviour, flows, gestures, copy still follow iOS): transcript list — bottom-anchored `LazyColumn`, standard Compose animations, not iOS `TranscriptListViewController` follower/row growth/send flights; full-screen media viewer — animated frame + rounded clip in `MediaPresentation.kt`, not iOS viewer flight (composer hand-off still follows iOS); composer autocomplete — `LazyColumn` in `AutocompleteViews.kt`, panel opens/closes on panel roles, filtering/highlight next frame, not iOS simulation/chip flight; Catch Up card stack — swipe, settle, fling, Undo, preview: drag writes card offset, Compose `animate`/`Animatable` jobs on motion roles in `CatchUpStackController.kt` move it, swiped card flies off as itself, entering/leaving is one stage fade on `MotionRole.Swap` in `SessionDrawerController.kt`, not iOS card flights/mode morphs/snapshots; session page stack of subagent/browser pages — one animated shared-axis move in `SessionPageStack.kt` + system predictive back, not iOS full-width back pan, covered pages stay composed keeping state; composer + menu — Material `DropdownMenu` from + in `SessionView.kt` (`SessionAttachmentDropdown`), Material motion, non-focusable popup keeping keyboard up, not iOS glass surface/hold-to-open/slide-to-choose/`TouchRecovery`, rows, order, haptics, keyboard hand-back still follow iOS.

## Modules (fixed; never edit `settings.gradle.kts`)

| Module | Ports (iOS) | Depends on |
| --- | --- | --- |
| `:app` | `OpenCode/App/` (Application, MainActivity, `AppFeature`, `AppView`, connection screen, manual server form) | everything |
| `:core` | `OpenCode/Core/` (store, dependencies, shared keys, `AppLog`, haptics, design system, motion) | — |
| `:server` | `OpenCode/Server/` + `Core/ServerID*.swift` + server-typed shared keys | `:core` |
| `:feature:media` | `OpenCode/Media/`, `OpenCode/Browser/` (in-app browser), `Core/DecodedImageCache.swift` | core, server |
| `:feature:voice` | `OpenCode/Voice/`, `Core/AudioSessionOwner.swift`, voice haptic cues | core, server |
| `:feature:system` | `OpenCode/System/`, `OpenCodeShare/`, `OpenCodeWidgets/` (Glance), `OpenCodeNotifications/` (FCM bridge behind an interface) | core, server |
| `:feature:transcript` | `OpenCode/Transcript/` | media |
| `:feature:composer` | `OpenCode/Composer/` | media, voice |
| `:feature:settings` | `OpenCode/Settings/` (incl. Onboarding, What’s New) | voice, system, devtools |
| `:feature:session` | `OpenCode/Session/` | transcript, composer, voice, media, system |
| `:feature:drawer` | `OpenCode/Drawer/` (`HomeFeature`, drawer, Catch Up) | session, settings, system |
| `:devtools` | Android-native developer tools (not a port of iOS `Tuning/`/`Diagnostics/`) | core, server |

iOS is one module: files reference each other freely. Here graph acyclic: type needed from module above moves down to lowest module needing it (usually `:core` or `:server`), noted in both parity files. Never upward edge. Each module's public entry point (`<Feature>`, `<Feature>.State/Action`, `<Feature>View`) already wired by its parent; keep these names.

## Architecture (mirrors iOS `docs/architecture.md` rules)

- **Store (`ai.opencode.core.store`)**: TCA as on iOS: `Reducer<S, A>.reduce(state, action) → Reduced(state, effect)`; `Effect.none/run/send/merge/concatenate`, `.cancellable(id, cancelInFlight)`, `Effect.cancel(id)`, `.debounce`; `scope`, `combine`, `ifLet` (presentation, `PresentationAction`, cancels child effects on dismissal), `forEach`, `onChange`; `Store`, `store.scope`, `collectState()`/`observe {}` in Compose; exhaustive `TestStore`. State immutable `data class`; actions `sealed interface`. No recursive `reduce`; private helpers return `Reduced`. Durable state, navigation, cancellable I/O in reducers.
- **Plain objects** (not reducers) own per-frame motion, audio meters, scroll physics, byte batching (`EventBatcher`), sending reducers coarse semantic events or bounded batches.
- **Dependencies (`ai.opencode.core.dependencies`)**: each service is a client with `companion object Key : DependencyKey<T>` (`liveValue`, inert `testValue`), read via `dependency(Key)` / `by Dependency(Key)`, overridden via `withDependencies {}` or `TestStore(..) { this[Key] = .. }`. No business singletons; process-wide instances stay private behind their key. Hot loops resolve once. Time/IDs: `Clock`, `DateClient`, `UuidClient`; Android `Context`: `AppContext` (live values only).
- **Shared keys (`ai.opencode.core.sharing`)**: `shared(SharedKeys.x)` → `Shared<T>` (`.value`, `.flow`, `.set`, `.update`); same names/defaults as iOS `SharedKeys.swift`. Mutate only from reducers, only when value changes. Secrets: `SharedKey.keychain`.
- **Server**: every request via `OpenCodeClient` + `NetworkRetry` (one retry layer). REST snapshots authoritative; SSE invalidates and projects. See `server/` KDoc and `docs/parity/server.md`.
- **No side effects in composables**: clipboard, URL opening, file I/O, network via actions and dependencies. Composables get immutable values + action lambda (or scoped store); list rows never hold stores.

## Logging, haptics, UI rules

- Log only through `AppLog` (`send`, `network`, `stream`, `voice`, `app`, `perf`): IDs, counts, lengths, statuses, timings. Never tokens, credentials, server addresses, pairing codes, message text, file contents; never `android.util.Log`.
- Haptics: one vocabulary (`Haptic.tap, selection, confirm, cancel, threshold, snap, attention, success, warning, error`), via `HapticsClient` (reducers) or `HapticEffect` (composables); same rules as iOS (answer the press; navigation and closing stay quiet).
- Design system (`ai.opencode.core.ui`, `ai.opencode.core.motion`; details in `docs/parity/core-ui.md`): wrap roots in `OpenCodeAppTheme {}`; iOS semantic colours via `OpenCodeTheme.colors.*` (`border` follows high contrast), M3 roles via `MaterialTheme.colorScheme`; text styles under iOS names via `OpenCodeTextStyles.*` (desktop sizes) or `MaterialTheme.typography`; `OpenCodeShape`/`OpenCodeRadius`/`OpenCodeSpacing`; floating panels, dialogs, popovers via `OpenCodeSurfaces`; iOS springs via `Motion.*.spec()` (respects reduce motion).
- Icons: `OpenCodeIcon(SFSymbol.X, contentDescription)` or `OpenCodeIcon("sf.name", …)`. Adding one: line in `scripts/material-symbols.txt`, run `python3 scripts/fetch-material-symbols.py`, add `SFSymbol` entry and core-ui.md row (coordinator commits shared files).
- Buttons: `OpenCodePrimaryButton` (Next/Send), `OpenCodeSecondaryButton` (Back/Skip); red only for destructive roles. Raw Material `Button` takes `shape = OpenCodeShape.control` (Material defaults to capsule); dialogs: `OpenCodeAlertDialog`. Touch targets ≥48 dp (`Modifier.openCodeTapTarget`, after `clickable`); `OpenCodeIconButton` for icon controls.
- Unfinished features behind Experimental, off by default, as on iOS.
- UI text lives in string resources, not Kotlin literals, for translation ([docs/translating.md](docs/translating.md)): module `src/main/res/values/strings.xml`, names module-prefixed (`composer_`, `session_`, …) since resource names are global; shared words (Cancel, Done, …) `common_*` in `core/src/main/res/values/strings_common.xml`, read elsewhere as `CoreR.string.common_cancel` (`import ai.opencode.core.R as CoreR`). Composables: `stringResource`; reducers, models, enums, errors: `localized(R.string.x)` / `localizedPlural` (`ai.opencode.core.strings`), called in a function or `get()`, never in `const val`, top-level `val`, enum constructor arg. One resource per sentence, positional placeholders (`%1$s`), never joined pieces; counts `<plurals>`. Never compare, store, send translated text. Logs, model prompts, wire values, developer-only screens stay literals. Tests assert English text: unit tests `localized` returns it from XML files. After adding/changing English UI text: `python3 scripts/translate.py all --model opencode-go/deepseek-v4.1-flash --review-model opencode-go/deepseek-v4.1-flash` for new strings (`--redo <name>` if meaning changed), then `python3 scripts/translations.py all`.

## Motion

Most of app shouldn't move. Before adding animation, ask how often someone sees it; one-frame change not a bug itself.

- **Frequency decides**: hundreds/day (scrolling, selecting a row, switching sessions): no motion; tens/day: barely noticeable or none; occasional (dialog, sheet, card docking above composer): standard roles; rare/first-time (pairing, onboarding): place to spend craft. **Direct input never animates**: typing, pasting, dragging, search filtering apply next frame.
- **Nothing animates at load**: content present on screen open, or from cache, starts at rest; row scrolled back into view doesn't replay an entrance.
- **Animate layout that something else moves**: card, pill, notice or section arriving/leaving slides neighbours instead of jumping; leaving one keeps drawing last content until gone. **Switching views is instant**: sessions, tabs, content behind segmented control swap next frame; only indicator moves; pushed pages, sheets, menus, dialogs keep Material's and platform's own motion.
- **Lists animate only what the person just did**: archive, delete, pin slide neighbours; loading, re-sorting, search results don't animate rows. **Press scale is for buttons** (`motionPress`); rows, tabs, bubbles answer with their highlight.
- **Fix a jump with layout before motion**: busy button keeps its width, image reserves its box, placeholder has size of what replaces it.
- **Reduce Motion keeps a short fade** (`Motion.reducedFadeSpec()`): drop travel and scale, don't cut. **Use the vocabulary**: specs from `MotionRole`/`Motion`, never raw `tween`/`spring` numbers; interrupted animation continues from where it is; exit shorter than entrance. PR adding motion says how often the moment happens.

## Large screens

Phones come first, but every screen also has to look right on tablet in landscape.

- **Keep content to a readable width**: on wide pane cap at `TranscriptMetrics.readableColumnWidth` (720 dp) and centre, lining up with transcript and composer; put `widthIn(max = …)` before `fillMaxWidth()` (after it cap does nothing). Rows, fields, buttons, images don't stretch edge to edge.
- **Lay out from space you're given** (`BoxWithConstraints`, like `HomeView`'s `usesSidebar`), not from device: split-screen tablet has phone-sized window.
- **Sheet opened from session: `OpenCodeBottomSheet`**, centred on session pane at composer width; raw `ModalBottomSheet` centres on window, across sidebar.
- **Look at it once**: PR adding screen, sheet or dialog, or changing one's layout, also shows it on tablet in landscape (1280 × 800 dp); that one size is whole check (other tablets, portrait, foldables not checked per PR). Phone emulator: `adb shell wm size 1600x2560`, `wm density 320`, `wm user-rotation lock 1`, then `wm size reset`, `wm density reset`, `wm user-rotation lock 0`.

## Comments

Default: no comment. Never explain a fix, past bug or what code used to do ("was X", "otherwise this would…", "iOS does Y, so here…"): that belongs in commit message and PR description. Comment only what the current code can't say itself, one short line (e.g. non-obvious platform constraint); don't restate code, match surrounding comment density (existing comments not a template), or point to iOS counterpart (`docs/parity` tracks mapping).

## Dependencies

All coordinates in `gradle/libs.versions.toml`; modules reference catalog entries only. Core: kotlinx.coroutines, kotlinx.serialization, OkHttp (+ okhttp-sse), DataStore, Coil 3, Compose/M3 (+ adaptive), Navigation3. Pre-declared per area: Glance + WorkManager (system), CameraX (composer), Media3 + androidx.browser/webkit (media), Stream WebRTC (voice; iOS Google libwebrtc), jlatexmath (transcript; iOS's Markdown and highlighter are self-written: port them first, library only where iOS did, e.g. SwiftMath → jlatexmath), Firebase Messaging (push; interface until credentials exist). New library only with a one-line justification here:
- `com.google.zxing:core` (settings): decodes pairing QR from CameraX frames, as iOS's AVFoundation QR metadata output; pure Java, no Play services (ML Kit would need them).
- `androidx.media3:media3-exoplayer` (voice): plays agent audio on a call (iOS `CallAudioPlayer` uses AVAudioPlayerNode on the call's engine); ExoPlayer streams/decodes what MediaPlayer can't, on the call's voice-communication attributes.
- `androidx.profileinstaller:profileinstaller` (app): installs packaged app and library Baseline Profiles for ART compilation, including sideloaded builds.
- `androidx.fragment:fragment` (app, constraint only): raises fragment 1.1.0 pulled by Firebase Messaging's Play services libraries, flagged outdated by Google Play's SDK index; app has no Fragments of its own.
- `androidx.navigationevent:navigationevent` (app, constraint only): raises 1.1.x pulled by Compose 1.13 and Navigation 3, which crashes when focusable popup closes during a predictive back gesture; 1.2.0 ignores back events sent to removed input.
- `com.squareup.okhttp3:okhttp-brotli` (server, media): requests/decodes `br` responses, which server prefers over gzip, shrinking catalog and transcript transfers.

## Check and run

- One check: `scripts/check.sh` (assembleDebug + lintDebug + testDebugUnitTest, every module; `scripts/check.sh :feature:composer` for one). Gradle memory capped in `gradle.properties` (~10 agents build concurrently): don't raise it; never `./gradlew clean` on whole project.
- JDK 17: `export JAVA_HOME=/opt/homebrew/opt/openjdk@17` (macOS). Linux host: Gradle daemon uses JDK 21 pinned in `~/.gradle/gradle.properties` (DECISIONS #44); JDK 17 only provisioned toolchain. SDK: `~/Library/Android/sdk` (macOS); Linux host `ANDROID_HOME=/home/ovreuc/Android/Sdk`.
- Emulator: AVD `OpenCode_API_36` (Pixel 8, API 36). `scripts/emu.sh boot [port]` (headless, read-only; several agents can each run one on their own even port), `scripts/emu.sh install [port]`, `scripts/emu.sh shot out.png [port]`, `scripts/emu.sh kill [port]`. Never use or modify `Rebase_API_36`.
- Fixture server: `python3 /Users/vogel/dev/opencode-ios/scripts/session-lab.py serve` (REST/SSE on 127.0.0.1:4110, control page http://127.0.0.1:4110, see its `scripts/SESSION_LAB.md`). Emulator connects to `http://10.0.2.2:4110` via Enter a Server Manually (cleartext allowed for 10.0.2.2/localhost in debug builds only). Stop servers you start.

## Commits

- Commit every completed, verified change on feature branch, PR into `dev` (never commit to `dev` directly), one coherent change per commit. Message: what changed, why, what was verified (commands run, emulator checks); call out removed/replaced behaviour. Visual PRs include videos or images.
- In this shared checkout stage only `git add <paths>` for files you own, never `git add -A`. Don't amend, rebase, stash or reset other agents' work. Never commit secrets, `local.properties`, `google-services.json`, keystores, private screenshots/logs.

## Tests

- Port iOS unit tests (`/Users/vogel/dev/opencode-ios/OpenCodeTests/`) into each module's `src/test` (JVM, exhaustive `TestStore` like iOS `TestStore`), keeping iOS test names so suites diff side by side. Ported test fails: decide whether code wrong or Android differs on purpose; deliberate difference: change/delete test and note why in parity row. New test files beyond iOS test ports need coordinator approval.
- Isolation (iOS `TestIsolationGuard`): under JVM unit tests `DependencyValues.root` resolves `testValue`s, so even code outside `TestStore` never reaches live storage or network. Shared test support in Gradle test fixtures: feature modules via convention plugin; `:core`/`:server` own `testFixtures`:
  - `ai.opencode.core.testing` (`:core` fixtures): `TestIsolationRule` (`@get:Rule val isolation = TestIsolationRule()`) fails test leaking process-wide state (`AnimationTimeScale.shared`, `TuningStore.shared`, shared keys written through root, open `WireFixture`s, blocked network) and resets it; `TestIsolationGuard` (probes, `capturingViolations`, `Plugin`s via `META-INF/services`); `eventually { }`.
  - `ai.opencode.server.testing` (`:server` fixtures): `WireFixture` (iOS `WireFixture`: scripted replies for unique `wire-<uuid>.invalid` host, captured requests). Every `OpenCodeTransport.testValue` pool runs behind `TestNetworkBlock`: fixture hosts answered, loopback (`MockWebServer`) passes, anything else fails as unreachable host and is reported.
  - Requests sent once under tests (`NetworkRetry`) unless test sets policy. Opt-in live checks (iOS `liveServerReadContract`) run only with `OPENCODE_LIVE_SERVER`, `OPENCODE_LIVE_PASSWORD`, `OPENCODE_LIVE_SESSION_ID`, `OPENCODE_LIVE_DIRECTORY` set (e.g. against session-lab); else skipped, so `scripts/check.sh` stays offline.
