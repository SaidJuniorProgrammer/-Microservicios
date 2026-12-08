// Servicio C (Go) - Logistica.
//
// Responsabilidad de negocio: cobertura de envios por ciudad, cotizacion de costos y
// programacion de despachos (con cupo diario por ciudad). Es la autoridad de los datos
// de logistica_db (zonas_cobertura, cotizaciones, envios, mensajes_procesados).
//
//   - gRPC (sincrono):   LogisticaService/CotizarEnvio  <- invocado por servicio-pedidos (Java)
//   - RabbitMQ (asinc.): consume EnvioSolicitado (cola logistica.envios),
//     publica EnvioProgramado / EnvioFallido (exchange ecommerce.events)
package main

import (
	"context"
	"log"
	"net"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"

	amqp "github.com/rabbitmq/amqp091-go"

	"google.golang.org/grpc"
	"google.golang.org/grpc/health"
	healthpb "google.golang.org/grpc/health/grpc_health_v1"
	"google.golang.org/grpc/reflection"

	pb "servicio-logistica/gen/logisticav1"
)

func env(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

// rabbitURI arma la URI del broker. Con RABBITMQ_TLS=true se usa AMQPS (TLS); por defecto
// AMQP sin cifrar, valido solo dentro de la red privada de Docker Compose (ver README).
func rabbitURI() string {
	tls := strings.EqualFold(env("RABBITMQ_TLS", "false"), "true")
	defPort, scheme := "5672", "amqp"
	if tls {
		defPort, scheme = "5671", "amqps"
	}
	port, err := strconv.Atoi(env("RABBITMQ_PORT", defPort))
	if err != nil {
		log.Fatalf("RABBITMQ_PORT invalido: %v", err)
	}
	return amqp.URI{
		Scheme:   scheme,
		Host:     env("RABBITMQ_HOST", "localhost"),
		Port:     port,
		Username: env("RABBITMQ_USER", "guest"),
		Password: env("RABBITMQ_PASSWORD", "guest"),
		Vhost:    "/",
	}.String()
}

func main() {
	log.SetFlags(log.LstdFlags | log.Lmicroseconds | log.LUTC)
	log.SetPrefix("[servicio-logistica] ")

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	db, err := openDB(ctx, DBConfig{
		Host:     env("DB_HOST", "localhost"),
		Port:     env("DB_PORT", "5432"),
		Name:     env("DB_NAME", "logistica_db"),
		User:     env("DB_USER", "postgres"),
		Password: env("DB_PASSWORD", "postgres_password"),
	})
	if err != nil {
		log.Fatalf("no se pudo inicializar la base de datos: %v", err)
	}
	defer db.Close()

	// Servidor gRPC
	port := env("GRPC_PORT", "50051")
	lis, err := net.Listen("tcp", ":"+port)
	if err != nil {
		log.Fatalf("no se pudo abrir el puerto gRPC %s: %v", port, err)
	}
	srv := grpc.NewServer()
	pb.RegisterLogisticaServiceServer(srv, &logisticaServer{db: db})
	hs := health.NewServer()
	hs.SetServingStatus("logistica.v1.LogisticaService", healthpb.HealthCheckResponse_SERVING)
	healthpb.RegisterHealthServer(srv, hs)
	reflection.Register(srv) // permite inspeccionar el contrato con grpcurl

	go func() {
		log.Printf("servidor gRPC escuchando en :%s (LogisticaService/CotizarEnvio)", port)
		if err := srv.Serve(lis); err != nil {
			log.Printf("servidor gRPC detenido: %v", err)
		}
	}()

	// Consumidor RabbitMQ (con reconexion automatica)
	go runConsumer(ctx, rabbitURI(), db)

	<-ctx.Done()
	log.Printf("apagando servicio-logistica...")
	srv.GracefulStop()
}
