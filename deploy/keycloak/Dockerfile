# syntax=docker/dockerfile:1
# The Keycloak image of the auth profile (M1-2). Compose builds it from this directory:
#   docker build -t hookferry-keycloak:local deploy/keycloak
# The base image is pinned to a version tag and its multi-platform index digest. To update it, resolve the new tag's
# digest (docker buildx imagetools inspect quay.io/keycloak/keycloak:<tag>) and replace both, in both stages.

# Keycloak's documented production build: the build-time options are fixed here, so the server starts with --optimized
# and does not rebuild itself at every start.
FROM quay.io/keycloak/keycloak:26.8.2@sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3 AS build
ENV KC_DB=postgres \
    KC_HEALTH_ENABLED=true \
    KC_HTTP_RELATIVE_PATH=/auth
RUN /opt/keycloak/bin/kc.sh build

FROM quay.io/keycloak/keycloak:26.8.2@sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3
COPY --from=build /opt/keycloak/ /opt/keycloak/
# The hookferry realm, imported by start --import-realm when it does not exist yet: a realm that exists is never
# changed by it, so a later edit of this file reaches only new installs.
COPY realm/hookferry.json /opt/keycloak/data/import/hookferry.json
# One Keycloak node: its caches stay in this process instead of forming a cluster.
ENV KC_CACHE=local
# The image's own unprivileged user, keycloak (UID 1000).
USER 1000
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
CMD ["start", "--optimized"]
