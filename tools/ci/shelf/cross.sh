#!/usr/bin/env bash
# Linux. Prepare each source tree once, then fork a fresh JVM for every observation.
set -euo pipefail
root=${CROSS_ROOT:-$(mktemp -d)}
echo "$root"
pkg=com/ggumtak/readeraplus
prepare() {
    local ref=$1 dir="$root/$2"
    mkdir -p "$dir"
    git archive "$ref" app gradle gradlew gradle.properties build.gradle.kts settings.gradle.kts | tar -x -C "$dir"
    git rev-parse "$ref" > "$dir/ref"
    local tests="$dir/app/src/test/java/$pkg"
    mv "$dir/app/src/test" "$dir/original-tests"
    mkdir -p "$tests"
    sed -n '1,/^import java.util.UUID/p; /^private fun pages()/,$p' tools/ci/shelf/RenderTest.kt | sed '/import .*PreviousSchema/d' > "$tests/Bridge.kt"
    cp tools/ci/shelf/Perf.kt "$tests/"
    if [[ $2 == R ]]; then
        sed -i '/val order = files/,/order.encode()/d; /timed("manual")/d; /timed("cloud")/d; s/CloudBooks.Entry(item, null, "A")/item/; s/entry.item.hash/entry.hash/' "$tests/Perf.kt"
    fi
    cp tools/ci/shelf/setup.sh "$dir/"
    (
        cd "$dir"
        echo 0 > port
        BENCH_REF="$ref" source ./setup.sh
        cat >> app/build.gradle.kts <<'KOTLIN'
// Resolve the exact debug test classpath for independent JUnitCore forks.
tasks.register("writeShelfClasspath") {
    val debugSuite = project.tasks.named<Test>("testDebugUnitTest").get()
    dependsOn(debugSuite.taskDependencies.getDependencies(debugSuite))
    doLast { rootProject.file("cp").writeText(debugSuite.classpath.asPath) }
}
KOTLIN
        bash gradlew :app:writeShelfClasspath
    )
}
prepare a38bb05 R
prepare 906485c P
prepare "${CANDIDATE:-HEAD}" N
