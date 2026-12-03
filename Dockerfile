FROM eclipse-temurin:17-jdk-jammy@sha256:8fa8154a51eb54bcc7d2579576ed1003beeb81e1efd6b9b2e2bee92d3e42ece3
RUN apt-get update && apt-get install -y --no-install-recommends curl unzip zip python3 git ca-certificates pkg-config make autoconf automake libtool build-essential openssh-client && rm -rf /var/lib/apt/lists/*
ENV ANDROID_HOME=/opt/android-sdk
ENV PATH="/opt/android-sdk/cmdline-tools/19.0/bin:/opt/android-sdk/platform-tools:/opt/android-sdk/cmake/3.31.6/bin:${PATH}"
RUN curl --retry 3 -fsSLo /tmp/android-tools.zip https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip && \
    echo '5fdcc763663eefb86a5b8879697aa6088b041e70  /tmp/android-tools.zip' | sha1sum -c - && \
    mkdir -p /opt/android-sdk/cmdline-tools && unzip -q /tmp/android-tools.zip -d /tmp && \
    mv /tmp/cmdline-tools /opt/android-sdk/cmdline-tools/19.0 && rm /tmp/android-tools.zip && \
    (yes || true) | sdkmanager --licenses >/dev/null && \
    sdkmanager 'platform-tools' 'platforms;android-36' 'build-tools;36.0.0' 'ndk;28.2.13676358' 'cmake;3.31.6' && \
    chmod -R a+rX /opt/android-sdk
RUN sdkmanager 'platforms;android-37.0' && chmod -R a+rX /opt/android-sdk/platforms/android-37.0
WORKDIR /project
