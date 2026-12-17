#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK_VERSION="${SDK_VERSION:-0.1.0}"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
REMOTE="${REMOTE:-origin}"
BRANCH="${BRANCH:-gh-pages}"

echo "==> Running Android SDK unit tests before publishing version ${SDK_VERSION}..."
(
  cd "$ROOT/android"
  ANDROID_HOME="$ANDROID_HOME" ./gradlew \
    :mypush-sdk:testDebugUnitTest \
    -PmypushVersion="$SDK_VERSION" \
    --no-configuration-cache
)

REMOTE_URL="${REMOTE_URL:-$(git -C "$ROOT" remote get-url "$REMOTE")}"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/mypush-maven-pages.XXXXXX")"
cleanup() { rm -rf "$TMP_DIR"; }
trap cleanup EXIT

if git ls-remote --exit-code --heads "$REMOTE_URL" "$BRANCH" >/dev/null 2>&1; then
  git clone --depth 1 --branch "$BRANCH" "$REMOTE_URL" "$TMP_DIR"
else
  git init -b "$BRANCH" "$TMP_DIR"
  git -C "$TMP_DIR" remote add origin "$REMOTE_URL"
fi

mkdir -p "$TMP_DIR/maven"
(
  cd "$ROOT/android"
  ANDROID_HOME="$ANDROID_HOME" ./gradlew \
    :mypush-sdk:publishReleasePublicationToStaticRepoRepository \
    -PmypushVersion="$SDK_VERSION" \
    -PstaticRepoDir="$TMP_DIR/maven" \
    --no-configuration-cache
)

touch "$TMP_DIR/.nojekyll"
cat > "$TMP_DIR/index.html" <<EOF
<!doctype html>
<html lang="zh-Hans">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>MyPush Android SDK Maven Repository</title>
  <style>
    body { font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", sans-serif; max-width: 720px; margin: 48px auto; padding: 0 20px; color: #1d1d1f; line-height: 1.6; }
    pre { background: #f5f5f7; padding: 14px 16px; border-radius: 10px; overflow-x: auto; font-size: 13px; }
    code { font-family: ui-monospace, "SF Mono", Menlo, monospace; }
    a { color: #007aff; text-decoration: none; }
  </style>
</head>
<body>
  <h1>MyPush Android SDK Maven Repository</h1>
  <p>Public zero-token Maven repository for <code>com.xiaoxi.mypush:mypush-sdk</code> (latest: <code>${SDK_VERSION}</code>).</p>
  <pre><code>// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://wfu-work.github.io/mypush-sdk/maven")
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.xiaoxi.mypush:mypush-sdk:${SDK_VERSION}")
}</code></pre>
  <p>Metadata: <a href="./maven/com/xiaoxi/mypush/mypush-sdk/maven-metadata.xml">maven-metadata.xml</a> · Repo: <a href="https://github.com/wfu-work/mypush-sdk">wfu-work/mypush-sdk</a></p>
</body>
</html>
EOF

git -C "$TMP_DIR" add -A
if git -C "$TMP_DIR" diff --cached --quiet; then
  echo "==> No changes to publish to $BRANCH for version $SDK_VERSION"
  exit 0
fi

USER_NAME="${GIT_USER_NAME:-$(git -C "$ROOT" config user.name || echo "wfu")}"
USER_EMAIL="${GIT_USER_EMAIL:-$(git -C "$ROOT" config user.email || echo "noreply@github.com")}"
git -C "$TMP_DIR" -c user.name="$USER_NAME" -c user.email="$USER_EMAIL" commit -m "chore(maven): publish com.xiaoxi.mypush:mypush-sdk:${SDK_VERSION}"
git -C "$TMP_DIR" push -u origin "$BRANCH"
echo "==> Published com.xiaoxi.mypush:mypush-sdk:${SDK_VERSION} to https://wfu-work.github.io/mypush-sdk/maven"
