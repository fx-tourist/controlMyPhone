# Third-party dependencies

## Dependencies

Dependency declarations are in `android/gradle/libs.versions.toml`, `android/app/build.gradle.kts` and `server/requirements.txt`. Third-party dependencies retain their respective licenses. This document does not relicense those dependencies or the project's own code.

This source publication does not bundle a Gradle distribution, Gradle Wrapper, dependency packages or APKs. Users install build tools and dependencies separately.

## scrcpy-derived capture support

The Android system-server DisplayControl loading in android/app/src/main/java/com/controlMyPhone/screenshot/RootScreenshotWorker.java contains adaptations from scrcpy by Genymobile and its contributors, licensed under Apache License 2.0. The corresponding [license](android/app/src/main/assets/licenses/scrcpy-LICENSE.txt) and [notice](android/app/src/main/assets/licenses/scrcpy-NOTICE.txt) are retained. The project MIT license does not replace these upstream notices.
