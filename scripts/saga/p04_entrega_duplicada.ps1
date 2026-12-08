. "$PSScriptRoot\_comun.ps1"
Titulo "P04 - Entrega duplicada (mismo eventId)"
Restablecer-Billeteras

Paso "Creando un pedido de referencia"
$r = Invoke-Checkout "cliente-001" "PROD-002" 1 "La Libertad"
$numero = $r.Body.numeroPedido
$s = Wait-EstadoSaga $numero
Info "$numero -> $($s.pedido.estado)"
$evPago = $s.outbox | Where-Object eventType -eq "PagoSolicitado"
$saldo0 = Get-Saldo "cliente-001"
$movs0 = (Get-Movimientos "cliente-001" $numero).Count
Info "PagoSolicitado eventId=$($evPago.id) | saldo=$saldo0 | movimientos del pedido=$movs0"

Paso "Caso A: el outbox vuelve a publicar el MISMO evento (simula 'publicado pero no marcado ENVIADO')"
Invoke-RestMethod -Method Post "$GW/api/pedidos/outbox/$($evPago.id)/reenviar" | Out-Null
Start-Sleep 5

Paso "Caso B: se reinyecta el mismo mensaje directamente en RabbitMQ (management API)"
$envio = (Get-Saga $numero).outbox | Where-Object eventType -eq "EnvioSolicitado"
$res = Publish-Rabbit "envio.solicitado" $envio.payload $envio.id
Info "routed=$($res.routed) (EnvioSolicitado eventId=$($envio.id))"
Start-Sleep 5

Paso "Verificacion: ningun efecto de negocio se repitio"
$saldo1 = Get-Saldo "cliente-001"
$movs1 = (Get-Movimientos "cliente-001" $numero).Count
Verificar ($saldo1 -eq $saldo0) "Saldo sin cambios ($saldo0 -> $saldo1): el pago NO se cobro dos veces"
Verificar ($movs1 -eq $movs0 -and $movs1 -eq 1) "Movimientos de billetera del pedido: $movs0 -> $movs1"
$s2 = Get-Saga $numero
Verificar ($s2.pedido.estado -eq "COMPLETADO" -and $s2.historial.Count -eq $s.historial.Count) "La Saga no repitio transiciones (historial: $($s2.historial.Count) pasos)"
Psql "logistica_db" "SELECT numero_pedido, count(*) AS envios FROM envios WHERE numero_pedido='$numero' GROUP BY 1;"
Show-Logs "servicio-pagos-worker" "DUPLICADO" "1m" 5
Show-Logs "servicio-logistica" "DUPLICADO" "1m" 5
Show-Logs "servicio-pedidos-1" "DUPLICADO" "1m" 5
Show-Logs "servicio-pedidos-2" "DUPLICADO" "1m" 5
