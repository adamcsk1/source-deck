# SourceDeck

[![CI](https://github.com/adamcsk1/source-deck/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/adamcsk1/source-deck/actions/workflows/android.yml)

Use your **Fire TV remote** to switch an LG webOS TV to a console, Blu-ray player or other external input. Press **OK** again to return to Fire TV, even while the other input is on screen.

SourceDeck talks directly to the TV over your local network.

## Screenshot

![SourceDeck showing five external inputs on an Android TV emulator](docs/inputs.png)

## Requirements

- An Android-based Fire TV running Fire OS 6 or later, connected to the TV by HDMI
- An LG webOS TV with secure network control enabled (WebSocket port 3001)
- Both devices on the same local network
- The LG remote for first-time pairing

## Features

- Browse external inputs as cards with device icons and an active input indicator.
- Detect the Fire TV HDMI port automatically or choose it manually.
- Rename cards, change icons and hide disconnected inputs without changing the TV's settings.
- Turn off the panel while keeping the TV, audio and current input active.

## How control works

| Action | Fire TV remote |
| --- | --- |
| Switch inputs | Focus a card with the D-pad and press **OK**. |
| Return to Fire TV | Release **OK**, then press it again when you're ready. **Return to Fire TV** already has focus. |
| Stay on the other input | Press **Back** or choose **Cancel** to dismiss the return dialog. |
| Listen with the screen off | Choose **Screen Off**. Release **OK** and press it again to wake the panel. **Screen On** is the only button. |

One-press return depends on Fire OS keeping SourceDeck active and receiving button presses. Try it after a few minutes on another input. If Fire TV sleeps or the app loses focus, select its HDMI port with the LG remote. The return dialog closes when SourceDeck detects that you switched away and back. While the dialog is open, SourceDeck listens for webOS updates and checks the active input every five seconds in case an update goes missing. The check never switches inputs.

## Install on Fire TV

[Download the debug APK](https://github.com/adamcsk1/source-deck/releases/download/snapshot/source-deck-debug.apk) or [build it locally](#build). The [development snapshot](https://github.com/adamcsk1/source-deck/releases/tag/snapshot) is replaced when the current `main` commit passes all checks after a push or merge.

Download the [SHA-256 checksum](https://github.com/adamcsk1/source-deck/releases/download/snapshot/source-deck-debug.apk.sha256) from the same snapshot. In PowerShell, compare `(Get-FileHash .\source-deck-debug.apk).Hash` with the hash in that file. On Linux, run `sha256sum -c source-deck-debug.apk.sha256` in the download folder.

**Updating an existing installation?** Android requires a signature even for debug builds. GitHub runners use temporary debug keys, so a snapshot may not install over a local build or another snapshot. If you see `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, use a build signed with the original key to keep your data. **Uninstalling SourceDeck erases the TV pairing, return port and card customizations.**

### Wireless installation with ADB

1. Connect your computer and Fire TV to the same trusted network. Install [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools) and make sure `adb` is on your `PATH`.
2. On Fire TV, open **Settings > My Fire TV > About > Network**. Note the **Fire TV** IP address, not the LG TV's. If **Developer Options** is hidden, go back to **About**, highlight the device name and press **OK** seven times.
3. Under **My Fire TV > Developer Options**, turn on **ADB Debugging**. Open a terminal in the folder containing the APK. Replace `FIRE_TV_IP` in each command with the address you noted.

   ```sh
   adb connect FIRE_TV_IP:5555
   ```

4. Approve the prompt on Fire TV only for your computer. It may say **Allow USB debugging?** even over Wi-Fi. Check the connection:

   ```sh
   adb devices -l
   ```

5. Continue only if `FIRE_TV_IP:5555` shows `device` and the model matches your Fire TV. If it shows `unauthorized` or `offline`, check the prompt and reconnect before installing.

   ```sh
   adb -s FIRE_TV_IP:5555 install -r source-deck-debug.apk
   adb disconnect FIRE_TV_IP:5555
   ```

6. Turn off **ADB Debugging** when finished. If the install reported `Success`, open SourceDeck from **Apps** or **Settings > Applications > Manage Installed Applications > SourceDeck > Launch application**.

## Setup

1. Open SourceDeck while the TV is showing the Fire TV input.
2. On Android 17 or later, select **Allow access** and grant **Nearby devices**. If you previously denied access, use **App settings**.
3. Enter the private IPv4 address of the **LG TV** and select **Connect**.
4. [Verify the TV certificate](#security) independently. Select **Fingerprint matches** only if every digit matches.
5. Approve the prompt on the TV with the LG remote. If no prompt appears, check that mobile TV control is enabled on the LG TV.
6. Check **Settings > Fire TV input**. If webOS couldn't identify the port, select it manually.

Use **Settings > Source names & icons** to customize cards on this Fire TV. Select **Refresh sources** after changing cables or renaming an input on the TV. SourceDeck lists external inputs, not installed apps.

## Troubleshooting

<details>
<summary>The TV disconnected or the return button reappeared</summary>

If a paired TV is unreachable, SourceDeck retries after 1, 2 and 4 seconds. It then counts down 10 seconds between attempts while **Can’t connect** is visible. Select **Try again** to reconnect immediately. Pairing and certificate errors need your attention.

For **Return to Fire TV** or **Screen On**, press **OK** as soon as the button appears. Once the TV accepts registration, SourceDeck can return or wake the screen without waiting for the input list. Command retries stop 48 seconds after your press, including time spent reconnecting. After a timeout, a fresh **OK** replaces the previous request. SourceDeck never repeats a switch away or Screen Off on reconnect.

SourceDeck waits up to eight seconds for a fresh input list before consulting the last known mapping. A late list can bring the return button back if you're still on another input. If cards are missing, choose **Refresh sources**.

When Android restores the app, SourceDeck checks the TV identity and rechecks recent input changes when a missing list arrives. Both recovery actions require a fresh **OK**. Return also requires the same Fire TV HDMI port.

</details>

<details>
<summary>The panel won't wake or the TV denies screen control</summary>

Use the LG remote to wake the panel. If permissions changed after an upgrade, choose **Settings > Pair again**.

Use **Restore screen control** if two wake attempts fail or time out, or if SourceDeck cannot reconnect or pair. **Back** during renewal returns to that screen. After approving a prompt on the same TV, press **OK** again to wake it. A replacement certificate never inherits a wake request.

</details>

<details>
<summary>Settings could not be saved or another window changed them</summary>

SourceDeck saves the pairing and return port before switching away or turning off the panel. If saving fails, choose **Retry save** or **Discard unsaved changes** to reload saved settings, even while disconnected. Failed card edits do not block TV control.

If prompted, choose **Reload settings**. Card edits and permission renewals on the same TV preserve recovery. Changing the return port cancels **Return to Fire TV** but keeps **Screen On** available.

</details>

## Build

Use JDK 25 and the Android SDK with platform `android-37.0`. Set `JAVA_HOME` and `ANDROID_HOME`, then run:

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:lintDebug :app:testDebugUnitTest :app:verifyUnitCoverage
.\gradlew.bat :app:assembleRelease
```

On Linux or macOS, use `./gradlew`. The debug APK is `app/build/outputs/apk/debug/source-deck-debug.apk`. Run the [wireless installation commands](#wireless-installation-with-adb) from that directory.

GitHub Actions runs lint, JVM tests, both APK builds and Android TV instrumentation. JaCoCo requires at least **95% line coverage** across the controller, webOS protocol, WebSocket transport and profile encryption.

<details>
<summary>Release signing and versioning</summary>

With no signing variables set, the optimized release build produces `app/build/outputs/apk/release/source-deck-release-unsigned.apk`. For a signed `source-deck-release.apk`, supply `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` in the build environment. Partial credentials block only release builds and report the missing variable names. Keep the keystore outside this repository.

The version name defaults to `1.0.0`. Override it with `-PappVersionName=1.2.3` or `VERSION_NAME` (the Gradle property wins). The version code is the UTC build hour in `yyMMddHH` format. Builds in the same UTC hour share a version code.

</details>

<details>
<summary>Android TV tests and local reports</summary>

To run the remote and Android Keystore tests locally, start a disposable Android TV emulator and run `.\gradlew.bat :app:connectedDebugAndroidTest` with only that emulator connected. The tests use a simulated TV and an isolated encrypted profile. The local reports are:

- `app/build/reports/lint-results-debug.html`
- `app/build/reports/tests/testDebugUnitTest/index.html`
- `app/build/reports/jacoco/unitCoverage/html/index.html`
- `app/build/reports/androidTests/connected/debug/index.html`

</details>

For OpenCode agents, `/review` and `/test`, see [AGENTS.md](AGENTS.md).

## Security

SourceDeck reads the TV certificate during the first TLS handshake and stops before sending an HTTP request. It reconnects with the approved SHA-256 fingerprint before pairing.

Check the address in the LG TV's network settings. On a trusted computer with OpenSSL, use a direct cable or isolated network. In a POSIX shell, replace `192.168.1.20` with that address:

```sh
openssl s_client -connect 192.168.1.20:3001 -showcerts </dev/null 2>/dev/null | openssl x509 -noout -fingerprint -sha256
```

Compare every digit, ignoring spaces and colons. A second check over the same untrusted network cannot rule out interception.

SourceDeck encrypts the saved connection and cards with an Android Keystore key.

- **Pair again** renews permissions without changing the trusted certificate.
- **Review certificate** lets you repeat the independent check if the certificate changes. A different TV replaces the saved profile only after input discovery succeeds.
- **Forget TV** removes the local profile after confirmation, even if no HDMI inputs appear. Check the saved address first. If another window needs to wake the panel, deletion is canceled. Use **Screen On** there, then confirm **Forget TV** again.

## Artwork

The [Fire TV banner](artwork/fire-tv.png) is 1280 × 720. Fire TV can center a sideloaded app's icon on its own background instead of showing the banner. On TVs running Android 8.0 or later, SourceDeck supplies a transparent icon for that tile.

The PlayStation, Nintendo Switch, Apple TV, Amazon Fire TV and Chromecast paths are from [Simple Icons 13.21.0](https://github.com/simple-icons/simple-icons/tree/13.21.0). The Xbox path is from [11.14.0](https://github.com/simple-icons/simple-icons/tree/11.14.0). Simple Icons distributes these paths under [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/). The trademarks belong to their respective owners.

## License

SourceDeck is licensed under the [MIT License](LICENSE). See [Artwork](#artwork) for third-party icon credits and licensing.
