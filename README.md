# SeekSoul

An Android Soulseek client for audio. It searches, filters and downloads files.

- **Search** the Soulseek network. Results are split into three tabs:
  - **Music**: FLAC, MP3, AAC/M4A, OGG, Opus, WAV, AIFF, APE, WavPack, DSD, WMA.
  - **Images**: JPG, PNG, WEBP, GIF, BMP, HEIC (covers, scans, artwork). Downloaded pictures are checked to be real images before they are saved; anything else is deleted.
  - **All files**: every result, whatever its type. The tab shows a warning before first use, and asks again before each download of a file that is neither music nor a picture.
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

  Folder downloads take the music (and the pictures, if that setting is on). A single file of another type can be downloaded after a confirmation.
- **Downloads**:
  - downloads resume (a partial file is kept and the transfer restarts from where it stopped)
  - a foreground service keeps transfers running in the background
  - the queue is saved across app restarts
  - a lost connection is restored and failed downloads are tried again without you (see below)
- **Save location**: any folder you pick (Storage Access Framework). By default, music goes to `Music/SeekSoul` and pictures to `Pictures/SeekSoul`, because Android keeps pictures out of the Music folder. Pick a folder to keep covers next to the music. You can choose to make one subfolder per album; disc and scan folders are then kept inside it (`Album/CD1`, `Album/Scans`), and a whole folder downloaded with its subfolders keeps its layout.
- **Theme**: System, Light or Dark. Material You dynamic color on Android 12+.

## Downloads: pause, order, limits

- **Pause / resume**: ⏸ on a download keeps what was received; ▶ continues from there. Pausing gives up your
  place in the uploader's queue, so a resumed download may wait again. **Pause all / Resume all** are at the top.
- **Order**: the "In progress" list is the queue. Use ⋮ → Move to top / up / down / to bottom.
- **Downloads at once** (Settings → Downloads): ∞ (default) asks every user right away, which is usually fastest
  on Soulseek. With a limit (1, 2, 3 or 5), waiting downloads start in list order. A download waiting in a user's
  queue counts toward the limit.

## Downloads: lost connections and retries

- **Reconnect**: when the connection to the server drops, SeekSoul logs in again by itself. It waits about 2 seconds, then
  about twice as long after each failed try, up to about 5 minutes, and waits for a network when the phone has none.
  A file that is already coming in keeps coming in meanwhile: it travels straight from the other user, not through the
  server. Downloads that had not started yet go back to waiting and continue after the login. It does not retry after a
  wrong password, after the account signed in from another client, or after **Disconnect** / **Stop** in Settings →
  Soulseek account; those also stop running transfers, which keep what they received and continue later.
- **Retry**: a download that fails for a reason that can pass (the user is offline, the connection dropped, the
  transfer never started, the user's client reported a failed upload, or it refused because of a file or size limit or because it is shutting down)
  is tried again after 1, 5, 15, 30, 60 and 120 minutes. The list shows the time of the next try. After the last
  try it stays failed until you tap retry. Other failures are not retried: any other refusal (for example *Banned*
  or *File not shared.*), a picture that is not a real image, a file that can't be saved, or not enough free space.
- **Waiting in a user's queue**: every 5 minutes SeekSoul asks for the place of each queued download. A download
  that gets no answer within 30 seconds is requested again, because a client that restarted has lost its queue.
- **Free space**: before a transfer starts, SeekSoul checks that the file fits next to the transfers already
  running. If not, it refuses the transfer and the download fails with the amount that is missing.
- **Background limit**: Android limits how long downloads may run in the background. When it stops them, a
  notification says so; opening the app starts them again.

## FLAC checks

With **Check FLAC files** on (the default), every downloaded `.flac` is decoded once in the background:

- **Integrity**: every frame's checksums, the MD5 signature of the audio (when the encoder stored one) and the
  length in the header. Results: *Verified*, *Damaged at m:ss*, *Incomplete: audio ends at m:ss of m:ss*, or
  *Not a real FLAC file*. A damaged file is still saved; try another user's copy.
- **Fake FLAC (lossy source)**: lossy encoders cut the highest frequencies, near 16 kHz for 128 kbps MP3 and
  19–20 kHz for 256–320 kbps. A FLAC whose sound stops at a sharp cliff below 20 kHz was almost certainly
  converted from such a file, and gets a warning with the cut-off frequency. Hi-res files with nothing above
  ~22 kHz are flagged as upsampled. This is a heuristic: a 320 kbps source (cut ≈ 20 kHz) can't be told apart
  from a real CD, and a few genuine masters are filtered.

Use ⋮ → **Check file** to check an older download again. The decoder lives in `core/…/flac/` and is tested
against real libFLAC output (`core/src/test/resources/flac/`, made with Android's encoder by
`FlacFixtureGenerator`).

## Album art

- **Downloaded files** show the cover embedded in the file (MP3 ID3, FLAC picture block, M4A), read on the phone.
- **No embedded cover, and search results:** the artist and album are taken from the file's tags or guessed from the folder path. SeekSoul then looks them up on [MusicBrainz](https://musicbrainz.org) and shows the [Cover Art Archive](https://coverartarchive.org) front cover. Turn this off in Settings → Album art; it sends artist and album names to musicbrainz.org.
- Nothing is downloaded from other Soulseek users for artwork.
- Images are size-capped, decoded only by Android's own image decoder, and cached in the app's cache folder. "Not found" results are remembered for 7 days so the app doesn't repeat lookups.
- After a reinstall or data restore, Android may stop letting the app read songs it saved earlier. The Downloads screen then offers an **Allow** button that asks for the "music and audio" permission.

## Where the app keeps data

| What | Where | Kept on update | Kept on uninstall |
|---|---|---|---|
| Settings (account, theme, folders, backup options). The password is encrypted with a key in the Android Keystore. | `/data/data/dev.seeksoul/files/datastore/settings.preferences_pb` | yes | no |
| Download list. If it can't be read at start, it is copied to `downloads.json.corrupt` and the list starts empty. | `/data/data/dev.seeksoul/files/downloads.json` | yes | no |
| Unfinished downloads (for resume) | `/data/data/dev.seeksoul/no_backup/partials/*.part` | yes | no |
| Album art cache | `/data/data/dev.seeksoul/cache/artwork/` (Android may clear it) | yes | no |
| Finished music | `Music/SeekSoul/` or the folder you picked | yes | yes |

The `/data/data/...` paths are private to the app. You can't browse them without root, but `adb shell run-as dev.seeksoul ls files` works on debug builds.

## Backup & sync (Settings → Backup & sync)

- **New file…** creates `seeksoul-backup.json` wherever you choose in the system file picker. To keep it in Google Drive, pick **Drive** in the picker's side menu (the Google Drive app must be installed). No Google sign-in or API key is needed inside SeekSoul, because the Drive app uploads the file for you.
- **Use existing…** picks a backup file that already exists, for example one in Drive from another phone. The app then asks whether to **Restore** it or to **Replace** its content with this device's data; until you choose, the file is left as it is.
- **Sync now** writes the file. **Sync automatically** writes it about 5 seconds after any change.
- **Restore from file…** replaces your settings with the ones in the file and adds its downloads to your list; nothing is removed. Afterwards, the restored file becomes the sync target, unless it is read-only: then the message says where backups go.
- **Include password** is off by default because the file is plain JSON. Without it, restoring another account logs the current one out and asks you to type the password.
- The download folder you picked is restored only if this phone still has access to it. On a new phone, pick it again.

Android's own backup is also enabled. If backup to your Google account is turned on in the phone's settings, Android copies the settings and download list automatically and restores them when you reinstall the app or set up a new phone.

## Updating without losing data

Android installs a new APK over the old one and keeps all app data only when:

1. the package name is the same (`dev.seeksoul`),
2. the new APK's signature is trusted by the installed one, and
3. the new `versionCode` is not lower than the installed one.

### Signing and key rotation

The first APKs were signed with a debug key (`keystore/seeksoul.jks`, password `android`). Builds now use
**APK Signature Scheme v3 key rotation**: Gradle signs with the old key, then the `rotateSign<Variant>` task re-signs the
APK so that it carries a proof (`keystore/lineage.bin`) that the old key hands over to a strong new key
(`keystore/seeksoul-release.jks`, RSA-4096, random password). Android 9+ accepts the result as an update to installs signed
with either key, so old installs update in place and keep their data. Newer installs only trust APKs signed by the new key.

All of this is set in `keystore.properties` (git-ignored):

```properties
storeFile=keystore/seeksoul.jks              # original key
storePassword=… / keyAlias=… / keyPassword=…
rotatedStoreFile=keystore/seeksoul-release.jks
rotatedStorePassword=… / rotatedKeyAlias=… / rotatedKeyPassword=…
lineageFile=keystore/lineage.bin
```

**Back up `keystore.properties` and the whole `keystore/` folder** (for example in a password manager). If you lose
the new key, future APKs can't update existing installs; you would have to uninstall, which wipes app data (use Backup &
sync first). Without `keystore.properties` the build falls back to the SDK debug key, which is fine for CI and testing only.

Bump `versionCode` and `versionName` in `app/build.gradle.kts` for each APK you hand out.

```bash
./gradlew :app:assembleRelease   # optimized, rotation-signed APK at app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk   # or open the APK on the phone
```

### Releases and the in-app update check

Settings → **Updates** checks the latest [GitHub release](https://github.com/blindNav/seek-soul/releases) once a day
(or when you tap **Check for updates**) and offers to download the new APK. It reads `https://api.github.com/repos/<repo>/releases/latest`;
the repo is `blindNav/seek-soul` unless you build with `-PupdateRepo=owner/name`. Nothing else is sent.

To publish a release:

1. One time: store the signing keys as the repository secret `SIGNING_BUNDLE`. Run
   `scripts/make-signing-secret.sh --file`, paste the whole content of `keystore/signing-bundle.txt` into
   Settings → Secrets and variables → Actions → **New repository secret** (name `SIGNING_BUNDLE`), then delete the
   file. With the GitHub CLI, `scripts/make-signing-secret.sh --gh` does it in one step. Anyone with that secret can
   sign APKs as SeekSoul.
2. Bump `versionName`/`versionCode`, commit, then tag and push: `git tag v0.7.0 && git push origin v0.7.0`.
3. `.github/workflows/release.yml` checks that the tag matches `versionName`, runs the tests, builds and verifies the
   signed APK, and creates the release with `seeksoul-<version>.apk` and its SHA-256.

## Layout

```
core/                    Pure Kotlin/JVM: Soulseek protocol client + filter/sort/share-list logic
core/src/testFixtures/   FakeNetwork / FakePeer: an in-process Soulseek server and peers for tests
app/                     Android app: Jetpack Compose UI, DownloadManager, DataStore settings, foreground service
app/src/androidTest/     Device tests (DownloadManager against the fake network, encryption, UI smoke tests)
.github/workflows/       CI (tests + APK + emulator tests) and tag-triggered releases
```

## Build

You need JDK 17+ and the Android SDK (platform 37.2). Point to the SDK with `ANDROID_HOME` or in `local.properties`.

```bash
./gradlew :core:test                      # protocol, filter and end-to-end client tests (no device needed)
./gradlew :app:testDebugUnitTest          # app logic that needs no device
./gradlew :app:lintDebug                  # Android lint; CI fails on lint errors
./gradlew :app:assembleDebug              # APK at app/build/outputs/apk/debug/
./gradlew :app:connectedDebugAndroidTest  # device tests on a running emulator or phone
scripts/device-test.sh                    # device tests on a light, headless test emulator (see below)
```

`scripts/device-test.sh` creates (once) and boots an emulator called `seeksoul_test` built for tests: 720×1280,
2 cores, no window, audio, camera or extra sensors. It boots from a saved snapshot in a few seconds after the first
run and is shut down again when the tests finish (`--keep` leaves it running). It uses `$ANDROID_SERIAL`, a running
`seeksoul_test`, or a connected phone or other `seeksoul…` emulator first; other projects' emulators are never used,
and `--light` always uses the test emulator. Pass test classes to run only those (`scripts/device-test.sh
NavigationTest`), `--window` to watch it and `--recreate` to rebuild it.

Memory: the emulator takes about 3.9 GB and the Gradle daemon about 1 GB. The script checks free memory before it
starts and refuses (listing the biggest processes) if that wouldn't fit with 2 GB to spare; during the run it stops
the tests and its emulator if free memory falls below 768 MB, and it prints the lowest free memory it saw.
`gradle.properties` stops idle Gradle daemons after 15 minutes and compiles Kotlin inside the Gradle daemon, so no
separate Kotlin daemon stays in memory. See `scripts/device-test.sh --help` for the settings you can override.

The end-to-end tests run the real client against `FakeNetwork`, a fake Soulseek server with fake peers on
127.0.0.1. They cover login, a lost server connection and the reconnect loop, search, direct and firewalled
transfers, resume, denied uploads and browsing, without touching the real network. `LiveSmokeTest` talks to the real
server only when `SLSK_USER` and `SLSK_PASS` are set.

The device tests leave the app installed (`android.injected.androidTest.leaveApksInstalledAfterRun` in
`gradle.properties`); AGP would otherwise uninstall it, and its data, after the run.

## Diagnostics

Settings → Help → **Diagnostics** shows the connection state, the server in use, network counters (searches, peer
connections, failed dials, …), download totals and the recent log. **Copy report** copies all of it, without the
password, for a bug report. Under **Advanced: server** you can point the app at another server (`host:port`) and go back with
**Use official server**.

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
- The encrypted password can only be read on the device that saved it. After a restore onto another phone (Android
  backup, or a backup file without **Include password**) you type it again.
- Key rotation needs Android 9+, which is below the app's minimum (Android 10), so every supported phone accepts it.
