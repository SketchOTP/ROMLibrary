# ROM Shelf for Android

ROM Shelf organizes your own GBA library, cover art, battery saves and Kirin games. The Android library works without an account or a desktop companion. The app contains no games.

## Set up your library

1. In Settings, grant access to your ROM and shared save folders. In Pizza Boy, choose the same battery-save folder. Pizza Boy manages its private save states.
2. Under **+**, select local GBA games and any matching battery saves. Review the import and destination before confirming. Exact-content duplicates are identified without removing your source files.
3. For RPG Maker games, register the extracted game with Kirin. ROM Shelf reads Kirin’s shared library where Android storage access permits it. Tap a game card to launch it in the corresponding emulator.
4. In Settings, select a box-art folder. Artwork files named for a game can match automatically when the name is unique. Long-press a case to attach a different cover. GBA covers can also use the Libretro catalog, and games without a match show a title jacket.

On refresh, ROM Shelf scans saves before showing the library and gives available covers time to load. With shared-storage access, it can check a readable `save` or `saves` folder beside a standard `game`, `games` or `roms` folder. Choose the shared save folder explicitly to import or restore a save. Close the emulator before replacing a save so it cannot write to the same file at the same time.

## Optional desktop companion

The companion supports a fixed Codex CLI adapter using the CLI’s own sign-in and a configurable HTTPS API-key profile for compatible APIs. See [companion setup](companion/README.md). Credentials stay on the desktop. The Android **Settings → Configuration** screen can import a credential-free status report. The phone displays the last imported check.

## Build and test

Use JDK 17 and Android SDK Platform 36. From this directory, run:

```sh
bash gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug
```

The debug APK is in `app/build/outputs/apk/debug/`. For companion checks, run `python3 -m unittest discover -v` from `companion/`.

## Publisher updates

A publisher listing identifies a release. An installation manifest also needs verified payload hashes, the exact eligible predecessor, and save compatibility. Missing or mismatched evidence leaves the current installation in place.
