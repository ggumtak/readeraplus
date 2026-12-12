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
    local code=$2
    shift 2
    for file in "$@"; do
        git show "906485c:app/src/main/java/$pkg/$file" > "$dir/app/src/main/java/$pkg/$file"
    done
    local tests="$dir/app/src/test/java/$pkg"
    mv "$dir/app/src/test" "$dir/original-tests"
    mkdir -p "$tests"
    sed -n '1,/^import java.util.UUID/p; /^private fun pages()/,$p' tools/ci/shelf/RenderTest.kt | sed '/import .*PreviousSchema/d' > "$tests/Bridge.kt"
    cp tools/ci/shelf/Perf.kt "$tests/"
    if [[ $code == R && -z ${CONTROLS:-} ]]; then
        sed -i '/val order = files/,/order.encode()/d; /timed("manual")/d; /timed("cloud")/d; s/CloudBooks.Entry(item, null, "A")/item/; s/entry.item.hash/entry.hash/' "$tests/Perf.kt"
    fi
    if [[ -z ${CONTROLS:-} && $code != R ]]; then
        cp tools/ci/shelf/QueueProbe.kt "$tests/"
        if [[ $code == P && -z ${PRIORITY:-} ]]; then
            sed -i 's/ShelfIO.read { stream() }.getOrThrow()/ShelfIO.run({ true }, stream)/' "$tests/QueueProbe.kt"
        else
            # Invoke the same suspend boundary as the UI. The benchmark waits on its test thread.
            sed -i -e 's/CloudBooks.fetch(c, entry)/bulk { CloudBooks.fetch(c, entry, it) }/' \
                -e 's/CloudBooks.list(c)/bulk { CloudBooks.list(c, it) }/' \
                -e 's/Library.books(LibraryQuery(), LibrarySort.MANUAL)/bulk { Library.books(LibraryQuery(), LibrarySort.MANUAL, it) }/' "$tests/Perf.kt"
            cat >> "$tests/Perf.kt" <<'KOTLIN'

private fun <T> bulk(block: (() -> Boolean) -> T): T =
    kotlinx.coroutines.runBlocking { ShelfIO.read(block).getOrThrow() }
KOTLIN
        fi
    fi
    if [[ -n ${PRIORITY:-} && $code == N ]]; then
        # Disposable probe only. Count only actual render/stream overlap, not every block.
        io="$dir/app/src/main/java/$pkg/sync/ShelfIO.kt"
        sed -i '/page.done.await/i\            yieldCount.incrementAndGet()' "$io"
        echo 'internal val yieldCount = java.util.concurrent.atomic.AtomicInteger()' >> "$io"
        sed -i '/report("\$ext.fetch"/a\                    report("$ext.yields", yieldCount.getAndSet(0))' "$tests/Perf.kt"
    fi
    cp tools/ci/shelf/setup.sh "$dir/"
    (
        cd "$dir"
        echo 0 > port
        BENCH_REF="$ref" source ./setup.sh
        bash gradlew :app:writeShelfClasspath
    )
}
if [[ -n ${CONTROLS:-} ]]; then
    prepare e893bd4 R
    prepare e893bd4 P reader/pdf/PdfActivity.kt render/PdfPages.kt
    prepare e893bd4 N ui/library/LibraryViews.kt
else
    prepare a38bb05 R
    if [[ -n ${PRIORITY:-} ]]; then prepare adc3fae P; else prepare e893bd4 P; fi
    prepare "${CANDIDATE:-HEAD}" N
    for code in P N; do
        expected=false
        if [[ $code == N || -n ${PRIORITY:-} ]]; then expected=true; fi
        "$JAVA_HOME/bin/java" -Dexpected="$expected" -cp "$(cat "$root/$code/cp")" \
            com.ggumtak.readeraplus.sync.QueueProbeKt | tee "$root/$code/probe.txt"
    done
fi
