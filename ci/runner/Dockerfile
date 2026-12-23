# Android アプリのリリースビルドを動かす CI 用イメージ。
# 外部のアクション（setup-java など）を使わずに済むよう、必要なものをすべて入れておく（署名鍵を扱うため）。
#
#   docker build -t apppt-android-ci:latest ci/runner
#
# アプリの compileSdk、JDK、NDK、CMake を上げたら、ここも合わせて作り直す。
FROM eclipse-temurin:17-jdk-noble AS jdk17

FROM eclipse-temurin:21-jdk-noble
# 設定 SDK が 17、アプリが 21 を指定している。Gradle は /usr/lib/jvm から自動で見つける
COPY --from=jdk17 /opt/java/openjdk /usr/lib/jvm/temurin-17

# meson から patch までは、C/C++ のライブラリをソースからビルドするアプリ用
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl git unzip \
      meson ninja-build pkg-config patch \
 && rm -rf /var/lib/apt/lists/*

ENV ANDROID_HOME=/opt/android-sdk
ARG CMDLINE_TOOLS=13114758
RUN curl -fsSL -o /tmp/tools.zip "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS}_latest.zip" \
 && mkdir -p "$ANDROID_HOME/cmdline-tools" \
 && unzip -q /tmp/tools.zip -d "$ANDROID_HOME/cmdline-tools" \
 && mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest" \
 && rm /tmp/tools.zip \
 && (yes || true) | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null \
 && "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
      "platform-tools" "build-tools;36.0.0" "platforms;android-35" "platforms;android-37.0" \
      "ndk;30.0.16248370" "cmake;4.1.2"
