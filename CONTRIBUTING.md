# Contributing to DroidFlyer

## Set up your development environment

1. Install JDK 21 and Android SDK Platform 37. Set `JAVA_HOME` to the JDK and `ANDROID_HOME` to the Android SDK directory.
2. Fork `bitflyer-tools/DroidFlyer`, clone your fork, and create a branch from `master`.
3. Open the repository root in Android Studio or run the checked-in Gradle wrapper from the repository root.

To build a debug APK, run `./gradlew assembleDebug`. The APK is written to `app/build/outputs/apk/debug/`.

## Run the checks

Run the same build and test tasks used by [CircleCI](.circleci/config.yml) before opening a pull request:

```sh
./gradlew assembleDebug assembleDebugUnitTest
./gradlew jacoco
python3 scripts/ci/report-coverage.py app/build/reports/jacoco/jacoco/jacoco.xml
```

The `jacoco` task runs the debug unit tests and generates coverage reports. `scripts/ci/report-coverage.py` then enforces the same 87% line coverage threshold CircleCI requires, so a report that falls short exits with a non-zero status locally too.

## Open a pull request

Push your branch to your fork and open a pull request against `bitflyer-tools/DroidFlyer:master`. Describe what changed, how you verified it, and any checks you could not run. Follow the [Code of Conduct](CODE_OF_CONDUCT.md) when participating.

## Publish to Google Play

Create a release tag that matches `versionName` in `app/build.gradle`, with a `v` prefix (for example, `v1.2.3`). CircleCI checks the version before building a tagged release and holds deployment at `approve-play-release` after tests pass.
At `approve-play-release`, verify the applicable foreground service declarations in Play Console
under **App content** before allowing deployment:

- For background price alerts, verify that the `specialUse` declaration is complete.
- For background order monitoring, verify that the `dataSync` declaration records the use case,
  describes how DroidFlyer monitors order events to deliver background notifications, and explains
  the impact on users if monitoring is delayed or interrupted. Verify that the declaration links
  to a working demo video showing a user tapping **Start order monitoring** in **Setting**, moving
  DroidFlyer to the background, and receiving an order-fill notification.

Leave the job on hold until all applicable checks are complete. See the
[Google Play foreground service requirements](https://support.google.com/googleplay/android-developer/answer/13392821?hl=en).
