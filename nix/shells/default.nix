{
  mkShellNoCC,
  luna,
  python,
  picocom,
  qrencode,
  gh,
  flake,
}:
mkShellNoCC {
  packages = [
    luna
    python
    picocom
    qrencode
    gh
  ];

  # Pin the optional build to this checkout even when luna runs from a subdirectory.
  LUNA_FLAKE = flake;
  shellHook = ''
    if [[ -f tools/station.py && -f android/delivery.py ]]; then
      export LUNA_CHECKOUT="$PWD"
    fi
    export LUNA_ANDROID="''${XDG_STATE_HOME:-$HOME/.local/state}/luna-tracker/android"
    _luna_activate_android() {
      export JAVA_HOME="$LUNA_ANDROID/jdk"
      export ANDROID_HOME="$LUNA_ANDROID/sdk"
      export ANDROID_SDK_ROOT="$ANDROID_HOME"
      export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/36.0.0:$PATH"
      export GRADLE_OPTS="''${GRADLE_OPTS:-} -Dorg.gradle.project.android.aapt2FromMavenOverride=$ANDROID_HOME/build-tools/36.0.0/aapt2"
    }
    if [[ -x "$LUNA_ANDROID/jdk/bin/java" && -x "$LUNA_ANDROID/jdk/bin/javac" &&
          -x "$LUNA_ANDROID/sdk/platform-tools/adb" && -x "$LUNA_ANDROID/sdk/build-tools/36.0.0/aapt2" &&
          -f "$LUNA_ANDROID/sdk/platforms/android-36/android.jar" ]]; then
      _luna_activate_android
    elif [[ $- == *i* ]]; then
      # A child process cannot export variables into the current interactive shell.
      luna() {
        command luna "$@" || return
        if [[ ''${1:-} == setup && ''${2:-} == android && $# == 2 ]]; then
          _luna_activate_android
          unset -f luna
        fi
      }
    fi
    if [[ $- == *i* ]]; then
      echo 'Luna Tracker: luna setup  ·  luna setup android  ·  luna status --offline' >&2
    fi
  '';
}
