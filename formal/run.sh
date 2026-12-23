#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
jar="$PWD/tools/tla2tools.jar"
digest=936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88
if [[ ! -f "$jar" ]]; then
    mkdir -p tools
    curl -fsSL https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar -o "$jar.tmp"
    echo "$digest  $jar.tmp" | sha256sum -c -
    mv "$jar.tmp" "$jar"
fi
echo "$digest  $jar" | sha256sum -c -
mkdir -p results
cd ingress

check_model() {
    local config=$1 expected=$2 log="../results/$1.log" rc=0
    echo "检查 $config"
    java -Xmx2g -XX:+UseParallelGC -jar "$jar" -workers 2 -fp 0 \
        -config "$config.cfg" Ingress >"$log" 2>&1 || rc=$?
    if [[ -z "$expected" ]]; then
        if [[ $rc != 0 ]] || ! grep -Fq 'Model checking completed. No error has been found.' "$log"; then
            tail -30 "$log"
            exit 1
        fi
    elif [[ $rc != 12 ]] || ! grep -Fxq "Error: Invariant $expected is violated." "$log"; then
        tail -30 "$log"
        exit 1
    fi
    grep -E '^(Error: Invariant|Model checking completed|[0-9]+ states generated|Finished in)' "$log"
}

check_model IngressBrokenDedup UniqueIdentity
check_model IngressBrokenComplete CompleteAfterPublish
check_model Ingress ''
