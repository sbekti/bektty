FROM debian:bookworm-slim AS compile
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl build-essential cmake ninja-build pkg-config bison libevent-dev libncurses-dev libssl-dev zlib1g-dev libsodium-dev libprotobuf-dev protobuf-compiler libunwind-dev
WORKDIR /build
RUN mkdir tmux et && curl -fsSL https://github.com/tmux/tmux/releases/download/3.6a/tmux-3.6a.tar.gz | tar -xz -C tmux --strip-components=1 && \
    cd tmux && ./configure --prefix=/usr/local && make -j2 && make install
RUN curl -fsSLo /et.deb https://mistertea.github.io/debian-et/debian-source/pool/main/e/et/et_7.1.1-bookworm1_amd64.deb && \
    echo 'b18006b9ddc9948d6ffc9bea95cd8f8af3daef2c50405f6949052570060e691e  /et.deb' | sha256sum -c -

FROM debian:bookworm-slim
COPY --from=compile /et.deb /tmp/et.deb
RUN apt-get update && apt-get install -y --no-install-recommends openssh-server libevent-core-2.1-7 libtinfo6 ncurses-term /tmp/et.deb && rm -rf /var/lib/apt/lists/* /tmp/et.deb
COPY --from=compile /usr/local/bin/tmux /usr/local/bin/tmux
RUN useradd -m -s /bin/bash terminal && mkdir -p /run/sshd
ENTRYPOINT ["/bin/sh","-ec","test -n \"$TERMINAL_TEST_PASSWORD\"; printf 'terminal:%s\\n' \"$TERMINAL_TEST_PASSWORD\" | chpasswd; ssh-keygen -A; etserver & exec /usr/sbin/sshd -D -e -o PasswordAuthentication=yes -o PermitRootLogin=no"]
