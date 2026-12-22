#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "$0")"

export ANDROID_HOME="${ANDROID_HOME:-$HOME/.local/share/outio-android/sdk}"
export JAVA_HOME="${JAVA_HOME:-$HOME/.local/share/outio-android/jdk}"
export PATH="$JAVA_HOME/bin:$PATH"
signing_dir="${OUTIO_SIGNING_DIR:-$HOME/.local/share/outio-android/signing}"
build_tools="$ANDROID_HOME/build-tools/36.0.0"

for signing_file in app-signing.p12 app-signing.pass play-upload.p12 play-upload.pass; do
    if [[ ! -r "$signing_dir/$signing_file" ]]; then
        printf 'Missing Outio signing material at %s\n' "$signing_dir/$signing_file" >&2
        exit 1
    fi
done

./gradlew :app:assembleRelease :app:bundleRelease

mkdir -p dist
staging=$(mktemp -d dist/.outio.XXXXXX)
clean_staging() {
    rm -f -- "$staging/aligned.apk" "$staging/outio.apk" "$staging/outio.aab"
    rmdir -- "$staging"
}
trap clean_staging EXIT

"$build_tools/zipalign" -P 16 -f 4 \
    app/build/outputs/apk/release/app-release-unsigned.apk "$staging/aligned.apk"
"$build_tools/apksigner" sign --v4-signing-enabled false \
    --ks "$signing_dir/app-signing.p12" --ks-key-alias outio-app \
    --ks-pass "file:$signing_dir/app-signing.pass" \
    --out "$staging/outio.apk" "$staging/aligned.apk"

"$JAVA_HOME/bin/jarsigner" -keystore "$signing_dir/play-upload.p12" \
    -storepass:file "$signing_dir/play-upload.pass" -signedjar "$staging/outio.aab" \
    app/build/outputs/bundle/release/app-release.aab outio-upload

"$build_tools/apksigner" verify "$staging/outio.apk"
"$build_tools/zipalign" -c -P 16 4 "$staging/outio.apk"
"$JAVA_HOME/bin/jarsigner" -verify "$staging/outio.aab"

mv -- "$staging/outio.apk" dist/outio.apk
mv -- "$staging/outio.aab" dist/outio.aab
printf 'Signed release files written to dist/outio.apk and dist/outio.aab\n'
