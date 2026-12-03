# Disposable test host: OpenSSH, tmux 3.8, and Eternal Terminal 7.1.1.
FROM debian:trixie-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0 AS compile
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl build-essential pkg-config bison libevent-dev libncurses-dev
WORKDIR /build
RUN curl -fsSLo /tmux.tar.gz https://github.com/tmux/tmux/releases/download/3.8/tmux-3.8.tar.gz && \
    echo 'e79c699c7e949dccd0a4a125e17b8d1261e311b16979dbc8eb34542f3966d82e  /tmux.tar.gz' | sha256sum -c - && \
    mkdir tmux && tar -xzf /tmux.tar.gz -C tmux --strip-components=1 && \
    cd tmux && ./configure --prefix=/usr/local && make -j2 && make install
RUN curl -fsSLo /et.deb https://mistertea.github.io/debian-et/debian-source/pool/main/e/et/et_7.1.1-trixie1_amd64.deb && \
    echo 'becf7c7fd57b72d609a83c6918693713ef7f716077f99d6991db737fba252b7b  /et.deb' | sha256sum -c -

FROM debian:trixie-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0
COPY --from=compile /et.deb /tmp/et.deb
RUN apt-get update && apt-get install -y --no-install-recommends openssh-server libevent-core-2.1-7t64 libtinfo6 ncurses-term /tmp/et.deb && rm -rf /var/lib/apt/lists/* /tmp/et.deb
COPY --from=compile /usr/local/bin/tmux /usr/local/bin/tmux
RUN useradd -m -s /bin/bash terminal && mkdir -p /run/sshd
ENTRYPOINT ["/bin/sh","-ec","test -n \"$BEKTTY_TEST_PASSWORD\"; printf 'terminal:%s\\n' \"$BEKTTY_TEST_PASSWORD\" | chpasswd; ssh-keygen -A; etserver & exec /usr/sbin/sshd -D -e -o PasswordAuthentication=yes -o PermitRootLogin=no"]
