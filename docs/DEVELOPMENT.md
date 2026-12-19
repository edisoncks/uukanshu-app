# Development

How to build, test, and sign the app locally.

## Requirements

- OS: Linux (these instructions), macOS/Windows should work with the same
  `mise` toolchain but paths differ.
- Toolchain is pinned in [`mise.toml`](../mise.toml):
  - Java 17, Gradle 9.6.0, Kotlin 2.5.0
  - Android SDK installed **project-local** in `.android-sdk/`
    (`ANDROID_SDK_ROOT` / `ANDROID_HOME` point there via `mise.toml [env]`).
- App targets: `minSdk 31` (Android 12+), `targetSdk 36`, `compileSdk 37.2`
  (see `app/build.gradle.kts`).
- Permissions: what the app declares and which behaviour owns each entry is
  inventoried in [ARCHITECTURE.md § Permissions](ARCHITECTURE.md#permissions) —
  keep that list there, not here.

## First-time setup

```sh
mise install            # install pinned runtimes (project-local, no global installs)
mise run setup-android  # platforms;android-37.2, build-tools;36.0.0, platform-tools (first time only)
```

`setup-android` bootstraps `cmdline-tools` under `.android-sdk/` if missing,
accepts licenses, and installs the three packages above.

## Build

```sh
mise run build          # ./gradlew assembleRelease
# → app/build/outputs/apk/release/uukanshu-{version}.apk
```

Notes:

- The output APK is always renamed to `uukanshu-{version}.apk` from
  `versionName` (see the `androidComponents` block in `app/build.gradle.kts`).
- Release builds set `isMinifyEnabled = true` + `isShrinkResources = true`
  with `proguard-rules.pro`. Debug builds skip minification.
- `versionName` in `app/build.gradle.kts` is the **single source of truth**
  for the version. The release tag (`vX.Y.Z`) and the APK asset name must
  match it — see [RELEASING.md](RELEASING.md).

## Test

```sh
mise run test           # ./gradlew testDebugUnitTest
```

Unit tests live in `app/src/test/java/cc/uukanshu/` and cover the pure-logic
layers — no device or emulator needed, though Robolectric backs the Room and
DataStore ones. List them with `ls app/src/test/java/cc/uukanshu/`: the class
names say what they cover, and this doc deliberately does not repeat the list
(a hand-maintained inventory only goes stale). Instrumented tests (they do
need an emulator) live in `app/src/androidTest/`.

CI (`.github/workflows/ci.yml`) runs the JVM unit tests, `./gradlew lintDebug`,
and `./gradlew assembleDebugAndroidTest` on pushes to `main` and pull requests.
It does not run instrumented tests: `MigrationTest` proves v1→v5 data survives
real Room migrations (`DbSchemaTest` only checks schema exports/wiring), so run
it on an emulator or device as a manual release gate:

```sh
mise run setup-signing   # once per checkout if release.keystore is missing
mise exec -- ./gradlew connectedDebugAndroidTest
```

`EpubWriterTest` also writes `app/build/test-epub/sample.epub`; use it for a
manual EPUBCheck run when touching the exporter (see [CONTRIBUTING.md](CONTRIBUTING.md)
for the test workflow).

Add a fixture or a test with any parser, merge or updater change — what those
tests pin is real site behaviour, documented in [SCRAPING.md](SCRAPING.md).

See [CONTRIBUTING.md](CONTRIBUTING.md) for the expected workflow before
pushing.

## Signing

Release builds must be signed — Android rejects unsigned APKs at install
time ("package appears to be invalid").

`versionName` is `X.Y.Z` or `X.Y.Z-<prerelease>` (e.g. `1.2.19-beta`), and
`versionCode` is derived from it — never hand-edit `versionCode`. A release
maps to X×10⁶ + Y×10³ + Z with each component bounded 0..999 at configure
time, so two releases cannot collide (a typo'd `1.0.1234` fails the build
instead of sharing a code with `1.1.234`).

A prerelease keeps the code of its core version: `1.2.19-beta` builds
`1002019`, the same as `1.2.19`. Android refuses only a *lower* versionCode
([versioning docs](https://developer.android.com/studio/publish/versioning)),
so a beta installs over any earlier release and the final installs over its
own betas; going back to an older stable release means uninstalling first.
Publish betas as GitHub **prereleases** — the in-app updater is stable-only
(see [RELEASING.md](RELEASING.md#publishing-a-prerelease-beta)). The mapping
is self-checked at configure time.

Resolution order in `app/build.gradle.kts` (`signingConfigs.release`):

1. `UUKANSHU_KEYSTORE_FILE` (env var or Gradle property) + companion
   `UUKANSHU_KEYSTORE_PASSWORD` / `UUKANSHU_KEY_ALIAS` / `UUKANSHU_KEY_PASSWORD`.
   This is the path for local manual signing (e.g. hand-built betas) —
   official finals are built on CI from the `production` environment
   secrets instead (see [RELEASING.md](RELEASING.md)).
2. Otherwise the repo-root `release.keystore` dev key (password/alias
   `uukanshu`, from `mise run setup-signing`) — local builds only.
   Official finals are built on CI from the `production` environment
   secrets instead (see [RELEASING.md](RELEASING.md)). `setup-signing`
   refuses to overwrite an existing file.
3. If neither exists the build **fails fast** with a message suggesting
   `mise run setup-signing` or the official vars. A debug-signed release
   would require uninstall to update, so it needs explicit opt-in:
   `-PallowDebugSigning=true` or `UUKANSHU_ALLOW_DEBUG_SIGNING=1` (throwaway
   local builds only, never official releases). A bare `-PallowDebugSigning`
   does **not** work: Gradle sets a valueless property to the empty string.

Generate a dev key on a fresh checkout:

```sh
mise run setup-signing   # creates gitignored release.keystore (password/alias uukanshu)
```

Updates signed with a **different key** require users to uninstall first
(data loss). When signing by hand (betas), verify before publishing:

```sh
export ANDROID_SDK_ROOT=$PWD/.android-sdk
.android-sdk/build-tools/36.0.0/apksigner verify \
  app/build/outputs/apk/release/uukanshu-X.Y.Z.apk
```

## Project layout

```text
app/src/main/java/cc/uukanshu/
  MainActivity.kt        # setContent only; shell lives in ui/AppNavHost.kt
  App.kt                 # Application singletons (gate/db/site/repo/downloads/prefs/t2s/update)
  Site.kt                # BASE_URL + fixed category catalogue (ids 1..10)
  di/Deps.kt             # RepoApi/PrefsApi + T2S/BookDownloadManager + container
  core/Errors.kt         # friendly (UI Chinese, URL-stripped) + cancellation-safe helpers
  core/Display.kt        # single T2S render rule
  data/
    net/SiteApi.kt + SiteGateway.kt + UukanshuGate.kt  # HTTP client behind a fakeable interface + single-flight gate + BulkFetch marker
    parse/Parser.kt (facade) + BookIds/CardsParser/TocParser/MetaParser/ChapterParser/ParserText
    repo/BookRepo.kt + TocDiff/ShelfOrder/TocSource/TocState/TocRevalidator
    db/                  # Room: AppDb, Entities (+metas/cachedPageIds), DAOs
    export/EpubWriter.kt + EpubExporter.kt  # cached chapters -> EPUB (zip/XML, no new deps)
    prefs/Prefs.kt       # DataStore: user prefs/check timestamps; updater job record is device-local noBackupFilesDir
    convert/T2S.kt       # Traditional → Simplified (opencc4j) + LRU
    update/              # UpdateApi/ReleaseFetcher, UpdateDownloader/ApkDownloader, ActivityLauncher, DownloadRequestMatcher, UpdateDownloadRecord, APK integrity (ApkState), VersionCompare, JsonMini
    updatecheck/         # 追更: UpdateChecker (6h foreground gate), BookUpdateScheduler/Worker (24h), Notifier, AppInit
    paging/BookPagingSource.kt       # Home Paging 3 source, per-list seen-id dedup
    download/BookDownloadManager.kt  # app-scoped, monitor-serialized ownership/state, slot-queued
  ui/
    AppTheme.kt (pure isDark + fixed paper palette/scheme) + ThemeOptions.kt (THEME_OPTIONS + ThemeOptionsCard, shared by Settings and the reader sheet; composed by a Robolectric layout test) + AppNavHost.kt (tabs/nav/update overlay) + Nav.kt (Routes) + VmFactory.kt (single VM factory)
    home/ detail/ search/ reader/ library/
      # each: *Screen.kt (composable) + *ViewModel.kt (StateFlow UI state)
      # reader splits helpers: ReaderErrors/ReaderHeader/ReaderParagraphs/ReaderTitle (+ Screen/ViewModel)
    settings/            # SettingsScreen.kt only — plain composable on Prefs (no VM of its
                         # own: everything here is pref writes other screens already collect)
    update/              # UpdateDialog + pure UpdateDecisions + UpdateViewModel (no Screen)
app/src/main/res/        # launcher icons, theme, FileProvider paths
app/schemas/             # Room schema exports
app/src/test/            # unit tests (see above)
```

Gradle config: `settings.gradle.kts` (repo root name `uukanshu`, `FAIL_ON_PROJECT_REPOS`
with google()/mavenCentral()), root `build.gradle.kts` (plugin aliases only),
`gradle.properties` (`android.useAndroidX`, Kotlin official code style).
