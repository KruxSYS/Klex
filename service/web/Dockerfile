# Krex web front: the landing site, the web player and the WebSocket proxy, on unprivileged nginx (uid 101).
# Build context: service/web (see compose.yaml). The APKs are not in the image: /srv/downloads is a bind mount.
FROM nginxinc/nginx-unprivileged:1.30.6-alpine

LABEL org.opencontainers.image.title="krex-web" \
      org.opencontainers.image.description="Krex landing site, web player and WebSocket proxy" \
      org.opencontainers.image.vendor="KruxSYS"

COPY nginx/default.conf /etc/nginx/conf.d/default.conf
COPY site/ /srv/site/
COPY player/ /srv/player/

USER 101
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD ["wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8080/healthz"]
