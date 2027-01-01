FROM node:26.15.1-alpine AS build
WORKDIR /app
ENV NODE_OPTIONS=--max-old-space-size=6144
ARG RUN_TESTS=false
COPY admin-ui/package.json admin-ui/package-lock.json ./
RUN npm install --global "$(node -p "require('./package.json').packageManager")"
RUN npm ci
COPY admin-ui/ ./
RUN if [ "$RUN_TESTS" = "true" ]; then CI=1 node ./scripts/run-vitest.mjs run --pool threads --maxWorkers=1; fi
RUN npm run build

FROM nginx:1.31.11-alpine
RUN apk upgrade --no-cache
# Keep public configuration readable by UID 101 even with a 0600 source file.
COPY --chmod=0444 admin-ui/nginx-main.conf /etc/nginx/nginx.conf
COPY --chmod=0444 admin-ui/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
USER 101:101
EXPOSE 8080 8443
