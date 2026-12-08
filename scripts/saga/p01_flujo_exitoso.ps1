. "$PSScriptRoot\_comun.ps1"
Titulo "P01 - Flujo distribuido exitoso (REST + gRPC + RabbitMQ + Saga)"
Restablecer-Billeteras

$cliente = "cliente-001"; $producto = "PROD-001"; $cantidad = 1; $ciudad = "Santa Elena"
Paso "Estado inicial"
$stock0 = Get-Stock $producto; $saldo0 = Get-Saldo $cliente
Info "Stock $producto = $stock0 | saldo $cliente = $saldo0 centavos"

Paso "POST /api/pedidos/checkout via Gateway (cliente=$cliente, $cantidad x $producto, destino=$ciudad)"
$r = Invoke-Checkout $cliente $producto $cantidad $ciudad
Info ($r.Body | ConvertTo-Json -Compress)
Verificar ($r.Status -eq 202) "HTTP 202 Accepted: la Saga se inicio y continua de forma asincrona"
$numero = $r.Body.numeroPedido

Paso "Esperando a que la Saga converja..."
$s = Wait-EstadoSaga $numero
Show-Saga $s
Verificar ($s.pedido.estado -eq "COMPLETADO") "Estado final COMPLETADO"
Verificar (($s.outbox | Where-Object estado -eq "ENVIADO").Count -eq 2) "Outbox: PagoSolicitado y EnvioSolicitado publicados y confirmados"

Paso "Efectos persistidos en cada servicio (cada uno en su propia base)"
Verificar ((Get-Stock $producto) -eq ($stock0 - $cantidad)) "productos_db: stock descontado ($stock0 -> $(Get-Stock $producto))"
$pago = Invoke-RestMethod "$GW/api/pagos/pedidos/$numero"
Verificar ($pago.estado -eq "APROBADO") "pagos_db: pago $($pago.id) APROBADO por $($pago.montoCentavos) centavos (saldo $saldo0 -> $(Get-Saldo $cliente))"
Psql "logistica_db" "SELECT numero_pedido, numero_guia, ciudad, zona, estado, fecha_estimada FROM envios WHERE numero_pedido='$numero';"

Paso "Trazabilidad por correlationId=$numero en los logs"
Show-Logs "servicio-pedidos-1" $numero
Show-Logs "servicio-pedidos-2" $numero
Show-Logs "servicio-pagos" $numero
Show-Logs "servicio-pagos-worker" $numero
Show-Logs "servicio-logistica" $numero

Paso "Colas de RabbitMQ (vacias tras el procesamiento)"
Show-Colas @("pagos.solicitudes", "logistica.envios", "pedidos.saga")
$numero | Set-Content "$env:TEMP\saga_p01_pedido.txt"
