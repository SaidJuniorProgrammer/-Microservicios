package main

import (
	"context"
	"fmt"
	"log"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

type DBConfig struct {
	Host, Port, Name, User, Password string
}

func (c DBConfig) url(db string) string {
	return fmt.Sprintf("postgres://%s:%s@%s:%s/%s?sslmode=disable", c.User, c.Password, c.Host, c.Port, db)
}

const schema = `
CREATE TABLE IF NOT EXISTS zonas_cobertura (
    ciudad                 TEXT PRIMARY KEY,
    zona                   TEXT    NOT NULL,
    costo_base_centavos    BIGINT  NOT NULL,
    costo_unidad_centavos  BIGINT  NOT NULL,
    dias_estimados         INT     NOT NULL,
    cupo_diario            INT     NOT NULL,
    cupo_usado             INT     NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS cotizaciones (
    id              TEXT PRIMARY KEY,
    correlation_id  TEXT,
    ciudad          TEXT        NOT NULL,
    cantidad        INT         NOT NULL,
    cobertura       BOOLEAN     NOT NULL,
    costo_centavos  BIGINT      NOT NULL,
    creada_en       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS envios (
    id                     BIGSERIAL PRIMARY KEY,
    numero_pedido          TEXT        NOT NULL UNIQUE,
    numero_guia            TEXT,
    ciudad                 TEXT        NOT NULL,
    cantidad               INT         NOT NULL,
    zona                   TEXT,
    estado                 TEXT        NOT NULL,      -- PROGRAMADO | RECHAZADO
    motivo                 TEXT,
    fecha_estimada         DATE,
    evento_respuesta_id    TEXT        NOT NULL,      -- eventId de EnvioProgramado/EnvioFallido
    evento_respuesta_tipo  TEXT        NOT NULL,
    evento_respuesta       JSONB       NOT NULL,      -- sobre completo, para republicarlo identico
    creado_en              TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS mensajes_procesados (
    event_id        TEXT PRIMARY KEY,
    event_type      TEXT        NOT NULL,
    correlation_id  TEXT        NOT NULL,
    occurred_at     TIMESTAMPTZ,
    payload         JSONB,
    procesado_en    TIMESTAMPTZ NOT NULL DEFAULT now()
);
INSERT INTO zonas_cobertura (ciudad, zona, costo_base_centavos, costo_unidad_centavos, dias_estimados, cupo_diario) VALUES
    ('SANTA ELENA', 'COSTA-PENINSULA', 250, 50, 1, 200),
    ('LA LIBERTAD', 'COSTA-PENINSULA', 250, 50, 1, 200),
    ('SALINAS',     'COSTA-PENINSULA', 300, 50, 1, 200),
    ('GUAYAQUIL',   'COSTA',           400, 75, 2, 200),
    ('MANTA',       'COSTA',           500, 75, 2, 200),
    ('QUITO',       'SIERRA',          700, 100, 3, 200),
    ('CUENCA',      'SIERRA',          700, 100, 3, 200),
    -- Ruta con cobertura pero SIN cupo de despacho: la cotizacion es valida, pero la
    -- programacion del envio falla (dispara la compensacion de la Saga, prueba P07-b).
    ('LOJA',        'SIERRA-SUR',      900, 120, 4, 0)
ON CONFLICT (ciudad) DO NOTHING;
`

// openDB crea la base logistica_db si no existe, aplica el esquema y devuelve el pool.
func openDB(ctx context.Context, cfg DBConfig) (*pgxpool.Pool, error) {
	var lastErr error
	for i := 0; i < 30; i++ {
		if err := ensureDatabase(ctx, cfg); err != nil {
			lastErr = err
			log.Printf("esperando a PostgreSQL (%v)...", err)
			time.Sleep(2 * time.Second)
			continue
		}
		pool, err := pgxpool.New(ctx, cfg.url(cfg.Name))
		if err != nil {
			return nil, err
		}
		if _, err := pool.Exec(ctx, schema); err != nil {
			pool.Close()
			return nil, fmt.Errorf("aplicando esquema: %w", err)
		}
		log.Printf("base de datos %s lista", cfg.Name)
		return pool, nil
	}
	return nil, lastErr
}

func ensureDatabase(ctx context.Context, cfg DBConfig) error {
	conn, err := pgx.Connect(ctx, cfg.url("postgres"))
	if err != nil {
		return err
	}
	defer conn.Close(ctx)
	var exists bool
	if err := conn.QueryRow(ctx, "SELECT EXISTS(SELECT 1 FROM pg_database WHERE datname=$1)", cfg.Name).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		if _, err := conn.Exec(ctx, "CREATE DATABASE "+pgx.Identifier{cfg.Name}.Sanitize()); err != nil {
			return err
		}
		log.Printf("base de datos %s creada", cfg.Name)
	}
	return nil
}
