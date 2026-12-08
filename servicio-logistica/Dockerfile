FROM golang:1.23-alpine AS builder
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 go build -o /out/servicio-logistica .

FROM alpine:3.20
RUN adduser -D -H app
USER app
COPY --from=builder /out/servicio-logistica /usr/local/bin/servicio-logistica
EXPOSE 50051
ENTRYPOINT ["servicio-logistica"]
