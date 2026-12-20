# SourceDeck project instructions

## Where to start

Production Kotlin lives in `app/src/main/kotlin/com/adamcsk1/sourcedeck/`.
Follow the same package under `app/src/test/kotlin/` and `app/src/androidTest/kotlin/`.

| Change | Entry points | Tests |
| --- | --- | --- |
| Input cards, HDMI detection and icons | `control/Inputs.kt`, `ui/Sources.kt`, `ui/Settings.kt` | `InputTest`, `RemoteFlowTest` |
| D-pad focus, dialogs and fresh OK | `control/Remote.kt`, `ui/SourceDeck.kt` | `RemoteTest`, `RemoteFlowTest` |
| Switching, reconnects and task restoration | `control/Deck.kt`, `control/Recovery.kt`, `MainActivity.kt` | `DeckTest`, `RemoteFlowTest` |
| Pairing and webOS messages | `control/WebOs.kt`, `network/WebOsSocket.kt`, `network/WebSocketTls.kt` | `WebOsTest`, `WebOsSocketTest` |
| Shared sessions and encrypted storage | `control/Profile.kt`, `data/LocalProfile.kt`, `data/ProfileCipher.kt` | `DeckTest`, `ProfileCipherTest`, `LocalProfileTest` |

Keep decisions in the controller. Compose renders state and handles focus. `DeckModel`
connects the controller to Android's saved state, clock, storage and transport.
On API 37+, check local network permission before constructing the model or opening a socket.

## Behavior to preserve

- Show external inputs, not apps. Detect the Fire TV HDMI port only from an unambiguous match. Keep manual selection and local card overrides.
- An OK held across a dialog change must not activate the next action. Return can be canceled. Screen Off keeps power, audio and input active; its dialog offers only focused **Screen On**.
- Persist the paired identity, credential and return port before leaving Fire TV or blanking the panel. A failed cosmetic edit must not block control.
- Authenticate before recovery, independently of discovery. Only a fresh Return or Screen On request can retry across disconnects, within one 48-second window. Task restoration restores the choice, never the command.
- Use pinned WSS on port 3001. A probe stops during TLS before HTTP. Verify a new leaf fingerprint independently; permission renewal retains the pin. Never log client keys, profile data or real network identifiers.

## Verification

Use JDK 25, Android SDK 37 and the checked-in wrapper. On Linux and macOS replace
`.\gradlew.bat` with `./gradlew`. Run the checks relevant to the change:

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "*DeckTest"
.\gradlew.bat :app:testDebugUnitTest :app:verifyUnitCoverage :app:lintDebug
.\gradlew.bat :app:assembleDebug :app:assembleRelease
```

Run the full JVM suite before judging coverage. `app/build.gradle.kts` requires at
least 95% **line** coverage across `control`, `network` and `ProfileCipher`. Keep
Android lint free of warnings and errors. See the [README](../README.md)
for reports and signing.

For `:app:connectedDebugAndroidTest`, first verify that the only attached device
is a disposable Android TV emulator. CI uses API 30, x86 and a 2 GB data partition
to fit the runner. The tests simulate webOS; they cannot establish real Fire OS
key delivery after idle or LG panel and audio behavior.
