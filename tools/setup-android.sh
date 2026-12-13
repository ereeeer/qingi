#!/usr/bin/env bash
# Linux x86_64, run from any directory.
set -euo pipefail
repo=$(cd "$(dirname "$0")/.." && pwd)
cd "$repo"
root="${QINGI_TOOLS:-$HOME/.local/share/qingi-android}"
mkdir -p "$root" "$HOME/.config/qingi" "$HOME/.local/bin"
jdk=zulu17.62.17-ca-jdk17.0.17-linux_x64
fetch() {
  local file="$root/$1" url="$2" digest="$3"
  if ! test -f "$file"; then
    curl --fail --location --retry 3 -o "$file.part" "$url"
    echo "$digest  $file.part" | sha256sum -c -
    mv "$file.part" "$file"
  fi
  echo "$digest  $file" | sha256sum -c -
}
if ! test -x "$root/$jdk/bin/javac"; then
  fetch jdk.tgz "https://cdn.azul.com/zulu/bin/$jdk.tar.gz" 1dcbbed73e95dc35f5c60402a84936f6830ff43c2a0dc0037a5657dbc25472c1
  tar -xzf "$root/jdk.tgz" -C "$root"
fi
if ! test -x "$root/cmdline-tools/bin/sdkmanager"; then
  fetch cmdline.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip 2d2d50857e4eb553af5a6dc3ad507a17adf43d115264b1afc116f95c92e5e258
  unzip -qo "$root/cmdline.zip" -d "$root"
fi
cat > "$HOME/.config/qingi/android.sh" <<EOF
export JAVA_HOME="$root/$jdk"
export ANDROID_HOME="$root/sdk"
export ANDROID_SDK_ROOT="\$ANDROID_HOME"
case ":\$PATH:" in
  *":\$JAVA_HOME/bin:"*) ;;
  *) export PATH="\$JAVA_HOME/bin:\$ANDROID_HOME/platform-tools:\$ANDROID_HOME/build-tools/35.0.0:\$ANDROID_HOME/cmdline-tools/latest/bin:\$PATH" ;;
esac
EOF
. "$HOME/.config/qingi/android.sh"
mkdir -p "$ANDROID_HOME/cmdline-tools"
if ! test -e "$ANDROID_HOME/cmdline-tools/latest"; then
  cp -a "$root/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
fi
if ! test -f "$ANDROID_HOME/platforms/android-35/android.jar" || ! test -x "$ANDROID_HOME/platform-tools/adb" || ! test -x "$ANDROID_HOME/build-tools/35.0.0/apksigner"; then
  sdkmanager --sdk_root="$ANDROID_HOME" 'platform-tools' 'platforms;android-35' 'build-tools;35.0.0'
fi
test -f "$ANDROID_HOME/platforms/android-35/android.jar"
test -x "$ANDROID_HOME/platform-tools/adb"
test -x "$ANDROID_HOME/build-tools/35.0.0/apksigner"
for profile in "$HOME/.profile" "$HOME/.bashrc"; do
  line='[ ! -r "$HOME/.config/qingi/android.sh" ] || . "$HOME/.config/qingi/android.sh"'
  grep -Fqx "$line" "$profile" 2>/dev/null || printf '\n%s\n' "$line" >> "$profile"
done
# Reuse a verified local distribution when the project URL and checksum match.
if test -f "$root/gradle.zip"; then
python3 - "$root/gradle.zip" <<'PY'
import hashlib, pathlib, os, shutil, sys
p=pathlib.Path('gradle/wrapper/gradle-wrapper.properties')
props=dict(line.split('=',1) for line in p.read_text().splitlines() if '=' in line)
url=props['distributionUrl'].replace(chr(92)+':',':')
archive=pathlib.Path(sys.argv[1])
if hashlib.sha256(archive.read_bytes()).hexdigest()==props.get('distributionSha256Sum'):
    n=int(hashlib.md5(url.encode(),usedforsecurity=False).hexdigest(),16)
    key=''
    while n:
        n,d=divmod(n,36)
        key='0123456789abcdefghijklmnopqrstuvwxyz'[d]+key
    name=url.split('/')[-1]
    dest=pathlib.Path(os.environ.get('GRADLE_USER_HOME',str(pathlib.Path.home()/'.gradle')))/'wrapper'/'dists'/name[:-4]/key/name
    if not dest.exists() and not dest.with_suffix('.zip.ok').exists():
        dest.parent.mkdir(parents=True,exist_ok=True)
        shutil.copyfile(archive,dest)
PY
fi
bash ./gradlew --version
