# SourceDeck

SourceDeck is a Fire TV remote interface for switching external inputs on an LG webOS TV. It talks directly to the TV over your local network.

![SourceDeck showing five external inputs on an Android TV emulator](docs/inputs.png)

## Set up the TV

Use an Android-based Fire TV running Fire OS 6 or later and an LG webOS TV with secure network control (WebSocket port 3001). Connect the Fire TV to an HDMI port and put both devices on the same local network.

1. Open SourceDeck on the Fire TV. On Android 17 or later, select **Allow access** and grant **Nearby devices** so SourceDeck can reach the TV. If you previously denied access, use **App settings** to grant it. Enter the LG TV's private IPv4 address and select **Connect**.
2. Compare the SHA-256 fingerprint with the certificate obtained independently from the TV (see below). Select **Fingerprint matches** only if all digits match.
3. Approve the connection prompt on the LG TV with the LG remote. If the prompt doesn't appear, check that mobile TV control is enabled on the TV.
4. Check **Settings > Fire TV input**. SourceDeck remembers the initial HDMI port on first setup. If webOS doesn't report it, select the Fire TV port manually.

On a trusted computer with OpenSSL, use a trusted connection to the TV, preferably a direct cable or isolated network. Verify the address in the TV's network settings. Replace `192.168.1.20` in this example with that address:

```sh
openssl s_client -connect 192.168.1.20:3001 -showcerts </dev/null 2>/dev/null | openssl x509 -noout -fingerprint -sha256
```

Compare the digits, ignoring spaces and colons. A second check over the same untrusted network cannot rule out interception. SourceDeck stops the initial TLS handshake after reading the certificate, before sending an HTTP request. It reconnects with the approved fingerprint before pairing.

SourceDeck lists external inputs reported by webOS, not installed apps. Use **Settings > Source names & icons** to override a card on the Fire TV without renaming the input on the LG TV. Use **Refresh sources** after changing cables or renaming an input on the TV.

## Switch and return

- Use the D-pad to focus a card and press **OK** to switch.
- Release the button. When you want to return, press **OK** once more on the **Fire TV remote**. The return button has focus even when you can't see it.
- **Back** or **Cancel** dismisses the return dialog without sending another switch request. Switching back with the LG remote also dismisses it when webOS reports the change. After a reconnect, SourceDeck waits up to eight seconds for the input list before checking the last known mapping. If a late list shows that you're still on another input, the return button reappears. You can press **OK** as soon as the button is available.
- Choose **Screen Off** to blank the LG panel while keeping the TV, audio and current input active. Release **OK** and press it again to wake the panel. **Screen On** is the only button in this dialog. If your TV denies screen control after an upgrade, select **Settings > Pair again**.
- If pairing fails, the certificate changes, reconnect attempts run out, or two wake requests fail or time out, use the LG remote to wake the panel. **Restore screen control** lets you repair the connection. Pressing **Back** during renewal returns to repair. After approving a pairing prompt on the same TV, press **OK** again to send a new wake request. A replacement certificate never inherits the previous TV's wake request.

When Android restores the task, SourceDeck checks that the paired TV still matches. **Return to Fire TV** also requires the same HDMI port. If the last input list was missing, SourceDeck rechecks recent input changes when the TV sends a fresh list. Both **Return to Fire TV** and **Screen On** require a new **OK** press after task restoration.

One-press return depends on Fire OS keeping the app active and delivering remote input while another HDMI input is visible. If Fire TV sleeps or the app loses focus, select its HDMI port with the LG remote. Test this on your hardware after leaving another input active for a few minutes.

After a disconnect, SourceDeck can return or wake the screen as soon as the TV accepts registration. Automatic retries stop 48 seconds after you press **OK**, including time spent reconnecting. If a command times out, a fresh **OK** replaces the previous request. SourceDeck never replays a switch away or a screen-off request on reconnect. If the TV does not send its current inputs, choose **Refresh sources** after recovery to reload the cards.

SourceDeck encrypts the saved connection and cards with an Android Keystore key. **Pair again** renews permissions without changing the trusted certificate. If the certificate changes, use **Review certificate** and repeat the independent check. Pairing a different TV replaces the saved profile only after input discovery succeeds. **Forget TV** clears the local profile after confirmation. If another SourceDeck window needs to wake the panel, any queued deletion is canceled. Use **Screen On** there, then confirm **Forget TV** again.

SourceDeck waits for the pairing and return port to be saved before switching away or turning off the screen. If the save fails, choose **Retry save** or **Discard unsaved changes** to reload the last saved settings, even if the TV disconnects. Failed card edits do not block TV control.

Card edits and key renewals in another window preserve both recovery buttons for the same trusted TV. Changing the return port cancels **Return to Fire TV** but keeps **Screen On** available. If prompted, choose **Reload settings** before continuing. **Forget TV** is also available when no HDMI inputs are reported. Check the saved address before confirming.

## Build and test

Use JDK 25 and the Android SDK with platform `android-37.0`. Set `JAVA_HOME` and `ANDROID_HOME`, then run:

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease
.\gradlew.bat :app:lintDebug :app:testDebugUnitTest :app:verifyUnitCoverage
```

On Linux or macOS, use `./gradlew` instead. The sideloadable debug APK is `app/build/outputs/apk/debug/source-deck-debug.apk`.

With no signing variables set, the optimized release build produces `app/build/outputs/apk/release/source-deck-release-unsigned.apk`. For a signed `source-deck-release.apk`, supply `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` in the build environment. Partial credentials block only release builds and report the missing variable names. Keep the keystore outside this repository.

The version name defaults to `1.0.0`. Override it with `-PappVersionName=1.2.3` or `VERSION_NAME` (the Gradle property wins). The version code is the UTC build hour in `yyMMddHH` format. Builds in the same UTC hour share a version code.

GitHub Actions runs lint, unit tests, both APK builds and Android TV instrumentation tests on pushes, pull requests and manual runs. JaCoCo requires at least 95% line coverage across the controller, webOS protocol, WebSocket transport and profile encryption.

To run the remote and Android Keystore tests locally, start a disposable Android TV emulator and run `.\gradlew.bat :app:connectedDebugAndroidTest` with only that emulator connected. The tests use a simulated TV and an isolated encrypted profile. The local reports are:

- `app/build/reports/lint-results-debug.html`
- `app/build/reports/tests/testDebugUnitTest/index.html`
- `app/build/reports/jacoco/unitCoverage/html/index.html`
- `app/build/reports/androidTests/connected/debug/index.html`

## Artwork

The [Fire TV banner](artwork/fire-tv.png) is 1280 × 720, and the [square icon](artwork/icon.png) is 512 × 512. The APK includes density-specific launcher assets and an adaptive icon.

The PlayStation, Nintendo Switch, Apple TV, Amazon Fire TV and Chromecast paths are from [Simple Icons 13.21.0](https://github.com/simple-icons/simple-icons/tree/13.21.0). The Xbox path is from [11.14.0](https://github.com/simple-icons/simple-icons/tree/11.14.0). Simple Icons distributes these paths under [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/). The trademarks belong to their respective owners.
