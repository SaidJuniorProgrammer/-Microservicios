package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"strings"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	pb "servicio-logistica/gen/logisticav1"
)

type logisticaServer struct {
	pb.UnimplementedLogisticaServiceServer
	db *pgxpool.Pool
}

func normalizarCiudad(c string) string {
	return strings.ToUpper(strings.TrimSpace(c))
}

// CotizarEnvio valida la cobertura de la ciudad destino y calcula el costo del envio.
// Persiste cada cotizacion (logistica_db.cotizaciones) para trazabilidad.
func (s *logisticaServer) CotizarEnvio(ctx context.Context, req *pb.CotizarEnvioRequest) (*pb.CotizarEnvioResponse, error) {
	ciudad := normalizarCiudad(req.GetCiudadDestino())
	if ciudad == "" {
		return nil, status.Error(codes.InvalidArgument, "ciudad_destino es obligatoria")
	}
	if req.GetCantidad() <= 0 {
		return nil, status.Error(codes.InvalidArgument, "cantidad debe ser mayor que cero")
	}

	resp := &pb.CotizarEnvioResponse{CotizacionId: "COT-" + strings.ToUpper(uuid.NewString()[:8])}

	var base, unidad int64
	var dias int32
	err := s.db.QueryRow(ctx,
		`SELECT zona, costo_base_centavos, costo_unidad_centavos, dias_estimados
		   FROM zonas_cobertura WHERE ciudad = $1`, ciudad).Scan(&resp.Zona, &base, &unidad, &dias)
	switch {
	case errors.Is(err, pgx.ErrNoRows):
		resp.Cobertura = false
		resp.Mensaje = fmt.Sprintf("sin cobertura de envio para %s", ciudad)
	case err != nil:
		log.Printf("correlationId=%s gRPC CotizarEnvio ERROR consultando zonas: %v", req.GetCorrelationId(), err)
		return nil, status.Error(codes.Unavailable, "base de datos de logistica no disponible")
	default:
		resp.Cobertura = true
		resp.CostoCentavos = base + unidad*int64(req.GetCantidad())
		resp.DiasEstimados = dias
		resp.Mensaje = fmt.Sprintf("envio a %s (%s) en %d dia(s)", ciudad, resp.Zona, dias)
	}

	if _, err := s.db.Exec(ctx,
		`INSERT INTO cotizaciones (id, correlation_id, ciudad, cantidad, cobertura, costo_centavos)
		 VALUES ($1,$2,$3,$4,$5,$6)`,
		resp.CotizacionId, req.GetCorrelationId(), ciudad, req.GetCantidad(), resp.Cobertura, resp.CostoCentavos); err != nil {
		log.Printf("correlationId=%s gRPC CotizarEnvio ERROR guardando cotizacion: %v", req.GetCorrelationId(), err)
		return nil, status.Error(codes.Unavailable, "no se pudo registrar la cotizacion")
	}

	log.Printf("correlationId=%s gRPC CotizarEnvio ciudad=%s cantidad=%d -> cobertura=%t costoCentavos=%d cotizacionId=%s",
		req.GetCorrelationId(), ciudad, req.GetCantidad(), resp.Cobertura, resp.CostoCentavos, resp.CotizacionId)
	return resp, nil
}
