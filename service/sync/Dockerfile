# Krex sync server: the watch-party WebSocket server, scoped by Plex server.
# Build context: service/sync (see compose.yaml).

# --- dependencies ---------------------------------------------------------------------------------
FROM node:24.22.3-bookworm-slim AS deps
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts --no-audit --no-fund

# --- runtime --------------------------------------------------------------------------------------
FROM node:24.22.3-bookworm-slim
LABEL org.opencontainers.image.title="krex-sync" \
      org.opencontainers.image.description="Krex watch-party sync server" \
      org.opencontainers.image.vendor="KruxSYS"
ENV NODE_ENV=production \
    DATA_DIR=/data \
    PORT=8765
WORKDIR /app
COPY --from=deps /app/node_modules ./node_modules
COPY package.json ./
COPY src/ ./src/
# The named volume is mounted here; create it owned by the runtime user so a fresh volume inherits that.
RUN mkdir -p /data && chown 1000:1000 /data
# uid 1000 is the image's "node" user.
USER 1000
EXPOSE 8765
VOLUME ["/data"]
HEALTHCHECK --interval=15s --timeout=5s --start-period=10s --retries=3 \
  CMD ["node", "-e", "require('node:http').get('http://127.0.0.1:8765/health',r=>process.exit(r.statusCode===200?0:1)).on('error',()=>process.exit(1))"]
CMD ["node", "src/index.js"]
