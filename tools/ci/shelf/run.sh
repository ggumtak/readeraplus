#!/usr/bin/env bash
# Optional native Robolectric render smoke. Run from the repository root after committing.
# Only the disposable source tree uses a loopback AccountVault. Never builds an APK.
set -euo pipefail
root=$(mktemp -d)
echo "Screenshots and test reports in $root"
git archive "${BENCH_REF:-HEAD}" app gradle gradlew gradle.properties build.gradle.kts settings.gradle.kts | tar -x -C "$root"
pkg=com/ggumtak/readeraplus
cp tools/ci/shelf/{fixture.py,RenderTest.kt,Perf.kt,setup.sh} "$root/"
if [[ -z "${BENCH_REF:-}" ]]; then cp tools/ci/shelf/PositionTest.kt "$root/"; fi
git show a38bb0578d76cbb33b3448fa0dca057216428fa9:app/src/main/java/$pkg/data/LibrarySchema.kt | sed "s/object LibrarySchema/object PreviousSchema/" > "$root/PreviousSchema.kt"
cd "$root"
python3 fixture.py &
server=$!
trap 'kill "$server" 2>/dev/null || true' EXIT
for i in {1..50}; do
    if [[ -s port ]]; then break; fi
    sleep .1
done
test -s port
pdftoppm -r 72 -png sample.pdf page
mv app/src/test original-tests
mkdir -p "app/src/test/java/$pkg"
mv PreviousSchema.kt RenderTest.kt "app/src/test/java/$pkg/"
if [[ -f PositionTest.kt ]]; then mv PositionTest.kt "app/src/test/java/$pkg/"; fi
if [[ -n "${BENCH_REF:-}" ]]; then
    # Each subclass runs once in a separate test JVM and Android sandbox.
    mv Perf.kt "app/src/test/java/$pkg/"
fi
source ./setup.sh
if [[ -n "${BENCH_REF:-}" ]]; then
    bash gradlew testDebugUnitTest --tests '*ShelfPerf*'
    cat results.tsv
else
    bash gradlew testDebugUnitTest --tests '*RenderTest' --tests '*PositionTest'
fi
