FROM android-terminal-build:1
RUN apt-get update && apt-get install -y --no-install-recommends libgl1 libnss3 libx11-6 libxcb1 libxcomposite1 libxcursor1 libxi6 libxrender1 libxtst6 libpulse0 libvulkan1 && rm -rf /var/lib/apt/lists/*
RUN sdkmanager 'emulator' 'system-images;android-36;google_apis;x86_64' >/tmp/sdk-emulator.log 2>&1
ENV PATH="/opt/android-sdk/emulator:${PATH}"
RUN printf 'no\n' | avdmanager create avd -n terminal-api36 -k 'system-images;android-36;google_apis;x86_64' -d pixel_tablet
ENTRYPOINT ["emulator","@terminal-api36","-no-window","-no-audio","-no-snapshot","-no-boot-anim","-gpu","swiftshader_indirect","-no-metrics","-accel","on"]
