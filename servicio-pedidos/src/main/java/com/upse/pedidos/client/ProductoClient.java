package com.upse.pedidos.client;

import com.upse.pedidos.client.dto.ProductoDto;

import java.util.Map;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(name = "servicio-productos")
public interface ProductoClient {

    @GetMapping("/api/productos/codigo/{codigo}")
    ProductoDto obtenerPorCodigo(@PathVariable("codigo") String codigo);

    @PutMapping("/api/productos/{codigo}/descontar-stock")
    ProductoDto descontarStock(@PathVariable("codigo") String codigo, @RequestParam("cantidad") int cantidad);

    /** Paso 1 de la Saga: reserva idempotente de stock por numero de pedido. */
    @PostMapping("/api/productos/{codigo}/reservas")
    Map<String, Object> reservarStock(@PathVariable("codigo") String codigo, @RequestParam("cantidad") int cantidad,
                                      @RequestParam("numeroPedido") String numeroPedido);

    /** Compensacion: libera la reserva y devuelve el stock (idempotente). */
    @PostMapping("/api/productos/reservas/{numeroPedido}/liberar")
    Map<String, Object> liberarReserva(@PathVariable("numeroPedido") String numeroPedido, @RequestParam("motivo") String motivo);
}
