#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/environment.sh"
cd "$ROOT/android"
distribution=$(sed -n 's|^distributionUrl=.*/\(gradle-[0-9.]*\)-bin.zip$|\1|p' gradle/wrapper/gradle-wrapper.properties)
gradle="${TAPMYAGENT_GRADLE:-$DEV_HOME/$distribution/bin/gradle}"
if [[ ! -x "$gradle" ]]; then gradle=./gradlew; fi
if [[ $# == 0 ]]; then set -- --offline :app:testDebugUnitTest :app:assemblePreview; fi
exec "$gradle" --no-configuration-cache --max-workers=5 --console plain -I "$ROOT/tests/integration/classpath.gradle" "$@"
