#!/bin/sh
set -eu
sdk=${1:?Give the path of the reconstruct checkout}/sdk
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
diff -ru "$sdk/android/src" "$root/android/reconstruct/src"
diff -u "$sdk/android/build.gradle.kts" "$root/android/reconstruct/build.gradle.kts"
diff -u "$sdk/web/viewer.ts" "$root/web/src/survey-viewer.ts"
diff -u "$sdk/v1/protocol.go" "$root/server/reconstructv1/protocol.go"
