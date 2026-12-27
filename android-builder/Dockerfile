FROM debian:bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive
ENV ANDROID_HOME=/opt/android-sdk
ENV ANDROID_SDK_ROOT=/opt/android-sdk
ENV PATH=/opt/gradle/gradle-8.7/bin:/opt/android-sdk/cmdline-tools/latest/bin:/opt/android-sdk/platform-tools:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

RUN apt-get update -qq && apt-get install -y --no-install-recommends \
    openjdk-17-jdk-headless curl unzip ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# Gradle 8.7
RUN mkdir -p /opt/gradle && \
    curl -fsSL https://services.gradle.org/distributions/gradle-8.7-bin.zip -o /tmp/gradle.zip && \
    unzip -q /tmp/gradle.zip -d /opt/gradle && rm /tmp/gradle.zip

# Android cmdline-tools + platforms;android-34 + build-tools;34.0.0
RUN mkdir -p /opt/android-sdk/cmdline-tools && \
    curl -fsSL https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip -o /tmp/cmd.zip && \
    unzip -q /tmp/cmd.zip -d /tmp/cmd && \
    mv /tmp/cmd/cmdline-tools /opt/android-sdk/cmdline-tools/latest && \
    rm -rf /tmp/cmd /tmp/cmd.zip && \
    yes | sdkmanager --sdk_root=/opt/android-sdk --licenses >/dev/null 2>&1 || true && \
    yes | sdkmanager --sdk_root=/opt/android-sdk "platforms;android-34" "build-tools;34.0.0"

# Native Linux aarch64 aapt2 + zipalign (replaces x86_64 binaries inside build-tools)
RUN mkdir -p /opt/arm64-tools && \
    curl -fsSL https://github.com/lzhiyong/android-sdk-tools/releases/download/37.0.0/android-sdk-tools-static-aarch64.zip -o /tmp/arm64.zip && \
    unzip -q /tmp/arm64.zip -d /opt/arm64-tools && rm /tmp/arm64.zip && \
    find /opt/arm64-tools -type f \( -name aapt2 -o -name zipalign -o -name aidl \) -exec chmod +x {} \; && \
    AAPT2_BIN=$(find /opt/arm64-tools -type f -name aapt2 | head -n 1) && \
    ZIPALIGN_BIN=$(find /opt/arm64-tools -type f -name zipalign | head -n 1) && \
    cp "$AAPT2_BIN" /opt/arm64-tools/aapt2 && \
    cp "$AAPT2_BIN" /opt/android-sdk/build-tools/34.0.0/aapt2 && \
    cp "$ZIPALIGN_BIN" /opt/android-sdk/build-tools/34.0.0/zipalign && \
    /opt/arm64-tools/aapt2 version

WORKDIR /work
