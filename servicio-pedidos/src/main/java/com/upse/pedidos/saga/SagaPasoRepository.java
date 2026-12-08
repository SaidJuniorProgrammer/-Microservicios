package com.upse.pedidos.saga;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface SagaPasoRepository extends JpaRepository<SagaPaso, Long> {
    List<SagaPaso> findByNumeroPedidoOrderById(String numeroPedido);
}
