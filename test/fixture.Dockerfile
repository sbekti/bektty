# Disposable test host: OpenSSH, tmux 3.6a, and Eternal Terminal 7.1.1.
FROM debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e AS compile
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl build-essential pkg-config bison libevent-dev libncurses-dev
WORKDIR /build
RUN curl -fsSLo /tmux.tar.gz https://github.com/tmux/tmux/releases/download/3.6a/tmux-3.6a.tar.gz && \
    echo 'b6d8d9c76585db8ef5fa00d4931902fa4b8cbe8166f528f44fc403961a3f3759  /tmux.tar.gz' | sha256sum -c - && \
    mkdir tmux && tar -xzf /tmux.tar.gz -C tmux --strip-components=1 && \
    cd tmux && ./configure --prefix=/usr/local && make -j2 && make install
RUN curl -fsSLo /et.deb https://mistertea.github.io/debian-et/debian-source/pool/main/e/et/et_7.1.1-bookworm1_amd64.deb && \
    echo 'b18006b9ddc9948d6ffc9bea95cd8f8af3daef2c50405f6949052570060e691e  /et.deb' | sha256sum -c -

FROM debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e
COPY --from=compile /et.deb /tmp/et.deb
RUN apt-get update && apt-get install -y --no-install-recommends openssh-server libevent-core-2.1-7 libtinfo6 ncurses-term /tmp/et.deb && rm -rf /var/lib/apt/lists/* /tmp/et.deb
COPY --from=compile /usr/local/bin/tmux /usr/local/bin/tmux
RUN useradd -m -s /bin/bash terminal && mkdir -p /run/sshd
ENTRYPOINT ["/bin/sh","-ec","test -n \"$BEKTTY_TEST_PASSWORD\"; printf 'terminal:%s\\n' \"$BEKTTY_TEST_PASSWORD\" | chpasswd; ssh-keygen -A; etserver & exec /usr/sbin/sshd -D -e -o PasswordAuthentication=yes -o PermitRootLogin=no"]
