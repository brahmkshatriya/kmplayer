#!/usr/bin/env bash
set -euo pipefail

./gradlew :kmplayer:downloadKotlinNativeDistribution --no-daemon --no-configuration-cache
kotlin_version="$(sed -n 's/^kotlinVersion=//p' gradle.properties)"
konanc="$HOME/.konan/kotlin-native-prebuilt-linux-x86_64-$kotlin_version/bin/konanc"
"$konanc" -target mingw_x64 -Xcheck-dependencies
