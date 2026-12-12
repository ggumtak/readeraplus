#!/usr/bin/env bash
# Run on Linux from the repository root. The test build and JVMs use cached dependencies only.
# No app source is patched. The tablet keeps its files between the import and restart processes.
set -euo pipefail
root=${OFFLINE_ROOT:-$(mktemp -d)}
mkdir -p "$root"
root=$(realpath "$root")
echo "Offline test data and screenshots in $root"
pkg=com/ggumtak/readeraplus
if [[ ! -s "$root/ref" ]]; then
    git archive "${OFFLINE_REF:-HEAD}" app gradle gradlew gradle.properties build.gradle.kts settings.gradle.kts | tar -x -C "$root"
    git rev-parse "${OFFLINE_REF:-HEAD}" > "$root/ref"
    mv "$root/app/src/test" "$root/original-tests"
    mkdir -p "$root/app/src/test/java/$pkg"
    # Include only the test dependency and the classpath task. Leave the real AccountVault in place.
    sed -n '/^android.testOptions.unitTests.isIncludeAndroidResources/p; /^dependencies { testImplementation/p; /^tasks.register("writeShelfClasspath")/,/^}/p' \
        tools/ci/shelf/setup.sh >> "$root/app/build.gradle.kts"
fi
test "$(git rev-parse "${OFFLINE_REF:-HEAD}")" = "$(cat "$root/ref")"
cp tools/ci/shelf/{Offline*,DriveFlowTest}.kt "$root/app/src/test/java/$pkg/"
# Reuse only the two synthetic documents. No HTTP service or cloud fixtures.
sed '/^data = {}/,$d' tools/ci/shelf/fixture.py > "$root/documents.py"
sed -n '1,/^import java.util.UUID/p; /^private fun pages()/,$p' tools/ci/shelf/RenderTest.kt | \
    sed '/import .*PreviousSchema/d' > "$root/app/src/test/java/$pkg/Bridge.kt"
cd "$root"
python3 documents.py
python3 - <<'PYTHON'
import shutil, zipfile
shutil.copyfile("sample.epub", "protected.epub")
with zipfile.ZipFile("protected.epub", "a") as z:
    z.writestr("META-INF/encryption.xml", "<encryption/>")
PYTHON
pdftoppm -r 72 -png sample.pdf page
bash gradlew --offline :app:writeShelfClasspath
# Robolectric caches its instrumented platform jars separately from Gradle.
repo=${ROBO_CACHE:-$("$JAVA_HOME/bin/java" -XshowSettings:properties -version 2>&1 | awk '/user.home =/{print $3}')/.m2/repository/org/robolectric/android-all-instrumented}
mkdir -p platform
for version in 10-robolectric-5803371-i7 15-robolectric-12650502-i7; do
    jar="android-all-instrumented-$version.jar"
    test -s "$repo/$version/$jar" || { echo "Missing cached SDK $jar"; exit 1; }
    ln -sf "$repo/$version/$jar" "platform/$jar"
done
if (( $# == 0 )); then set -- OfflineExportTest OfflineImportTest OfflineRestartTest; fi
cd app
for test in "$@"; do
    echo "Fresh JVM: $test"
    "$JAVA_HOME/bin/java" -Xmx"${OFFLINE_HEAP:-1g}" --add-opens=java.base/java.io=ALL-UNNAMED \
        --add-opens=java.base/java.lang=ALL-UNNAMED -Dshots="$root" -Drobolectric.offline=true \
        -Drobolectric.dependency.dir="$root/platform" -cp "$(cat ../cp)" \
        com.ggumtak.readeraplus.OfflineRunner "com.ggumtak.readeraplus.$test"
done
