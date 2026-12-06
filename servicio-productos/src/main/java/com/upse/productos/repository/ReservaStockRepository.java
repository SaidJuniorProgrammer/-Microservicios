package com.upse.productos.repository;

import com.upse.productos.model.ReservaStock;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface ReservaStockRepository extends JpaRepository<ReservaStock, Long> {

    Optional<ReservaStock> findByNumeroPedido(String numeroPedido);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ReservaStock r where r.numeroPedido = :numeroPedido")
    Optional<ReservaStock> bloquearPorNumeroPedido(@Param("numeroPedido") String numeroPedido);
}
