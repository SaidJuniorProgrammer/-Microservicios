. "$PSScriptRoot\_comun.ps1"
Titulo "P05 - Error transitorio durante el consumo (reintentos limitados)"
Restablecer-Billeteras

Paso "Inyectando 2 fallos transitorios en el consumidor de pagos (POST /api/pagos/admin/fallos)"
Invoke-RestMethod -Method Post "$GW/api/pagos/admin/fallos" -Body '{"transitorios": 2}' -ContentType "application/json" | Out-Null
Info "Fallos pendientes: $((Invoke-RestMethod "$GW/api/pagos/admin/fallos").transitoriosPendientes)"

$t0 = Get-Date
$r = Invoke-Checkout "cliente-002" "PROD-004" 1 "Quito"
$numero = $r.Body.numeroPedido
Info "Pedido $numero (HTTP $($r.Status))"
Start-Sleep 2
Paso "Durante los reintentos"
Show-Colas @("pagos.solicitudes", "pagos.solicitudes.retry", "pagos.solicitudes.dlq")
$s = Wait-EstadoSaga $numero -timeoutSeg 40
$seg = [math]::Round(((Get-Date) - $t0).TotalSeconds, 1)
Show-Saga $s
Verificar ($s.pedido.estado -eq "COMPLETADO") "Recuperado tras los reintentos: estado $($s.pedido.estado) en $seg s (2 reintentos x 3 s)"
Show-Logs "servicio-pagos-worker" $numero "2m"
$dlq = Get-Cola "pagos.solicitudes.dlq"
Info "Mensajes en DLQ: $($dlq.Listos) (este pedido no llego a la DLQ)"
