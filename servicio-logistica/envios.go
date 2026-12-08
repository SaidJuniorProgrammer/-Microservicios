package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

type dbPool = *pgxpool.Pool

type envioSolicitado struct {
	NumeroPedido  string `json:"numeroPedido"`
	CiudadDestino string `json:"ciudadDestino"`
	Cantidad      int    `json:"cantidad"`
	CotizacionID  string `json:"cotizacionId"`
}

func validarEnvioSolicitado(env envelope) (envioSolicitado, error) {
	var cmd envioSolicitado
	if env.EventID == "" || env.CorrelationID == "" {
		return cmd, permanentError{"sobre invalido: faltan eventId o correlationId"}
	}
	if env.EventType != "EnvioSolicitado" {
		return cmd, permanentError{"tipo de mensaje no soportado: " + env.EventType}
	}
	if err := json.Unmarshal(env.Payload, &cmd); err != nil {
		return cmd, permanentError{"payload invalido: " + err.Error()}
	}
	if cmd.NumeroPedido == "" || strings.TrimSpace(cmd.CiudadDestino) == "" || cmd.Cantidad <= 0 {
		return cmd, permanentError{"payload incompleto: numeroPedido, ciudadDestino y cantidad>0 son obligatorios"}
	}
	return cmd, nil
}

func nuevoEvento(tipo, correlationID string, payload any) (envelope, error) {
	raw, err := json.Marshal(payload)
	if err != nil {
		return envelope{}, err
	}
	return envelope{
		EventID:       uuid.NewString(),
		EventType:     tipo,
		OccurredAt:    time.Now().UTC().Format(time.RFC3339Nano),
		CorrelationID: correlationID,
		Source:        "servicio-logistica",
		Payload:       raw,
	}, nil
}

// procesarEnvioSolicitado ejecuta, en UNA transaccion local:
//  1. registro del mensaje en mensajes_procesados (idempotencia por eventId),
//  2. reserva de cupo de despacho en la ciudad (SELECT ... FOR UPDATE),
//  3. creacion del envio con el evento de respuesta que se publicara.
//
// Si el pedido ya tiene envio (mensaje duplicado o comando reenviado) no repite el
// efecto: devuelve la respuesta guardada, con el MISMO eventId.
func procesarEnvioSolicitado(ctx context.Context, db dbPool, env envelope, cmd envioSolicitado) (envelope, bool, error) {
	tx, err := db.Begin(ctx)
	if err != nil {
		return envelope{}, false, err
	}
	defer tx.Rollback(ctx)

	occurred, perr := time.Parse(time.RFC3339Nano, env.OccurredAt)
	var occurredAt any = occurred
	if perr != nil {
		occurredAt = nil
	}
	if _, err := tx.Exec(ctx,
		`INSERT INTO mensajes_procesados (event_id, event_type, correlation_id, occurred_at, payload)
		 VALUES ($1,$2,$3,$4,$5) ON CONFLICT (event_id) DO NOTHING`,
		env.EventID, env.EventType, env.CorrelationID, occurredAt, []byte(env.Payload)); err != nil {
		return envelope{}, false, err
	}

	var guardada []byte
	err = tx.QueryRow(ctx, `SELECT evento_respuesta FROM envios WHERE numero_pedido=$1`, cmd.NumeroPedido).Scan(&guardada)
	if err == nil {
		var resp envelope
		if err := json.Unmarshal(guardada, &resp); err != nil {
			return envelope{}, false, err
		}
		return resp, true, tx.Commit(ctx)
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		return envelope{}, false, err
	}

	ciudad := normalizarCiudad(cmd.CiudadDestino)
	var zona string
	var dias, cupo, usado int
	err = tx.QueryRow(ctx,
		`SELECT zona, dias_estimados, cupo_diario, cupo_usado FROM zonas_cobertura WHERE ciudad=$1 FOR UPDATE`,
		ciudad).Scan(&zona, &dias, &cupo, &usado)

	var resp envelope
	var estado, motivo, guia string
	var fecha any
	switch {
	case errors.Is(err, pgx.ErrNoRows):
		estado, motivo = "RECHAZADO", "sin cobertura de envio para "+ciudad
	case err != nil:
		return envelope{}, false, err
	case usado >= cupo:
		estado, motivo = "RECHAZADO", fmt.Sprintf("cupo de despacho agotado para %s (%d/%d)", ciudad, usado, cupo)
	default:
		estado = "PROGRAMADO"
		guia = "GUIA-" + strings.ToUpper(uuid.NewString()[:8])
		f := time.Now().UTC().AddDate(0, 0, dias)
		fecha = f
		if _, err := tx.Exec(ctx, `UPDATE zonas_cobertura SET cupo_usado = cupo_usado + 1 WHERE ciudad=$1`, ciudad); err != nil {
			return envelope{}, false, err
		}
	}

	if estado == "PROGRAMADO" {
		resp, err = nuevoEvento("EnvioProgramado", env.CorrelationID, map[string]any{
			"numeroPedido":  cmd.NumeroPedido,
			"numeroGuia":    guia,
			"zona":          zona,
			"fechaEstimada": fecha.(time.Time).Format("2006-01-02"),
		})
	} else {
		resp, err = nuevoEvento("EnvioFallido", env.CorrelationID, map[string]any{
			"numeroPedido": cmd.NumeroPedido,
			"motivo":       motivo,
		})
	}
	if err != nil {
		return envelope{}, false, err
	}
	respJSON, _ := json.Marshal(resp)
	if _, err := tx.Exec(ctx,
		`INSERT INTO envios (numero_pedido, numero_guia, ciudad, cantidad, zona, estado, motivo, fecha_estimada,
		                     evento_respuesta_id, evento_respuesta_tipo, evento_respuesta)
		 VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)`,
		cmd.NumeroPedido, nullIfEmpty(guia), ciudad, cmd.Cantidad, nullIfEmpty(zona), estado, nullIfEmpty(motivo), fecha,
		resp.EventID, resp.EventType, respJSON); err != nil {
		return envelope{}, false, err
	}
	if err := tx.Commit(ctx); err != nil {
		return envelope{}, false, err
	}
	log.Printf("correlationId=%s eventId=%s ENVIO %s pedido=%s ciudad=%s guia=%s motivo=%q (commit OK)",
		env.CorrelationID, env.EventID, estado, cmd.NumeroPedido, ciudad, guia, motivo)
	return resp, false, nil
}

func nullIfEmpty(s string) any {
	if s == "" {
		return nil
	}
	return s
}
