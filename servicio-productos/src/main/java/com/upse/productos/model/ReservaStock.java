package com.upse.productos.model;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * Reserva de inventario asociada a un pedido (paso 1 de la Saga).
 * La compensacion (liberar) devuelve el stock y deja la reserva en estado LIBERADA.
 * numeroPedido es unico: reservar o liberar dos veces el mismo pedido no duplica efectos.
 */
@Entity
@Table(name = "reservas_stock")
public class ReservaStock {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String numeroPedido;

    @Column(nullable = false)
    private String productoCodigo;

    @Column(nullable = false)
    private Integer cantidad;

    /** ACTIVA | LIBERADA */
    @Column(nullable = false)
    private String estado;

    private String motivoLiberacion;

    @Column(nullable = false)
    private LocalDateTime creadaEn;

    private LocalDateTime liberadaEn;

    public ReservaStock() {}

    public ReservaStock(String numeroPedido, String productoCodigo, int cantidad) {
        this.numeroPedido = numeroPedido;
        this.productoCodigo = productoCodigo;
        this.cantidad = cantidad;
        this.estado = "ACTIVA";
        this.creadaEn = LocalDateTime.now();
    }

    public Long getId() { return id; }
    public String getNumeroPedido() { return numeroPedido; }
    public String getProductoCodigo() { return productoCodigo; }
    public Integer getCantidad() { return cantidad; }
    public String getEstado() { return estado; }
    public void setEstado(String estado) { this.estado = estado; }
    public String getMotivoLiberacion() { return motivoLiberacion; }
    public void setMotivoLiberacion(String motivoLiberacion) { this.motivoLiberacion = motivoLiberacion; }
    public LocalDateTime getCreadaEn() { return creadaEn; }
    public LocalDateTime getLiberadaEn() { return liberadaEn; }
    public void setLiberadaEn(LocalDateTime liberadaEn) { this.liberadaEn = liberadaEn; }
}
