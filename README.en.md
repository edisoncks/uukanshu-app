# uukanshu

[繁體中文](README.md) | English

A clean, minimalist Android reading app for novels from [uukanshu.cc](https://uukanshu.cc) — just the story, no ads, no images.

> The app itself is in Traditional Chinese. This English guide mirrors the Traditional Chinese [README](README.md) (which may be newer).

---

## Install

1. On your phone, open the [**Releases page**](https://github.com/edisoncks/uukanshu-app/releases/latest).
2. Download `uukanshu-{version}.apk`.
3. Open the file to install.
   - Requires **Android 12 or newer**.
   - If asked, allow your browser to “Install unknown apps” once.

Open **uukanshu** and start reading.

## Update

- New versions prompt automatically (at most once a day).
- Or check manually: **設定 → 更新 → 檢查更新**.
- Tap **立即更新**, wait, then **立即安裝**. Your shelf, downloads and settings are kept.
- The first in-app update asks you to allow **uukanshu** to “Install unknown apps” once.

## How to use

Wireframes below use placeholder text (`示例` = example, not real novel content):

### Book detail

```txt
← Book Title Example   (top bar: back + title)
-------------------------------
Author: Example
[ Continue: Ch.12 ]
[ Download whole book ]
[ Share link ]
[ Export EPUB ]

872 chapters · 3 saved
-------------------------------
1. Ch.1 Example  ✓
2. Ch.2 Example  ✓
3. Ch.3 Example  ✓
4. Ch.4 Example
```

- The top bar keeps the book title visible while scrolling; back is top-left.
- **Continue reading** jumps back in; **Download whole book** saves it offline.
- The chapter list shows 100 chapters per page — tap the page number to jump straight to a page.
- Saved chapters show **✓**; **Share link** sends the book URL to a friend.
- **Export EPUB** packages the saved (✓) chapters into an EPUB and opens the system share sheet, so you can save it or send it to another reader. Chapters that were not downloaded are not included, and nothing is fetched.

### Reader

```txt
← Book Title Example
307 / 872 Ch.8
-------------------------------

Body text…
(selectable)

-------------------------------
[⚙] [Prev] [Next]
```

- Scroll to read, switch chapters at the bottom. The **⚙** sheet holds language (繁體/簡體), font size (remembered), theme (auto/light/paper/dark), font family (sans/serif), and line/paragraph spacing (all remembered).

### Four tabs

- **首頁 Home**: recent updates + categories.
- **搜索 Search**: search by title.
- **書架 Library**: saved books.
- **設定 Settings**: appearance, language, 追更 (auto-check for shelf updates), update (current version lives here).

### Shelf updates

- A book with new chapters shows **有更新 N章** on the shelf; tap **檢查更新 (Check for updates)** to refresh anytime.
- Automatic checks need 追更 auto-check on in Settings: daily in background, plus once when opening Library after 6h.
- The badge clears after Detail successfully refreshes the chapter list, or after a full download completes; it stays when offline or when refresh fails.

### Appearance

In Settings, or the reader settings sheet behind the **⚙** icon at the reader's bottom left:

- **auto / light / paper / dark** — the choice applies to the whole app.
- **Paper** is a fixed warm-sepia palette that ignores the wallpaper-derived theme colors, so it looks the same on every device and Android version.

## Offline

- Opened/downloaded chapters work without internet.
- **離線模式 · 緩存版本** on the detail page means you are reading the saved copy.
- If that flag never clears: when the online chapter list is shorter than your saved one (chapters removed on the site), the app keeps your local copy instead of overwriting it. To take the online list, tap **重新同步章節列表** on the detail page (chapters the site removed are deleted along with their downloads).
- Out of space? Delete finished books from the library.

## Troubleshooting

| Problem                                       | What to do                                              |
| --------------------------------------------- | ------------------------------------------------------- |
| Can't install                                 | Android 12+, allow “Install unknown apps”, retry.       |
| Downloaded file won't open                    | Incomplete download — delete and re-download.           |
| Update/book fails to load                     | Check connection, tap Retry. Saved chapters still work. |
| Wrong Chinese script (Traditional/Simplified) | Settings → Language, or the reader's **⚙** sheet.       |
| Text size                                     | Reader **⚙** → slider or − / + (remembered).            |

## Privacy

- No account, no ads. Progress and downloads live only on your phone and are excluded from Android backup. Settings are stored on your phone too; if you have Android backup enabled, the system may include them in that backup. The app itself uploads nothing.
- Network is only used for novel text (uukanshu.cc) and update checks (GitHub Releases).

## Need help?

- [Open an issue](https://github.com/edisoncks/uukanshu-app/issues) with your app version (Settings → Update → current version), phone model, and what you tapped.
- Older versions: [all releases](https://github.com/edisoncks/uukanshu-app/releases).

## For developers

Internals live in [`docs/`](docs/README.md).
