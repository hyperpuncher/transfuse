set shell := ["bash", "-euo", "pipefail", "-c"]

adb_tids := "adb devices -l | rg -o 'transport_id:([0-9]+)' -r '$1' || true"

[default]
@list:
	just --list --unsorted

# type-check workspace
check:
	blood check

# run core tests
test *args='core':
	blood test {{ args }}

# build debug-signed apk into build/transfuse.apk
build:
	./scripts/build-apk.sh

# build release-signed apk with local keystore
build-release version_code version_name='dev':
	ANDROID_KEYSTORE_PATH="$HOME/.config/transfuse/release.p12" \
	ANDROID_KEYSTORE_PASSWORD="$(cat "$HOME/.config/transfuse/release.pass")" \
	VERSION_CODE={{ version_code }} \
	VERSION_NAME={{ version_name }} \
	./scripts/build-apk.sh

# install apk on all connected adb devices
install apk='build/transfuse.apk':
	tids="$({{ adb_tids }})"; \
	test -n "$tids" || { echo "error: no adb devices connected" >&2; exit 1; }; \
	for tid in $tids; do adb -t "$tid" install -r "{{ apk }}"; done

# restart app on all connected adb devices
launch:
	tids="$({{ adb_tids }})"; \
	test -n "$tids" || { echo "error: no adb devices connected" >&2; exit 1; }; \
	for tid in $tids; do adb -t "$tid" shell am force-stop dev.transfuse.app; adb -t "$tid" shell am start -n dev.transfuse.app/.MainActivity >/dev/null; done

# refresh readme screenshots from connected phone
screenshots tid='':
	./scripts/update-screenshots.sh {{ tid }}

# remove build output
clean:
	test -d build && trash build || true
