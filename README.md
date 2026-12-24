# <img src=".github/logo.svg" width="32" height="32" align="absmiddle" alt="" /> transfuse

lightweight android app updater for git repositories and f-droid

<div>
	<picture>
		<source srcset=".github/screenshots/apps-dark.webp" media="(prefers-color-scheme: dark)">
		<source srcset=".github/screenshots/apps-light.webp" media="(prefers-color-scheme: light)">
		<img src=".github/screenshots/apps-dark.webp" alt="transfuse apps" width="280">
	</picture>
	<picture>
		<source srcset=".github/screenshots/settings-dark.webp" media="(prefers-color-scheme: dark)">
		<source srcset=".github/screenshots/settings-light.webp" media="(prefers-color-scheme: light)">
		<img src=".github/screenshots/settings-dark.webp" alt="transfuse settings" width="280">
	</picture>
</div>

## built with

- [blood](https://github.com/anomalyco/blood)
- java

## install

download `transfuse-arm64-v8a.apk` from [releases](https://github.com/hyperpuncher/transfuse/releases/latest) and sideload it (Android 9+, arm64-v8a).

## features

- **providers**: github, gitlab, forgejo / codeberg, f-droid
- **smart apk filter**: prefers `arm64-v8a` > `universal` > `armeabi-v7a`, rejects `x86`/`x86_64`/`mips`, skips legacy splits and wrong form factors, supports per-app regex overrides
- **silent auto-updates**: background `JobScheduler` checks using `PackageInstaller` (no root, no shizuku, no notifications)
- **sync**: flat `transfuse.json` ([schema](schema.json)) with private github gist LWW sync and local json export/import
- **android tv**: automatic 10-foot dark d-pad UI

## build

requires `blood 0.0.22`, android sdk, android ndk, and jdk 21+:

```sh
blood test core
./scripts/build-apk.sh
adb install -r build/transfuse.apk
```
