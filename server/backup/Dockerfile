# Scheduled, client-side encrypted Postgres backups to S3-compatible storage. The base image's
# pg_dump/pg_restore match the server's Postgres major version; age encrypts, rclone talks S3, supercronic schedules.
# Pinned by digest, as the server's base images are; bump it deliberately.
FROM postgres:18-alpine@sha256:8b91ad9fee480dd9c050dd82285299bd6922db2a7cf19afb00fdb936ec561ce5

ARG TARGETARCH
ARG SUPERCRONIC_VERSION=v0.2.52
ARG SUPERCRONIC_SHA256_AMD64=e618162b8c48b42027460defcfebf68349011c99c65e263a9965623a035be48f
ARG SUPERCRONIC_SHA256_ARM64=24b5a952bd025cb4d49f900b9c68e3d7c525e155296b08457cb9bc6514be2a1d

RUN apk add --no-cache age rclone ca-certificates \
    && case "$TARGETARCH" in \
         amd64) sha="$SUPERCRONIC_SHA256_AMD64" ;; \
         arm64) sha="$SUPERCRONIC_SHA256_ARM64" ;; \
         *) echo "unsupported architecture: $TARGETARCH" >&2; exit 1 ;; \
       esac \
    && wget -q -O /usr/local/bin/supercronic \
         "https://github.com/aptible/supercronic/releases/download/${SUPERCRONIC_VERSION}/supercronic-linux-${TARGETARCH}" \
    && echo "$sha  /usr/local/bin/supercronic" | sha256sum -c - \
    && chmod 0755 /usr/local/bin/supercronic

COPY tortuga-backup.sh /usr/local/bin/tortuga-backup
RUN chmod 0755 /usr/local/bin/tortuga-backup

# The postgres user of the base image; nothing here needs root.
USER postgres
WORKDIR /tmp
ENTRYPOINT ["/usr/local/bin/tortuga-backup"]
CMD ["schedule"]
