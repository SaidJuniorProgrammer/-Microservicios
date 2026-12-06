. "$PSScriptRoot\_comun.ps1"
Titulo "P08 - Caida del broker / Transactional Outbox"
Restablecer-Billeteras

Paso "Deteniendo RabbitMQ"
docker stop rabbitmq | Out-Null
Start-Sleep 2

Paso "Creando un pedido con el broker caido (REST, gRPC y Feign son sincronos y siguen operando)"
$saldo0 = Get-Saldo "cliente-001"
$r = Invoke-Checkout "cliente-001" "PROD-004" 1 "Manta"
$n = $r.Body.numeroPedido
Info "HTTP $($r.Status) -> $n estado=$($r.Body.estado)"
Verificar ($r.Status -eq 202) "El cambio local se confirmo aunque el broker no esta disponible"
Start-Sleep 6

Paso "Cambio local + evento pendiente guardados en la misma transaccion"
$s = Get-Saga $n
Verificar ($s.pedido.estado -eq "PAGO_PENDIENTE") "Pedido persistido en PAGO_PENDIENTE"
$ev = $s.outbox | Where-Object eventType -eq "PagoSolicitado"
Verificar ($ev.estado -eq "PENDIENTE") "Outbox PagoSolicitado PENDIENTE, intentos=$($ev.intentos), ultimoError=$($ev.ultimoError)"
Psql "pedidos_db" "SELECT id, event_type, estado, intentos, left(ultimo_error, 60) AS ultimo_error FROM outbox_eventos WHERE correlation_id='$n';"
Show-Logs "servicio-pedidos-1" "OUTBOX.*$n|PENDIENTE" "30s" 4
Show-Logs "servicio-pedidos-2" "OUTBOX.*$n|PENDIENTE" "30s" 4

Paso "Reiniciando RabbitMQ"
docker start rabbitmq | Out-Null
Info "rabbitmq: $(Wait-Contenedor 'rabbitmq' 90)"
$s = Wait-EstadoSaga $n -timeoutSeg 90
Show-Saga $s
Verificar ($s.pedido.estado -eq "COMPLETADO") "El despachador publico el evento pendiente y la Saga convergio a $($s.pedido.estado)"
$movs = Get-Movimientos "cliente-001" $n
Verificar ($movs.Count -eq 1) "Un solo DEBITO para el pedido (sin efectos duplicados)"
Info "Saldo cliente-001: $saldo0 -> $(Get-Saldo 'cliente-001')"
Show-Logs "servicio-pedidos-1" "RabbitMQ disponible|OUTBOX.*$n" "2m" 6
Show-Logs "servicio-pedidos-2" "RabbitMQ disponible|OUTBOX.*$n" "2m" 6
