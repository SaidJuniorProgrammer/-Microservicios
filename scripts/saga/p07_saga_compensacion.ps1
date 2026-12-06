. "$PSScriptRoot\_comun.ps1"
Titulo "P07 - Saga y compensacion"
Restablecer-Billeteras

$producto = "PROD-003"
Paso "Caso A: el pago es rechazado DESPUES de reservar stock -> compensacion: liberar inventario"
$stock0 = Get-Stock $producto
Info "Stock inicial $producto = $stock0 | saldo cliente-sin-saldo = $(Get-Saldo 'cliente-sin-saldo') centavos"
$r = Invoke-Checkout "cliente-sin-saldo" $producto 2 "Guayaquil"
Info "HTTP $($r.Status) -> $($r.Body.numeroPedido) total=$($r.Body.precioTotal) (stock reservado: $(Get-Stock $producto))"
$s = Wait-EstadoSaga $r.Body.numeroPedido
Show-Saga $s
Verificar ($s.pedido.estado -eq "CANCELADO_COMPENSADO") "Estado final coherente: CANCELADO_COMPENSADO"
Verificar ((Get-Stock $producto) -eq $stock0) "Stock restaurado por la compensacion ($stock0 -> $(Get-Stock $producto))"
$res = Invoke-RestMethod "$GW/api/productos/reservas/$($r.Body.numeroPedido)"
Verificar ($res.estado -eq "LIBERADA") "Reserva persistida como LIBERADA ($($res.liberadaEn)) motivo: $($res.motivoLiberacion)"

Paso "Caso B: el envio falla DESPUES de cobrar -> compensaciones: liberar stock + reembolsar pago"
$stock0 = Get-Stock $producto; $saldo0 = Get-Saldo "cliente-002"
Info "Stock $producto = $stock0 | saldo cliente-002 = $saldo0 (LOJA tiene cobertura pero cupo de despacho agotado)"
$r = Invoke-Checkout "cliente-002" $producto 2 "Loja"
$n = $r.Body.numeroPedido
Info "HTTP $($r.Status) -> $n total=$($r.Body.precioTotal)"
$s = Wait-EstadoSaga $n
Show-Saga $s
Verificar ($s.pedido.estado -eq "CANCELADO_COMPENSADO") "Estado final coherente: CANCELADO_COMPENSADO"
Verificar ((Get-Stock $producto) -eq $stock0) "Stock restaurado ($stock0 -> $(Get-Stock $producto))"
Verificar ((Get-Saldo "cliente-002") -eq $saldo0) "Saldo restaurado por el reembolso ($saldo0 -> $(Get-Saldo 'cliente-002'))"
$pago = Invoke-RestMethod "$GW/api/pagos/pedidos/$n"
Verificar ($pago.estado -eq "REEMBOLSADO") "Pago $($pago.id) persistido como REEMBOLSADO"
Get-Movimientos "cliente-002" $n | Format-Table numeroPedido, tipo, montoCentavos, eventId -AutoSize | Out-String | Write-Host
Psql "logistica_db" "SELECT numero_pedido, estado, motivo FROM envios WHERE numero_pedido='$n';"
Show-Logs "servicio-pedidos-1" "COMPENSACION|$n" "1m" 8
Show-Logs "servicio-pedidos-2" "COMPENSACION|$n" "1m" 8
