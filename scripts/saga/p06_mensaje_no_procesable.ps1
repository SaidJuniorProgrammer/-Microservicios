. "$PSScriptRoot\_comun.ps1"
Titulo "P06 - Mensaje no procesable -> DLQ sin bloquear el flujo"
Restablecer-Billeteras

Start-Sleep 5  # estadisticas de management actualizadas
$dlq0 = (Get-Cola "pagos.solicitudes.dlq").Listos
Info "Mensajes en pagos.solicitudes.dlq antes: $dlq0"

Paso "Publicando un PagoSolicitado que viola el contrato (montoCentavos negativo)"
$id1 = [guid]::NewGuid().ToString()
$env1 = @{ eventId = $id1; eventType = "PagoSolicitado"; occurredAt = (Get-Date).ToUniversalTime().ToString("o"); correlationId = "PED-VENENO1"; source = "prueba-p06"
           payload = @{ numeroPedido = "PED-VENENO1"; cliente = "cliente-001"; montoCentavos = -500 } } | ConvertTo-Json -Depth 5 -Compress
Info "routed=$((Publish-Rabbit 'pago.solicitado' $env1 $id1).routed) eventId=$id1"

Paso "Publicando un mensaje que no es JSON"
$id2 = [guid]::NewGuid().ToString()
Info "routed=$((Publish-Rabbit 'pago.solicitado' 'esto-no-es-json{' $id2).routed) messageId=$id2"

Paso "Inmediatamente despues, un pedido normal (no debe quedar bloqueado detras del mensaje invalido)"
$r = Invoke-Checkout "cliente-001" "PROD-003" 1 "Salinas"
$s = Wait-EstadoSaga $r.Body.numeroPedido
Verificar ($s.pedido.estado -eq "COMPLETADO") "Pedido $($r.Body.numeroPedido) -> $($s.pedido.estado): el flujo continua"

Paso "Contenido de la DLQ"
$dlq1 = (Wait-Cola "pagos.solicitudes.dlq" { param($c) $c.Listos -ge $dlq0 + 2 }).Listos
Verificar ($dlq1 -ge $dlq0 + 2) "pagos.solicitudes.dlq: $dlq0 -> $dlq1 mensajes"
foreach ($m in (Peek-Cola "pagos.solicitudes.dlq" 20 | Select-Object -Last 2)) {
    Info "   message_id=$($m.properties.message_id) | x-error-reason=$($m.properties.headers.'x-error-reason')"
}
Show-Colas @("pagos.solicitudes", "pagos.solicitudes.dlq")
Show-Logs "servicio-pagos-worker" "DLQ" "1m" 5
