# Meld Patches

Morphe patches for [Meld](https://github.com/FrancescoGrazioso/Meld) and upstream [Metrolist](https://github.com/metrolistgroup/metrolist).

## About

Per-YouTube-channel local data isolation for **Meld** and upstream **Metrolist**:

- **Isolated per YouTube channel:** local listening history, search history, local playlists, favorites/liked items, active playback queue, and paired Spotify account (Meld).
- **Shared globally across channels:** downloaded songs, audio cache, and general app settings.
- **Streamlined channel switcher:** native Material 3 channel selector directly from the in-app Account Menu with paired Spotify status and instant profile switching.
- **Optional diagnostics:** includes a `debugMode` patch option for in-app diagnostic logs.

### How to use these patches

Click the button below, or manually add this repo url to Morphe Manager: https://github.com/deltaxsingh/Meld-Patches

<a href="https://morphe.software/add-source?github=deltaxsingh/Meld-Patches">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

## 🩹 Patches list

<!-- PATCHES_START -->
> **[v1.0.0-dev.8](https://github.com/deltaxsingh/Meld-Patches/releases/tag/v1.0.0-dev.8)**&nbsp;&nbsp;&middot;&nbsp;&nbsp;`dev`&nbsp;&nbsp;&middot;&nbsp;&nbsp;**2 patches** across **2 apps**&nbsp;&nbsp;&middot;&nbsp;&nbsp;[Full details](PATCHES.md)

| # | App | Patches | Version | Package |
|---|---|---|---|---|
| 1 | [**Meld**](PATCHES.md#meld-commeldapp) | 1 | `1.0.3` | [`com.meld.app`](https://play.google.com/store/apps/details?id=com.meld.app) |
| 2 | [**Metrolist**](PATCHES.md#metrolist-commetrolistmusic) | 1 | `14.2.0` | [`com.metrolist.music`](https://play.google.com/store/apps/details?id=com.metrolist.music) |
<!-- PATCHES_END -->

### 🛠️ Building locally

- Run `./gradlew buildAndroid`
- The built patches .mpp file is found in `patches/build/libs/patches-*.mpp`
- Patch the mpp file using [Morphe-Desktop](https://github.com/MorpheApp/morphe-desktop)
  like any other patch bundle.

See the [Morphe documentation](https://github.com/MorpheApp/morphe-documentation) for more information.

## 📜 License

Meld Patches is licensed under the [GNU General Public License v3.0](LICENSE)
