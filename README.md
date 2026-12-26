# transfuse <picture><source srcset=".github/logo-dark.svg" media="(prefers-color-scheme: dark)"><source srcset=".github/logo-light.svg" media="(prefers-color-scheme: light)"><img src=".github/logo-dark.svg" width="32" height="32" align="absmiddle" alt=""></picture>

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

download the [latest apk](https://github.com/hyperpuncher/transfuse/releases/latest/download/transfuse-arm64-v8a.apk) and install it

> requires android 9+

## features

- **sources**: github, gitlab, forgejo / codeberg, and f-droid
- **automatic apk selection**: picks the right build for your device automatically, with optional per-app filters
- **silent background updates**: keeps installed apps up to date automatically with no root, no shizuku, and no notifications
- **device sync**: syncs your app list across devices through a private github gist, or export and import [transfuse.json](schema.json) locally
- **android tv**: switches to a dark remote-friendly layout on tv

## build

requires `blood 0.0.23`, android sdk, android ndk, and jdk 21+:

```sh
blood test core
./scripts/build-apk.sh
adb install -r build/transfuse.apk
```
