# EZ Player

A private, ad-free video player for Android 11 and newer (64-bit phones). It never goes online.

## Get the APK
1. Make a **Private** GitHub repository (the app signing key is in this folder).
2. Upload everything here, including the hidden `.github` folder.
3. Open **Actions**, wait for the green tick, and download **EZPlayer-apk**.

## Where things are
| File | What it does |
|---|---|
| `Core.kt` | Groups videos by folder or series name, sorting |
| `Crypto.kt`, `Vault.kt` | Private videos: password, recovery code, encryption |
| `Data.kt` | Finds videos, saves positions, thumbnails, settings |
| `Screens.kt`, `Ui.kt` | Home, folder, search, Private and Settings screens |
| `Player.kt` | The player, touch controls, subtitles and sound |
| `Vlc.kt` | VLC's engine, the main player |
| `Jobs.kt` | Locks and restores big videos in the background |

Private videos are kept encrypted in the hidden folder `.EZPlayer` in the phone storage. Do not delete that folder.

Built with libVLC (LGPL 2.1), AndroidX Media3 (Apache 2.0) and the Jellyfin FFmpeg decoder (GPL 3.0).
