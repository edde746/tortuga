# Contributing to Tortuga

Tortuga is one repository: a Kotlin Multiplatform core in `shared/`, a Compose UI for Android, Android TV, Windows
and Linux, SwiftUI apps for iOS, iPadOS, macOS and tvOS, libmpv from
[edde746/mpv-build](https://github.com/edde746/mpv-build) on every platform, and a Ktor sync server.
[ARCHITECTURE.md](ARCHITECTURE.md) explains how the parts fit together.

## Prerequisites

- **A JDK to run Gradle**, 17 or newer. Gradle downloads the toolchains the modules build with when the machine lacks
  them: JDK 27 for `shared`, `dev`, `ui-compose` and the server, Temurin 25 for the desktop modules.
- **The Android SDK** with platform 37, found through `ANDROID_HOME` or `local.properties`. Without one, pass
  `-Ptortuga.android=false` (or set `TORTUGA_ANDROID=false`): Gradle then leaves out the Android modules and the
  Android targets of `shared` and `ui-compose`.
- **For the Apple apps:** an Apple silicon Mac (Kotlin/Native and the apps build for arm64 only), Xcode, and XcodeGen
  2.49.1, which `tools/install_xcodegen.sh <dir>` downloads into `<dir>`, checks by its sha256 and prints the path
  of. An older XcodeGen refuses to generate the project (`minimumXcodeGenVersion` in `apple/project.yml`).
- **Docker** for `:server:test` (Postgres in Testcontainers) and for running the server.
- **Bun 1.5.0** for the website.
- **Python 3** for `store/check.py` and the media server and test servers in `tools/media/`.
- **For `tools/brand/verify.sh`:** Xcode, the Android SDK's build-tools 37.0.0 and platform android-37.0, and
  ImageMagick 7.
- **For the test media:** ffmpeg with libx264, libx265 and libsvtav1, MKVToolNix, dovi_tool, uv and ImageMagick.

### libmpv

libmpv arrives with the build; there is no manual step. On Android the engine's version pins it; for the other
platforms `mpv-build.lock.json` records the mpv-build commit each is pinned to:

- Android: Gradle fetches mpv-build's `mpv-android` AAR (libmpv, FFmpeg and the JNI glue) from mpv-build's Maven
  repository as `dev.edde746:mpv-android`, at the version (its content key) that `mpv-engine-android`, at
  `edde746-mpv` in `gradle/libs.versions.toml`, depends on; the lock has no Android entry.
- Windows and Linux: mpv-build's `dev.edde746.mpv-artifacts` Gradle plugin downloads the pinned libmpv tarballs from
  `mpv-build.lock.json` and checks their sha256.
- Apple: Swift Package Manager fetches MPVKit (libmpv, FFmpeg and libass as XCFrameworks, and the `MpvEngine` Swift
  engine over them) from mpv-build at the revision in `apple/project.yml`, which must equal the lock's apple commit
  (the `dev.edde746.mpv-artifacts` plugin fails the Gradle build when they differ).

Windows, Linux and Apple are on d64e07d, the binaries of mpv-build's 0.2.2 release (the engine's version; its later
commits change only the Kotlin libraries and docs). FFmpeg ends a `Content-Range` without a last byte at its
`Content-Length`, and Windows' libmpv-2.dll ships beside the Vulkan loader it imports (`vulkan-1.dll`), which the
desktop app packages with it. Linux's libmpv links libstdc++, which libplacebo's `std::from_chars` calls on the user
shader path need (mpv-build #34; before it, SteamOS 3.8 failed the first shader with an undefined symbol). From
mpv-build's pull request #14 (069cc95f5, patch 0142) on, subtitles show a refresh early on MediaTek Android TV boxes,
as on Amlogic ones, unless the embedder sets `vo-mediacodec-osd-vsync-delay=1` there, as mpv-build's README says; the
Android engine does. `tools/set_native_revision.sh <commit|latest>` moves every pin site together, and
`tools/set_native_revision.sh --only <linux|windows|apple> <commit>` moves one platform. Each artefact carries
the licence texts of the components linked into it, which every app ships and About shows; a pin whose artefacts lack
them fails the builds ([licenses/README.md](licenses/README.md#mpv-builds-texts)).

## Repository map

| Path | Contents |
|---|---|
| `shared/` | the KMP core: model, addons, data (SQLDelight), playback, presentation stores, strings, sync, trackers, watch together, downloads |
| `shared/i18n/` | the strings: English and 20 translations |
| `dev/` | test-only KMP code that no release build links: the development session (`--dev` and its options), the test report's model, and the addon fixture recorder (`:dev:recordFixtures`: Cinemeta's and OpenSubtitles' answers, into `shared/src/commonTest/fixtures/live`; the stream lists in `fixtures/streams` are invented) |
| `ui-compose/` | the Compose UI for Android, Android TV, Windows and Linux, and its UI tests |
| `android/app/` | the Android app (Gradle project `:app-android`): phones, tablets and TVs in one APK |
| `android/mpv/` | the Android engine (`:mpv-android`) over mpv-build's `mpv-engine-android` library, which brings the `mpv-android` AAR and the subtitle fonts; holds only the bundled shaders |
| `android/baselineprofile/` | the Android app's Baseline Profile generator (`:baselineprofile`: D-pad journeys on a TV emulator) |
| `desktop/app/` | the Compose Desktop app for Windows and Linux (`:app-desktop`); its packaging (MSIX, Flatpak) in `desktop/app/packaging/` |
| `desktop/mpv/` | the desktop's pinned libmpv natives (`:mpv-jvm`) over mpv-build's `mpv-engine-desktop` library (FFM bindings, the Windows video host and Linux's Wayland video plane) |
| `apple/` | the SwiftUI apps for iOS, iPadOS, macOS and tvOS (`project.yml`, for XcodeGen) and their UI tests |
| `server/` | the sync server and the trackers' sign-in relay: Ktor and Postgres, shipped as one Docker image |
| `gradle/` | the Gradle wrapper and the version catalog (with the Gradle plugins `dev.edde746.strings`, kmp-kit's strings code generator, and mpv-build's `dev.edde746.mpv-artifacts`, the pinned libmpv artifacts) |
| `website/` | usetortuga.app (SvelteKit, static), with the demo addon the store review notes name (`static/demo/`) |
| `store/` | the store listings in the app's 21 languages (Amazon in 10), the stores' questionnaires and review notes, and the listing graphics; `store/check.py` checks them |
| `tools/` | `brand/` (the icon and TV banner SVGs and the scripts that make every platform's icons from them), `media/` (the test media's builders, the media server `serve.py`, the test addon `test_addon.py`, the fake Trakt `test_trackers.py` and the fake Sentry `fake_sentry.py`, which takes crash reports as edde746/bugs does), `install_xcodegen.sh`, `set_native_revision.sh`, `upload_symbols.sh` (the release build's debug-file uploads) |
| `.github/` | the CI workflow (`ci.yml`, on every push to `main` and every pull request), the release build (`build.yml`, dispatched by hand) and the issue forms |

## Build and test

Run these from the repository root unless a section says otherwise.

### Gradle

```sh
./gradlew :shared:checkTranslations :shared:jvmTest :shared:licenseTest :dev:jvmTest :ui-compose:jvmTest :app-desktop:test :app-android:assembleDebug --continue
```

It covers what most changes touch: the translation coverage check (`:shared:checkTranslations`, which the root `check`
doesn't reach), the shared core's and `dev`'s JVM tests, the licence checks (`:shared:licenseTest`, against
mpv-build's artefacts and what each app ships), the Compose UI tests, the desktop app's tests and the Android debug
APK.
`:ui-compose:jvmTest` needs a display: on a headless Linux machine AWT throws `HeadlessException`. `:shared:jvmTest`
leaves out the licence checks and the sync and watch-together end-to-end tests, which need a running server or
relay. On a Mac, add
`:shared:compileTestKotlinIosSimulatorArm64 :dev:compileTestKotlinIosSimulatorArm64`: Kotlin/Native rejects some
common code the JVM compiles (a call deprecated as an error there only, such as `String(CharArray)`).

| Command | What it does |
|---|---|
| `./gradlew :shared:verifyCommonMainTortugaDatabaseMigration` | checks the SQLDelight migrations against the schema; run it after a change in `shared/src/commonMain/sqldelight/` |
| `./gradlew :server:test` | the server's tests against Postgres in Testcontainers, with fake sign-in providers and trackers; Docker must be running |
| `./gradlew -Ptortuga.android=false :app-desktop:test` | the desktop app's tests on a machine without an Android SDK |
| `./gradlew :app-android:assembleDebug` | the debug APK, in `android/app/build/outputs/apk/debug/`; it installs as `com.edde746.tortuga.dev` ("Tortuga Dev") beside a release build |
| `./gradlew :app-desktop:run` | starts the desktop app on Windows or Linux; Linux needs a Wayland session |
| `./gradlew :app-desktop:createDistributable` | the desktop app image, in `desktop/app/build/compose/binaries/main/app/` |
| `./gradlew :shared:iosSimulatorArm64Test :shared:tvosSimulatorArm64Test :dev:iosSimulatorArm64Test` | the common tests on the iOS and tvOS simulators' runtimes (Apple silicon Mac); in a checkout under `~/Documents` the Keychain tests fail with OSStatus -34018, since macOS keeps the simulator's `securityd` from reading the test binary's entitlements there |

End-to-end runs of the server and of the shared sync client against it are in
[server/README.md](server/README.md), Development.

### Apple

```sh
xcodegen=$(tools/install_xcodegen.sh /tmp/tortuga-tools)
cd apple && "$xcodegen" generate
xcodebuild -project Tortuga.xcodeproj -scheme Tortuga-iOS -configuration Debug -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
xcodebuild -project Tortuga.xcodeproj -scheme Tortuga-tvOS -configuration Debug -destination 'generic/platform=tvOS Simulator' CODE_SIGNING_ALLOWED=NO build
xcodebuild -project Tortuga.xcodeproj -scheme Tortuga-macOS -configuration Debug -destination 'platform=macOS,arch=arm64' CODE_SIGNING_ALLOWED=NO build
```

`apple/Tortuga.xcodeproj` is generated and not committed: change `apple/project.yml` and generate again. Each build
runs Gradle first (the "Build TortugaKit (Kotlin)" phase) to link the shared Kotlin framework for that platform:
Debug links `:dev`'s, which carries the development session, and Release links `:shared`'s. The iPhone, iPad and
Apple TV targets sign with a team for real devices; to run on your own device, set `DEVELOPMENT_TEAM` to your team.

### Website, store listings, icons

```sh
cd website && bun install --frozen-lockfile && bun run check && bun run build
```

```sh
python3 store/check.py
tools/brand/verify.sh
```

[website/README.md](website/README.md) covers the site's development server and deploys. `store/check.py` checks
every store field in every locale against its store's limit and the listing rules, and the demo addon's files; run
it after any change in `store/`. `tools/brand/verify.sh` compiles the icons and banners that `tools/brand/generate.sh`
makes with each platform's toolchain; run it after a change in `tools/brand/`.

## Strings

Every string the apps show comes from `shared/i18n/`: `en.i18n.json` is the base, and `ar`, `cs`, `de`, `es`, `fr`,
`hi`, `id`, `it`, `ja`, `ko`, `nl`, `pl`, `pt-BR`, `ro`, `ru`, `sv`, `th`, `tr`, `uk` and `vi` are the 20 translations.

- Nested objects group keys. `${name}` is a parameter. An object with CLDR plural keys (`zero`, `one`, `two`, `few`,
  `many`, `other`) is a plural, and `${n}` is its count.
- kmp-kit's `dev.edde746.strings` Gradle plugin generates Kotlin accessors (`T`) into `shared` at build time, so both
  UIs read the same strings; the Apple apps' Info.plist purpose strings are generated from the same files.
- English defines every key, its shape and its parameters. A translation may not add a key or change one's shape or
  parameters: the generator stops the build.
- A key that a translation lacks, or leaves empty, shows in English at run time. `:shared:checkTranslations` fails on
  every English key a translation lacks, so a new string goes into all 21 files in the same change.
- Text built from data (durations, `S1E2`, sizes, relative dates, stream badges) is formatted in `shared`, not in a
  view.

## Code and tests

- Keep it minimal and boring: no abstraction before its third caller, no wrapper around a single call, no
  compatibility shims. Delete what your change leaves unused in the same change.
- Errors fail loudly at the boundary. No empty `catch`.
- The shared core decides what shows when. A Compose or SwiftUI view renders a store's state and sends intents.
- A change to `shared`'s API comes with every UI that uses it: the Compose apps and the Apple apps both build.
- Configured addon URLs and stream URLs can carry keys to other services. Redact them in logs and test fixtures.
- A change that bundles a new component (a library, a font, a native library) lists it with its licence in
  `shared/src/commonMain/kotlin/com/edde746/tortuga/presentation/settings/ThirdPartyNotices.kt`, which the About
  screen shows, for each platform that ships it, and adds its licence texts to `licenses/` (`licenses/README.md`).
  `ThirdPartyNoticesCoverageTest` (`:shared:licenseTest`) fails on a Gradle module the Android release build, the
  desktop app or Apple's framework resolves, or a Swift package an Apple app links, whose project has no notice there
  or no prefix in the test's map; `ThirdPartyLicenseFilesTest` fails on a notice whose texts its app doesn't ship.
- A test defends an observable contract: behaviour, boundaries, transitions. No tests of markup, wiring or defaults.
- Comments state what the code does and why, as facts about the code.

## UI tests

The Compose UI tests run in `:ui-compose:jvmTest`. The Android device tests (`shared/src/androidDeviceTest`) run on a
connected device or emulator; the engine's own device tests run in mpv-build's `kotlin/` build.

The Apple UI tests (`apple/TortugaUITests/`, the `Tortuga-*-UITests` targets) drive a Debug build in a development
session against the media server and two test servers in `tools/media/`:

1. `tools/media/make-matrix.sh` builds the test media into `tools/media/out/matrix/`; `make-live.sh` and
   `make-error-video.sh` add the live channel and the error videos the player tests play.
2. `python3 tools/media/serve.py 8765` serves `tools/media/out/` with Range support.
3. `python3 tools/media/test_addon.py --media http://127.0.0.1:8765/matrix --search --pages --live --similar
   --title series:tt5626028:MyHeroAcademia --title series:tt0962826:BlackLagoon --title movie:tt5311514:YourName` (one
   command) is the test addon, on port 8766, its manifest at `/manifest.json`.
4. `python3 tools/media/test_trackers.py --approve-after 12` is the fake Trakt, on port 8772.

The test runner reads these variables; `xcodebuild test` passes each as `TEST_RUNNER_<name>`
(`TEST_RUNNER_TORTUGA_ADDON=http://127.0.0.1:8766/manifest.json`):

| Variable | Value |
|---|---|
| `TORTUGA_ADDON` | the test addon's manifest URL; required by every test that installs the test addon |
| `TORTUGA_TRACKERS` | the fake Trakt's base URL; required by the tests that connect a tracker |
| `TORTUGA_LANGUAGE` | the app's languages, most preferred first, comma-separated; default `en` |
| `TORTUGA_MUTE` | `1` starts the player muted |
| `TORTUGA_DEV_SETTINGS` | device settings for every launch, `key=value` separated by spaces |
| `TORTUGA_FILES` | a folder with `not-tortuga.json` (any JSON), `tortuga-test.glsl` (a shader that shows the picture as it is) and `oversized.glsl` (one byte over 32 MiB); required on the Mac by the tests of `PlayerTests` and `SettingsTests` that import a file |

These classes need servers started otherwise, each in a run of its own, since the other tests don't expect what the
flags add to Home:

| Test class | Also needs |
|---|---|
| `GuideTests` | `--guide` on the test addon |
| `CollectionsTests` | `--collections` on the test addon |
| `DownloadsTests` | `--downloads --download-rate 128 --download-hold slow --download-hold-lazy lazy` on the test addon, `TORTUGA_DOWNLOAD_HOLD_SLOW=http://127.0.0.1:8765/hold/slow` and `TORTUGA_DOWNLOAD_HOLD_LAZY=http://127.0.0.1:8765/hold/lazy` |
| `EarlyDetailTests` (Apple TV) | `--airing` on the fake Trakt |
| `CrashReportTests` | `python3 tools/media/fake_sentry.py`, its base URL (`http://127.0.0.1:8773`) in `TORTUGA_SENTRY` |

Tests that read `TORTUGA_SERVER`, `TORTUGA_EXCHANGE` or `TORTUGA_WATCH_RELAY` also need a running sync server, a
watch-together relay, or a process on the host that acts on the files the test writes (pointer clicks and drags on
the Mac, codes for a second device). Without them those tests fail at once and say which variable is missing.

## Commits

Conventional Commits: `type(scope): lowercase imperative summary`, at most 72 characters, no period. The scope is the
area changed (`shared`, `compose`, `apple`, `server`, `i18n`, `website`, `store`, `build`, ...). Examples from the
history: `fix(compose): hyphenate words wider than a card or tile`, `feat(apple): rate a title from detail's ratings
row`.

## Pull requests

- New features and large changes start as an issue, so their design and scope are agreed before any code; a pull
  request without that discussion may be closed.
- One change per pull request, branched from `main`, titled like a commit.
- Run the checks for what you changed: the Gradle command under Build and test for Kotlin (and `:server:test` for
  `server/`), the three Apple builds when `shared` or `apple/` changed, `bun run check` and `bun run build` for the
  website, `python3 store/check.py` for `store/`, `tools/brand/verify.sh` for `tools/brand/`.
  `.github/workflows/ci.yml` holds the same Gradle tests for Linux and Windows runners, the Kotlin/Native tests and
  the three Apple builds for macOS, and the website's check and build; it runs on every push to `main` and every pull
  request, and a failing job keeps its test reports as an artifact.
- A behaviour change comes with a test that fails without it.
- A change to what the app shows comes with screenshots in the pull request's description, before and after, on every
  platform it touches (phone, tablet, Android TV, iPhone, iPad, Mac, Apple TV, Windows, Linux). A change to motion,
  focus or navigation comes with a short screen recording instead.
- New strings come in all 21 languages.
- A pull request made with an AI assistant names the models used in its description (e.g. Claude Sonnet 4.5, GPT-5,
  Gemini 3 Pro).
- The description contains the sentence of the Contributor License Agreement below.

## Contributor License Agreement

Every pull request's description contains this sentence, written by the person who submits it:

> I have read and agree to the terms in CONTRIBUTING.md.

A pull request without it is not merged. With it, you agree to these terms for everything you submit in that pull
request, its later commits included (the "Contribution"):

1. **Copyright assignment.** You assign to edde746 (the "Owner"), who owns the Tortuga project, all copyright in the
   Contribution, worldwide and for its full term, effective when the Contribution is merged.
2. **Licence where assignment is not possible.** Where the law does not allow that assignment, or it is not
   effective, you instead grant the Owner a perpetual, worldwide, irrevocable, royalty-free, transferable and
   exclusive licence, with the right to sublicense, to use, copy, modify, publish, distribute and relicense the
   Contribution.
3. **Any licence.** The Owner may distribute the Contribution under the GNU General Public License, version 3 only, the
   repository's licence ([LICENSE](LICENSE)), and under any other terms, proprietary and commercial ones included, and
   in app stores.
4. **Licence back.** The Owner grants you a perpetual, worldwide, non-exclusive, royalty-free licence to use, copy,
   modify, distribute and sublicense your own Contribution for any purpose.
5. **Patents.** You grant the Owner and everyone who receives the Contribution from the Owner a perpetual, worldwide,
   royalty-free, irrevocable licence to any patent claims you can license that the Contribution infringes.
6. **Your right to submit.** You confirm that the Contribution is your own work, or that you have the right to submit
   it under these terms, including your employer's permission where it is needed. Name any third-party code and its
   licence in the pull request's description; these terms do not transfer rights in that code.

The Contribution is provided as is, without warranty, and you are not required to support it.
