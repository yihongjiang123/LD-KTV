<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="120" alt="LD KTV icon"/>

# LD KTV

A karaoke (KTV) app for Android TV

Remote-control & mobile web song picking · Multi-source accompaniment with word-by-word lyrics · Guide bubble and mini-window playback

</div>

---

## Important Notice (严正声明)

This software is a completely free and open-source project for personal, non-commercial use.

- **【No commercial use of any kind】**: This software (including its source code and compiled APK) must never be repackaged, pre-installed on hardware, sold with paid technical support, or commercially operated by any vendor or individual.
- **【Report scams】**: If you paid money for this software, you have been scammed — report the vendor to the platform immediately and request a refund.
- All copyrights of songs, accompaniments, MVs and lyrics belong to their original platforms and rights holders. Please use them only within legally authorized scopes.
- For the full license terms, see the [LICENSE](LICENSE) file in the project root.

## Song Library and Song Picking

| Source | Usage |
| --- | --- |
| Kuwo/Kugou | Search online and sing instantly; after logging into a Kugou account, premium tracks available to the account can be fetched, with multi-source accompaniment fallback. |
| NetEase Cloud Music | Search online and sing instantly; a NetEase Cloud Music account login is required. Link extraction and lyrics are adapted separately for Kugou, NetEase and 5sing. |
| 5sing Music | Search accompaniments online and sing instantly, no login required. |
| Local library | Recently played, favorites and locally cached songs can be played directly. |

- Song search by title, artist, charts, categories, recently played, favorites and local library.
- Switchable multi-source playback: one-tap switching of the music source on the home page, including Kugou, NetEase Cloud Music, 5sing and more; link extraction and lyrics are adapted per source.
- TV remote control and mobile QR-code song picking: on the same LAN, open the web page on a phone to search, queue, pin, delete, switch songs, toggle original/vocal-off tracks, pause and resume — no app installation needed.
- Queue management for picked, sung and favorite songs, with batch picking and queue pinning.
- Automatic accompaniment selection: prefers original platform accompaniments with multi-source fallback, and automatically filters out ad links, bird-sound effect versions and tracks with obvious residual vocals; premium tracks available to the logged-in Kugou account can be fetched.

## Playback and Settings

- Full-screen playback and mini-window preview after leaving the player: pressing Back shows no confirmation dialog and music keeps playing; the mini window on the home page and sub-pages syncs the MV picture, lyrics and guide bubble, and tapping the mini-window card returns to the player with the current progress; after the background queue finishes, a public-service ad page plays automatically.
- Song switching, replay, seeking, one-tap original/vocal-off switching, pitch shift (±12 semitones) and volume control.
- Lyrics based on Kugou's official word-by-word KRC: officially bound accompaniments use the original lyrics timeline directly, ordinary unbound tracks are calibrated with a ±2-second first-vocal offset; a very small number of obscure songs that are off by a whole line go through a dedicated dual-window cross-check re-alignment, which only applies a constant overall shift — ordinary songs are never touched.
- Manual original-vocal calibration: briefly turn the original vocal on and off, and the accompaniment and lyrics are calibrated to the original vocal's timeline; if the accompaniment lags it speeds up slightly to catch up, if it leads it is pulled back, resuming constant speed without pitch change once aligned.
- Two-line word-by-word lyrics: the current line follows along with a gradient, the next line is previewed; in the last 10 seconds of an intro or interlude, an "M" bubble counts down 5→1 and disappears when singing starts (hidden while paused).
- Chained multi-source MV resolution (Kugou, Bilibili, NetEase Cloud Music); if no MV is found, a built-in background is used automatically without interrupting the singing.
- The launcher icon and the home-page logo use the new blue-purple gradient spectrum icon.
- The settings page supports Kugou QR-code login, Cookie login and permission verification, plus cache size limit, cache clearing, Wi-Fi-only caching and online update check.

## Download and Storage

- Lyrics and accompaniment caches are isolated per audio track ID; this version enables a brand-new v2230 cache namespace and does not read possibly miswritten lyric caches from older versions — just install over the old one.
- Local caching and reuse of audio and lyrics; manual original-vocal calibration results are cached per accompaniment.
- When the app exits (confirmed exit on the home page, task removed, service destroyed), background playback stops immediately and the foreground notification is removed — no leftover music.

## Installation and Updates

- Current version: v2.2.30 (versionCode 93), package name com.ld.ktv, minimum Android 7.0 (API 24), target Android 14 (API 34).
- Release signing certificate SHA-256: 585dc5df2845b5d114623f696d9e8a1d6d2242777f5751d386a7a97ade6bec0b; versions signed with the same certificate can be installed directly over the old one without uninstalling.
- In-app online update check with an update-reminder toggle.
- APK and source archives are in the `download` folder; official releases (release notes, known issues) are on the [Releases page](https://github.com/yihongjiang123/LD-KTV/releases).

### UI Reference and Original Author

The UI layout and interaction logic reference the [Maidong KTV](https://gitee.com/yangyachao-X/maidong-ktv) project (largely the same interaction logic, with permission from the original author "杨家三郎 / Yangjiasanlang"); the playback engine, accompaniment search, MV resolution and lyric sync are independently implemented.

### Key Differences from Maidong KTV

- **Library replacement**: the original iGeBa and YC libraries are replaced with NetEase Cloud Music, Bilibili, Kugou and 5sing Music — instant song picking.
- **No extra setup**: no additional library download and no extra login required to pick and sing songs.
- **Mobile web song-picking UI**: heavily optimized with reference to the "K米点歌" mini-program.

## License

[MIT](LICENSE)
