# 仅供本地后续附件开发：官方社区源码固定版本；遵循源码中的AGPLv3许可证。
FROM golang:1.24 AS build
ENV CGO_ENABLED=0
RUN go install github.com/minio/minio@RELEASE.2025-10-15T17-29-55Z
FROM alpine:3.22
RUN apk add --no-cache ca-certificates curl && addgroup -S storage && adduser -S storage -G storage && mkdir /data && chown storage:storage /data
COPY --from=build /go/bin/minio /usr/local/bin/minio
USER storage
EXPOSE 9000 9001
ENTRYPOINT ["minio"]
