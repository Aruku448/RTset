#!/bin/sh
# Deploy the current RTest jar into the test instance without corrupting a
# running game. Replacing a jar in place while Minecraft is running makes its
# open ZipFile read a mix of old and new data (ZipException: invalid LOC
# header) as soon as a not-yet-loaded class is requested.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
mods=${RTEST_MODS:-/home/aruku/.minecraft/versions/RTest/mods}
jar="$root/build/libs/rtest-0.1.0.jar"

if pgrep -f "^/usr/lib/jvm/.*/java .*net\.neoforged\.fml\.startup\.Client" >/dev/null 2>&1; then
    echo "RTest is running. Fully quit the game before deploying." >&2
    exit 1
fi
if [ ! -f "$jar" ]; then
    echo "Missing $jar; run ./gradlew jar first." >&2
    exit 1
fi

tmp="$mods/.rtest-0.1.0.jar.tmp"
cp "$jar" "$tmp"
unzip -t "$tmp" >/dev/null
# Atomic directory-entry swap; a still-open reader would keep the old inode.
mv -f "$tmp" "$mods/rtest-0.1.0.jar"
chmod 644 "$mods/rtest-0.1.0.jar"

echo "Deployed $mods/rtest-0.1.0.jar"
sha256sum "$jar" "$mods/rtest-0.1.0.jar"
