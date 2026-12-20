FROM golang:1.24-alpine AS build
WORKDIR /src
COPY go.mod ./
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/appdist . \
 && mkdir -p /out/data

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/appdist /appdist
# 名前付きボリュームは初回作成時にこの所有者（nonroot=65532）を引き継ぐ
COPY --from=build --chown=65532:65532 /out/data /data
ENV DATA_DIR=/data LISTEN=:8080
EXPOSE 8080
USER 65532:65532
ENTRYPOINT ["/appdist"]
