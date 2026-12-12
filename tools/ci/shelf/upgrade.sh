#!/usr/bin/env bash
# Verify entire APKs before using their metadata. No APK is installed or published.
set -euo pipefail
root=${UPGRADE_ROOT:-$(mktemp -d)}
mkdir -p "$root"
root=$(realpath "$root")
echo "Update test in $root"
python3 tools/ci/shelf/verify_apks.py "$ANDROID_HOME/build-tools/35.0.0" "$1" "$2" "$root/feed.json" > "$root/signers.txt"
cat "$root/signers.txt"
test -s "$root/feed.json"
pkg=com/ggumtak/readeraplus
for code in old candidate; do
    dir="$root/$code"
    ref=${CANDIDATE:-HEAD}
    build=$(tail -1 "$root/signers.txt" | cut -d " " -f2)
    testClass=ReopenShelfTest
    if [[ $code == old ]]; then
        build=221
        ref=a38bb05
        testClass=UpdateMenuTest
    fi
    if [[ ! -s "$dir/cp" ]]; then
        mkdir -p "$dir"
        git archive "$ref" app gradle gradlew gradle.properties build.gradle.kts settings.gradle.kts | tar -x -C "$dir"
        git rev-parse "$ref" > "$dir/ref"
        mv "$dir/app/src/test" "$dir/original-tests"
        mkdir -p "$dir/app/src/test/java/$pkg"
        cp tools/ci/shelf/UpdateMenuTest.kt "$dir/app/src/test/java/$pkg/"
        cp tools/ci/shelf/setup.sh "$dir/"
        # Keep the installed menu, parser and offer logic. Substitute only the HTTP result.
        sed -i 's@getText(UpdateInfo.LATEST_URL)@File(System.getProperty("shots"), "feed.json").readText()@' \
            "$dir/app/src/main/java/$pkg/update/AppUpdater.kt"
        (
            cd "$dir"
            echo 0 > port
            source ./setup.sh
            BUILD_NUMBER="$build" bash gradlew :app:writeShelfClasspath
            echo "$build" > build-number
        )
    fi
    test "$build" = "$(cat "$dir/build-number")"
    test "$(git rev-parse "$ref")" = "$(cat "$dir/ref")"
    (cd "$dir/app" && "$JAVA_HOME/bin/java" -Xmx3g --add-opens=java.base/java.io=ALL-UNNAMED \
        --add-opens=java.base/java.lang=ALL-UNNAMED -Dshots="$root" \
        -Drobolectric.dependency.repo.url=https://repo.maven.apache.org/maven2 \
        -cp "$(cat ../cp)" org.junit.runner.JUnitCore "com.ggumtak.readeraplus.$testClass")
done
cat "$root/offer.txt"
