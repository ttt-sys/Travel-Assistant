FROM node:24-alpine
WORKDIR /app
COPY report.mjs runner.mjs ./
USER 65532:65532
ENTRYPOINT ["node", "/app/runner.mjs"]
