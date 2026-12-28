# Source from the project's Bash entry points.
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")/.." && pwd -P)
DEV_HOME=${TAPMYAGENT_DEV_HOME:-"$HOME/Library/Developer/TapMyAgent"}
# Keep the existing offline SDK, Gradle cache and preview signing key usable.
if [[ -z ${TAPMYAGENT_DEV_HOME:-} && ! -d "$DEV_HOME" && -d "$HOME/Library/Developer/MobileAgentProxy" ]]; then
  DEV_HOME="$HOME/Library/Developer/MobileAgentProxy"
fi
if [[ -z ${JAVA_HOME:-} && -d /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home ]]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
fi
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
if [[ -d "$DEV_HOME/sdk" ]]; then
  export ANDROID_HOME="$DEV_HOME/sdk" ANDROID_SDK_ROOT="$DEV_HOME/sdk"
fi
if [[ -d "$DEV_HOME/android-home" ]]; then export ANDROID_USER_HOME="$DEV_HOME/android-home"; fi
if [[ -d "$DEV_HOME/gradle-home" ]]; then export GRADLE_USER_HOME="$DEV_HOME/gradle-home"; fi
