#!/bin/sh
# Regenera el codigo Go a partir de ../proto/logistica.proto usando un contenedor
# (no requiere protoc instalado). Ejecutar desde la raiz del repositorio:
#   docker run --rm -v "${PWD}:/work" -w /work golang:1.23-alpine sh servicio-logistica/generate.sh
set -e
apk add --no-cache protobuf protobuf-dev >/dev/null
go install google.golang.org/protobuf/cmd/protoc-gen-go@v1.34.2
go install google.golang.org/grpc/cmd/protoc-gen-go-grpc@v1.4.0
export PATH="$PATH:$(go env GOPATH)/bin"
protoc -I proto \
  --go_out=servicio-logistica/gen/logisticav1 --go_opt=paths=source_relative \
  --go-grpc_out=servicio-logistica/gen/logisticav1 --go-grpc_opt=paths=source_relative \
  proto/logistica.proto
echo "Codigo generado en servicio-logistica/gen/logisticav1"
