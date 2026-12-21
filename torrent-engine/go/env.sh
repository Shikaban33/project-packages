# Sourced by build.sh. On the Trixx dev machine (Windows, Git Bash) this points
# at the user-local Go toolchain (Trixx's docs/perf/route2.md §1). Anywhere else (CI,
# another machine) it changes nothing: Go, gomobile and the NDK come from PATH,
# ANDROID_HOME and ANDROID_NDK_HOME.
if [ -n "${LOCALAPPDATA:-}" ] && command -v cygpath >/dev/null 2>&1; then
  T="$(cygpath -u "$LOCALAPPDATA")/trixx-toolchain"
  if [ -d "$T/go" ]; then
    export GOROOT="$(cygpath -w "$T/go")" GOPATH="$(cygpath -w "$T/gopath")" GOMODCACHE="$(cygpath -w "$T/gopath/pkg/mod")" GOCACHE="$(cygpath -w "$T/gocache")" GOFLAGS=-modcacherw
    export PATH="$T/go/bin:$T/gopath/bin:$PATH"
  fi
  SDK="$(cygpath -u "$LOCALAPPDATA")/Android/Sdk"
  if [ -z "${ANDROID_HOME:-}" ] && [ -d "$SDK" ]; then
    export ANDROID_HOME="$(cygpath -w "$SDK")"
  fi
  if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -d "$SDK/ndk/28.2.13676358" ]; then
    export ANDROID_NDK_HOME="$(cygpath -w "$SDK/ndk/28.2.13676358")"
  fi
  if [ -z "${JAVA_HOME:-}" ] && [ -d /c/USER/Programs/AndroidStudio/jbr ]; then
    export JAVA_HOME='C:\USER\Programs\AndroidStudio\jbr'
  fi
  if [ -n "${JAVA_HOME:-}" ]; then
    export PATH="$(cygpath -u "$JAVA_HOME")/bin:$PATH"
  fi
fi
