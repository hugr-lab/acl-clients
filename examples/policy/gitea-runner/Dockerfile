# A runner of Gitea Actions that has hugr-policy: its jobs run in the pod itself (the label's `host`), with the pod's
# identity.
FROM gitea/runner:6.2.1 AS runner

FROM python:3.12-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl git && rm -rf /var/lib/apt/lists/*
ARG HUGR_ACL="hugr-acl[policy]"
RUN pip install --no-cache-dir "$HUGR_ACL"
COPY --from=runner /usr/local/bin/gitea-runner /usr/local/bin/run.sh /usr/local/bin/
COPY config.yaml /etc/gitea-runner/config.yaml
RUN useradd --uid 1000 --create-home runner && mkdir /data && chown runner /data
USER 1000
ENV CONFIG_FILE=/etc/gitea-runner/config.yaml
ENTRYPOINT ["/usr/local/bin/run.sh"]
