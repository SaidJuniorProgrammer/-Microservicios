package com.upse.pedidos.repository;

import com.upse.pedidos.model.Pedido;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public interface PedidoRepository extends JpaRepository<Pedido, Long> {
    Optional<Pedido> findByNumeroPedido(String numeroPedido);
    List<Pedido> findByCliente(String cliente);

    /** Bloqueo de fila para serializar las transiciones de la Saga de un mismo pedido. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Pedido p where p.numeroPedido = :numero")
    Optional<Pedido> bloquearPorNumero(@Param("numero") String numero);

    @Query(value = "SELECT inet_server_addr() AS ip, inet_server_port() AS port, pg_is_in_recovery() AS is_replica, current_database() AS db_name", nativeQuery = true)
    Map<String, Object> getPostgresNodeInfo();
}
