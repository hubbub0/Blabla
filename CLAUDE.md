# BlaBla (Android) notes for Claude

Tyler's floating voice recorder: talk over any app, it transcribes (ElevenLabs Scribe, or Parakeet/Whisper on the phone)
and sends the note where he says. Native Kotlin, package com.hubbub0.blabla, Android 11+, arm64. Design notes in docs/.
Never use em dashes in anything written for Tyler. Tag claims [Certain], [Likely] or [Guessing] in reports to him.

## Building
The cloud workspace has no Android SDK, so the APK builds on GitHub Actions (`.github/workflows/build.yml`): unit tests,
then the APK. A green run on main replaces the `latest` release, which is where Tyler installs from.
The repo is public, so the signing key is NEVER committed (`signing/` and `*.jks` are ignored). CI writes it from the
`BLABLA_KEYSTORE_B64` and `BLABLA_KEYSTORE_PASSWORD` secrets; without them the build uses a debug key and publishes nothing,
because a differently signed APK will not install over the BlaBla on his phone.

## Plans
The overhaul screens and phased plan: https://claude.ai/artifact/L5guAL775XhkN4Uojph5QC (proposal) and
https://claude.ai/artifact/LsE8TYXHer96ipePPwJfct (screens). Hubbub project id: blabla.
