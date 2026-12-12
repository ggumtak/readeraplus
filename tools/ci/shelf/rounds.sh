#!/usr/bin/env bash
set -euo pipefail
root=$1
shift
cp tools/ci/shelf/fixture.py "$root/"
cd "$root"
mkdir sample
cd sample
BENCH_REF=cross python3 ../fixture.py >server.log 2>&1 &
server=$!
trap 'kill "$server" 2>/dev/null || true' EXIT
for i in {1..100}; do [[ -s port ]] && break; sleep .1; done
test -s port
python3 - <<'PY'
import resource, subprocess
subprocess.run(['pdftoppm','-r','72','-png','sample.pdf','page'], check=True)
with open('poppler-kib', 'w') as fp:
    print(resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss, file=fp)
PY
sha256sum sample.* receive.epub library/* > manifest
shots=$PWD
cd ..
round=0
for order in "$@"; do
    round=$((round+1))
    busy=false
    if ((round%2==0)); then busy=true; fi
    for ((i=0;i<${#order};i++)); do
        code=${order:i:1}
        echo "$round $order $code $busy"
        (cd "$code/app" && "$JAVA_HOME/bin/java" -Xmx3g --add-opens=java.base/java.io=ALL-UNNAMED --add-opens=java.base/java.lang=ALL-UNNAMED -DbusyFirst="$busy" -Dshots="$shots" \
            -DtestShelf="http://127.0.0.1:$(cat "$shots/port")" \
            -Drobolectric.dependency.repo.url=https://repo.maven.apache.org/maven2 \
            -cp "$(cat ../cp)" org.junit.runner.JUnitCore com.ggumtak.readeraplus.ShelfPerfA)
        awk -v r="$round" -v c="$code" -v o="$order" -v b="$busy" 'BEGIN{OFS="\t"} {print r,o,c,b,$2,$3}' sample/results.tsv >> raw.tsv
        mv sample/results.tsv "$round-$code.tsv"
    done
done
(cd sample && sha256sum -c manifest > check)
