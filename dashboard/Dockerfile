# syntax=docker/dockerfile:1
# Step 34: build the page with the dev dependencies, run only the server
# (node:http, no runtime dependencies) and the built files.

FROM node:26-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY index.html tsconfig.json vite.config.ts ./
COPY public public
COPY src src
RUN npm run build

FROM node:26-alpine
WORKDIR /app
ENV NODE_ENV=production HOST=0.0.0.0 PORT=3000 STATIC_DIR=/app/dist RESULTS_DIR=/results
COPY server server
COPY --from=build /app/dist dist
USER node
EXPOSE 3000
CMD ["node", "server/server.mjs"]
