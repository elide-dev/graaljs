#!/usr/bin/env bash
# With no arguments this checks JVM packaging and discovery without loading a native library.
# Pass a host cdylib to also exercise the AST using that library's exported seam.
set -euo pipefail
if [[ $# -gt 1 ]]; then echo "Usage: package-test.sh [host-library]" >&2; exit 2; fi
if [[ $# == 1 ]]; then lib=$(realpath -e "$1"); fi
cd "$(dirname "$0")"
root=$(mktemp -d)
trap 'rm -r -- "$root"' EXIT
cp=$(cd ../.. && mx classpath GRAALJS TRUFFLE_RUNTIME)
jspecify=$(cd ../.. && mx classpath JSPECIFY)
ts=$(cd ../.. && mx classpath GRAALJS_TYPESCRIPT TRUFFLE_RUNTIME)
javac -proc:none -d "$root" -cp "$cp" drivers/PackagedFrontend.java
run() {
    local mode=$1
    shift
    mkdir "$root/$mode"
    (cd "$root/$mode" && java -Djava.library.path="$root" "$@")
}
run js -cp "$root:$cp" PackagedFrontend js
run discovery -cp "$root:$ts" PackagedFrontend discovery
javac -proc:none -d "$root" -cp "$ts" drivers/PreinitTest.java
preinit=com.oracle.truffle.js.typescript.PreinitTest
for mode in ts js,ts,regex failed; do
    run "preinit-$mode" -ea -cp "$root:$ts" "$preinit" "$mode"
done
if [[ $# != 0 ]]; then
    javac -proc:none -d "$root" -cp "$ts:$jspecify" drivers/PackagedAnalysis.java
    run analysis --enable-native-access=ALL-UNNAMED -cp "$root:$ts" PackagedAnalysis "$lib"
    run analysis-modules --module-path "$ts" --add-modules org.graalvm.js.typescript \
        --illegal-native-access=deny --enable-native-access=ALL-UNNAMED,org.graalvm.js.typescript -cp "$root" PackagedAnalysis "$lib"
    run changed -ea --enable-native-access=ALL-UNNAMED -cp "$root:$ts" "$preinit" changed "$lib"
    run classpath --enable-native-access=ALL-UNNAMED -cp "$root:$ts" PackagedFrontend eval "$lib"
    run modules --module-path "$ts" --add-modules org.graalvm.js.typescript,org.graalvm.truffle.runtime \
        --enable-native-access=ALL-UNNAMED,org.graalvm.js.typescript,org.graalvm.truffle -cp "$root" PackagedFrontend eval "$lib"
fi
