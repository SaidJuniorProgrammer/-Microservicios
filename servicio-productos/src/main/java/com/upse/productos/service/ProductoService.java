package com.upse.productos.service;

import com.upse.productos.model.Producto;
import com.upse.productos.model.ReservaStock;
import com.upse.productos.repository.ProductoRepository;
import com.upse.productos.repository.ReservaStockRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
public class ProductoService {

    private static final Logger log = LoggerFactory.getLogger(ProductoService.class);

    private final ProductoRepository repository;
    private final ReservaStockRepository reservaRepository;

    public ProductoService(ProductoRepository repository, ReservaStockRepository reservaRepository) {
        this.repository = repository;
        this.reservaRepository = reservaRepository;
    }

    @PostConstruct
    public void initData() {
        if (repository.count() == 0) {
            repository.save(new Producto("PROD-001", "Laptop Dell Latitude 5420", new BigDecimal("850.00"), 50, "Computadoras"));
            repository.save(new Producto("PROD-002", "Mouse Inalambrico Logitech MX", new BigDecimal("35.50"), 120, "Accesorios"));
            repository.save(new Producto("PROD-003", "Teclado Mecanico Redragon", new BigDecimal("55.00"), 80, "Accesorios"));
            repository.save(new Producto("PROD-004", "Monitor LG UltraWide 29", new BigDecimal("260.00"), 30, "Monitores"));
            repository.save(new Producto("PROD-005", "Audifonos Sony WH-1000XM4", new BigDecimal("299.99"), 45, "Audio"));
        }
    }

    public List<Producto> findAll() {
        return repository.findAll();
    }

    public Optional<Producto> findById(Long id) {
        return repository.findById(id);
    }

    public Optional<Producto> findByCodigo(String codigo) {
        return repository.findByCodigo(codigo);
    }

    @Transactional
    public Producto create(Producto producto) {
        return repository.save(producto);
    }

    @Transactional
    public Producto descontarStock(String codigo, int cantidad) {
        Producto prod = repository.findByCodigo(codigo)
                .orElseThrow(() -> new IllegalArgumentException("Producto no encontrado con codigo: " + codigo));

        if (prod.getStock() < cantidad) {
            throw new IllegalStateException("Stock insuficiente para " + prod.getNombre() + ". Disponible: " + prod.getStock() + ", Solicitado: " + cantidad);
        }

        prod.setStock(prod.getStock() - cantidad);
        return repository.save(prod);
    }

    /**
     * Paso 1 de la Saga: reserva (descuenta) stock para un pedido. Idempotente por numeroPedido:
     * si la reserva ya existe se devuelve sin volver a descontar.
     */
    @Transactional
    public ReservaStock reservarStock(String codigo, int cantidad, String numeroPedido) {
        var existente = reservaRepository.findByNumeroPedido(numeroPedido);
        if (existente.isPresent()) {
            log.info("[RESERVA] correlationId={} reserva ya existente ({}); no se descuenta de nuevo", numeroPedido, existente.get().getEstado());
            return existente.get();
        }
        if (cantidad <= 0) {
            throw new IllegalStateException("La cantidad debe ser mayor que cero");
        }
        Producto prod = repository.bloquearPorCodigo(codigo)
                .orElseThrow(() -> new IllegalArgumentException("Producto no encontrado con codigo: " + codigo));
        if (prod.getStock() < cantidad) {
            throw new IllegalStateException("Stock insuficiente para " + prod.getNombre() + ". Disponible: " + prod.getStock() + ", Solicitado: " + cantidad);
        }
        prod.setStock(prod.getStock() - cantidad);
        repository.save(prod);
        ReservaStock reserva = reservaRepository.save(new ReservaStock(numeroPedido, codigo, cantidad));
        log.info("[RESERVA] correlationId={} RESERVADO producto={} cantidad={} stockRestante={}", numeroPedido, codigo, cantidad, prod.getStock());
        return reserva;
    }

    /**
     * Compensacion de la Saga: libera la reserva y devuelve el stock. Idempotente:
     * una reserva ya LIBERADA no vuelve a sumar stock.
     */
    @Transactional
    public ReservaStock liberarReserva(String numeroPedido, String motivo) {
        ReservaStock reserva = reservaRepository.bloquearPorNumeroPedido(numeroPedido)
                .orElseThrow(() -> new IllegalArgumentException("No existe reserva para el pedido " + numeroPedido));
        if (!"ACTIVA".equals(reserva.getEstado())) {
            log.info("[RESERVA] correlationId={} reserva ya {}; la compensacion no se repite", numeroPedido, reserva.getEstado());
            return reserva;
        }
        Producto prod = repository.bloquearPorCodigo(reserva.getProductoCodigo())
                .orElseThrow(() -> new IllegalArgumentException("Producto no encontrado: " + reserva.getProductoCodigo()));
        prod.setStock(prod.getStock() + reserva.getCantidad());
        repository.save(prod);
        reserva.setEstado("LIBERADA");
        reserva.setMotivoLiberacion(motivo);
        reserva.setLiberadaEn(LocalDateTime.now());
        log.info("[RESERVA] correlationId={} LIBERADO producto={} cantidad={} stockActual={} motivo={}",
                numeroPedido, prod.getCodigo(), reserva.getCantidad(), prod.getStock(), motivo);
        return reservaRepository.save(reserva);
    }

    public java.util.Optional<ReservaStock> obtenerReserva(String numeroPedido) {
        return reservaRepository.findByNumeroPedido(numeroPedido);
    }
}
