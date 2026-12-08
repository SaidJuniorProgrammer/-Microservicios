. "$PSScriptRoot\_comun.ps1"
Titulo "P02 - Consumidor fuera de servicio (servicio-pagos-worker detenido)"
Restablecer-Billeteras

Paso "Deteniendo el consumidor Python de la cola pagos.solicitudes (la API REST de pagos sigue activa)"
docker stop servicio-pagos-worker | Out-Null
Start-Sleep 2
Show-Colas @("pagos.solicitudes")

Paso "Creando 2 pedidos con el consumidor detenido"
$pedidos = @()
foreach ($i in 1..2) {
    $r = Invoke-Checkout "cliente-002" "PROD-005" 1 "Guayaquil"
    Info "HTTP $($r.Status) -> $($r.Body.numeroPedido) estado=$($r.Body.estado)"
    $pedidos += $r.Body.numeroPedido
}
Paso "Mensajes pendientes en la cola del consumidor detenido"
$q = Wait-Cola "pagos.solicitudes" { param($c) $c.Listos -ge 2 }
$q | Format-Table -AutoSize | Out-String | Write-Host
Verificar ($q.Listos -ge 2 -and $q.Consumidores -eq 0) "La cola retiene $($q.Listos) mensaje(s) persistentes sin consumidor"
foreach ($m in (Peek-Cola "pagos.solicitudes" 5)) {
    $env = $m.payload | ConvertFrom-Json
    Info "   pendiente: $($env.eventType) correlationId=$($env.correlationId) eventId=$($env.eventId)"
}
foreach ($n in $pedidos) {
    $s = Get-Saga $n
    Verificar ($s.pedido.estado -eq "PAGO_PENDIENTE") "$n permanece en PAGO_PENDIENTE (estado intermedio persistido)"
}
$pedidos | Set-Content "$env:TEMP\saga_p02_pedidos.txt"
Info "Ejecute P03 para reiniciar el consumidor."
