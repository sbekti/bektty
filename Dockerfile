# Build toolchain for BekTTY: JDK, Android SDK, NDK, CMake, Go, and Zig, at pinned versions.
FROM eclipse-temurin:25-jdk-noble@sha256:847485bed395e7159821278f62e75615f5ecb3b963d81f39c0cb768af7d96215

RUN apt-get update && \
    apt-get install -y --no-install-recommends build-essential ca-certificates curl openssh-client pkg-config \
        python3 unzip && \
    rm -rf /var/lib/apt/lists/*

ENV ANDROID_HOME=/opt/android-sdk
ENV PATH="${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools:${ANDROID_HOME}/cmake/4.1.2/bin:${PATH}"
RUN curl --retry 3 -fsSLo /tmp/cmdline-tools.zip \
        https://dl.google.com/android/repository/commandlinetools-linux-17093898_latest.zip && \
    echo '004febf4fc1c08a429c3a8bb9811ce5b48c69652  /tmp/cmdline-tools.zip' | sha1sum -c - && \
    mkdir -p "${ANDROID_HOME}/cmdline-tools" && \
    unzip -q /tmp/cmdline-tools.zip -d /tmp && \
    mv /tmp/cmdline-tools "${ANDROID_HOME}/cmdline-tools/latest" && \
    rm /tmp/cmdline-tools.zip && \
    yes | sdkmanager --licenses > /dev/null && \
    sdkmanager 'platform-tools' 'platforms;android-37.2' 'build-tools;37.0.0' 'ndk;30.0.16248370' 'cmake;4.1.2' && \
    chmod -R a+rX "${ANDROID_HOME}"

# Builds run as the host user, so output files keep their owner. Tools such as
# ssh-keygen need that UID in /etc/passwd, so the entrypoint adds it (the
# OpenShift pattern for arbitrary UIDs). This image is only for builds.
RUN chmod a+w /etc/passwd && \
    printf '%s\n' '#!/bin/sh' \
        'id -un >/dev/null 2>&1 || echo "builder:x:$(id -u):$(id -g):builder:${HOME:-/tmp}:/bin/sh" >> /etc/passwd' \
        'exec "$@"' > /usr/local/bin/entrypoint && \
    chmod 755 /usr/local/bin/entrypoint

# Go, for the Tailscale library (native/build-tailscale).
ENV PATH="/usr/local/go/bin:${PATH}"
RUN curl --retry 3 -fsSLo /tmp/go.tar.gz https://go.dev/dl/go1.27.4.linux-amd64.tar.gz && \
    echo '7226736c2339719cda28fbf3a54d71aa63bcefe376e98cef00034268dab24840  /tmp/go.tar.gz' | sha256sum -c - && \
    tar xzf /tmp/go.tar.gz -C /usr/local && \
    rm /tmp/go.tar.gz

# Zig, for the Ghostty terminal library (native/build-ghostty). libghostty-vt 1.1 needs Zig 0.17.
ENV PATH="/opt/zig:${PATH}"
RUN curl --retry 3 -fsSLo /tmp/zig.tar.xz https://ziglang.org/download/0.17.1/zig-x86_64-linux-0.17.1.tar.xz && \
    echo '3581863e3cbcfd0fce0efc682ce7e9e93da96668a977791d356a26d2a7e9b17a  /tmp/zig.tar.xz' | sha256sum -c - && \
    mkdir /opt/zig && \
    tar xJf /tmp/zig.tar.xz -C /opt/zig --strip-components=1 && \
    rm /tmp/zig.tar.xz

ENTRYPOINT ["/usr/local/bin/entrypoint"]
WORKDIR /project
