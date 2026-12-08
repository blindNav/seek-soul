# SeekSoul

An Android Soulseek client for audio. It searches, filters and downloads files.

- **Search** the Soulseek network. Results are split into two tabs:
  - **Music**: FLAC, MP3, AAC/M4A, OGG, Opus, WAV, AIFF, APE, WavPack, DSD, WMA.
  - **Images**: JPG, PNG, WEBP, GIF, BMP, HEIC (covers, scans, artwork). Downloaded pictures are checked to be real images before they are saved; anything else is deleted.
- **Filters** (Music tab):
  - format
  - lossless only
  - bitrate (lossy files), sample rate and bit depth, with a **Minimum / Exact** toggle (at least the value, or exactly it)
  - CBR/VBR
  - hide unknown quality
  - free slot only
  - maximum queue length
  - file size and duration
  - words to include or exclude in the path
- **Sort** by best quality, speed, queue, size or name.
- **Folders view** groups results by user and folder. **Name match** keeps only folders whose own name contains the search words, so a search finds albums rather than stray tracks. **All** downloads the *whole* folder from the user, including subfolders (CD1, CD2, Scans) and, optionally, its pictures; it doesn't stop at the files that matched.
- **Browse a user's folders**: the folder button on any result opens that folder in the user's shares, with:
  - a breadcrumb path and parent-folder navigation;
  - subfolders;
  - **related** folders: the other folders in the same parent, such as the artist's other albums;
  - download of single files, the folder, or the folder with its subfolders.

  Only music and pictures can be downloaded from the browser; other file types are shown but blocked.
- **Downloads**:
  - downloads resume (a partial file is kept and the transfer restarts from where it stopped)
  - a foreground service keeps transfers running in the background
  - the queue is saved across app restarts
- **Save location**: any folder you pick (Storage Access Framework). By default, music goes to `Music/SeekSoul` and pictures to `Pictures/SeekSoul`, because Android keeps pictures out of the Music folder. Pick a folder to keep covers next to the music. You can choose to make one subfolder per album.
- **Theme**: System, Light or Dark. Material You dynamic color on Android 12+.

## Album art

- **Downloaded files** show the cover embedded in the file (MP3 ID3, FLAC picture block, M4A), read on the phone.
- **No embedded cover, and search results:** the artist and album are taken from the file's tags or guessed from the folder path. SeekSoul then looks them up on [MusicBrainz](https://musicbrainz.org) and shows the [Cover Art Archive](https://coverartarchive.org) front cover. Turn this off in Settings → Album art; it sends artist and album names to musicbrainz.org.
- Nothing is downloaded from other Soulseek users for artwork.
- Images are size-capped, decoded only by Android's own image decoder, and cached in the app's cache folder. "Not found" results are remembered for 7 days so the app doesn't repeat lookups.
- After a reinstall or data restore, Android may stop letting the app read songs it saved earlier. The Downloads screen then offers an **Allow** button that asks for the "music and audio" permission.

## Where the app keeps data

| What | Where | Kept on update | Kept on uninstall |
|---|---|---|---|
| Settings (account, theme, folders, backup options) | `/data/data/dev.seeksoul/files/datastore/settings.preferences_pb` | yes | no |
| Download list | `/data/data/dev.seeksoul/files/downloads.json` | yes | no |
| Unfinished downloads (for resume) | `/data/data/dev.seeksoul/no_backup/partials/*.part` | yes | no |
| Album art cache | `/data/data/dev.seeksoul/cache/artwork/` (Android may clear it) | yes | no |
| Finished music | `Music/SeekSoul/` or the folder you picked | yes | yes |

The `/data/data/...` paths are private to the app. You can't browse them without root, but `adb shell run-as dev.seeksoul ls files` works on debug builds.

## Backup & sync (Settings → Backup & sync)

- **New file…** creates `seeksoul-backup.json` wherever you choose in the system file picker. To keep it in Google Drive, pick **Drive** in the picker's side menu (the Google Drive app must be installed). No Google sign-in or API key is needed inside SeekSoul, because the Drive app uploads the file for you.
- **Use existing…** points the app at a backup file that already exists, for example one in Drive from another phone.
- **Sync now** writes the file. **Sync automatically** writes it about 5 seconds after any change.
- **Restore from file…** replaces your settings with the ones in the file and adds its downloads to your list; nothing is removed. Afterwards, the restored file becomes the sync target.
- **Include password** is off by default because the file is plain JSON. Without it, a restore asks you to type the password again.
- The download folder you picked is restored only if this phone still has access to it. On a new phone, pick it again.

Android's own backup is also enabled. If backup to your Google account is turned on in the phone's settings, Android copies the settings and download list automatically and restores them when you reinstall the app or set up a new phone.

## Updating without losing data

Android installs a new APK over the old one and keeps all app data only when:

1. the package name is the same (`dev.seeksoul`),
2. both APKs are signed with the **same key**, and
3. the new `versionCode` is not lower than the installed one.

This project signs every build (debug and release) with `keystore/seeksoul.jks`, configured in `keystore.properties`. That key is a copy of the debug key the first APKs were signed with, so those installs update in place. **Back up both files.** If you lose them, future APKs can't update existing installs; you would have to uninstall, which wipes app data (use Backup & sync first). Bump `versionCode` in `app/build.gradle.kts` for each APK you hand out.

```bash
./gradlew :app:assembleRelease   # small, optimized APK at app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk   # or open the APK on the phone
```

## Layout

```
core/   Pure Kotlin/JVM: Soulseek protocol client + audio filter/sort logic (unit tested)
app/    Android app: Jetpack Compose UI, DownloadManager, DataStore settings, foreground service
```

## Build

You need JDK 17+ and the Android SDK (platform 37.2). Point to the SDK with `ANDROID_HOME` or in `local.properties`.

```bash
./gradlew :core:test          # protocol + filter tests (no Android SDK needed)
./gradlew :app:assembleDebug  # APK at app/build/outputs/apk/debug/
```

## How the network part works

- `SoulseekClient` logs in to `server.slsknet.org:2242`, listens on a port, and sends searches.
- Peers reach the client in one of two ways:
  - **directly**, by connecting to our listening port;
  - **indirectly**: the server relays a `ConnectToPeer` message, and we dial out with `PierceFireWall`.
  Mobile networks usually block incoming connections, so most transfers use the indirect route.
- A download follows these steps:
  1. `QueueUpload` to the peer.
  2. The peer sends `TransferRequest` when it is ready.
  3. We reply with `TransferResponse`.
  4. The peer opens a file connection.
  5. We send the start offset, and the bytes stream in.

## Limitations

- The client does not share files. Some users refuse downloads from people who share nothing.
- If both sides block incoming connections, no transfer is possible. The UI reports this case.
- Not implemented yet: chat, rooms, wishlists, upload speed limits.
- Some users turn off browsing, or answer slowly. The browser then shows an error with a Retry button.
- The password is kept in app-private DataStore. It is not encrypted.
- The signing key uses the well-known debug password `android`. That's fine for personal sideloading. If you ever publish the app, move to a strong key, using Backup & sync to carry your data across.
