. "$PSScriptRoot\_comun.ps1"
Titulo "P10 - Fallo del servicio Go (deadline / indisponibilidad)"
Restablecer-Billeteras

function Contar-Pedidos { (docker exec postgres-primary psql -U postgres -d pedidos_db -tAc "SELECT count(*) FROM pedidos").Trim() }

Paso "Caso A: Go congelado (docker pause) -> la llamada excede el deadline de 2 s"
$stock0 = Get-Stock "PROD-001"; $ped0 = Contar-Pedidos
docker pause servicio-logistica | Out-Null
$t = Measure-Command { $r = Invoke-Checkout "cliente-001" "PROD-001" 1 "Cuenca" }
Info "HTTP $($r.Status) en $([math]::Round($t.TotalSeconds,2)) s: $($r.Body.error)"
Verificar ($r.Status -eq 503 -and $r.Body.error -match "DEADLINE_EXCEEDED") "Deadline gRPC aplicado; error tratado como 503 (sin exito falso)"
docker unpause servicio-logistica | Out-Null

Paso "Caso B: Go detenido (docker stop) -> UNAVAILABLE"
docker stop servicio-logistica | Out-Null
$t = Measure-Command { $r = Invoke-Checkout "cliente-001" "PROD-001" 1 "Cuenca" }
Info "HTTP $($r.Status) en $([math]::Round($t.TotalSeconds,2)) s: $($r.Body.error)"
Verificar ($r.Status -eq 503 -and $r.Body.error -match "UNAVAILABLE|DEADLINE") "Servicio no disponible tratado como 503"

Paso "Estado coherente: no se creo pedido ni se reservo stock"
Verificar ((Contar-Pedidos) -eq $ped0) "Pedidos en pedidos_db: $ped0 -> $(Contar-Pedidos)"
Verificar ((Get-Stock "PROD-001") -eq $stock0) "Stock PROD-001 sin cambios ($stock0)"
Show-Logs "servicio-pedidos-1" "gRPC.*FALLO" "1m" 4
Show-Logs "servicio-pedidos-2" "gRPC.*FALLO" "1m" 4

Paso "Recuperacion: reiniciando servicio-logistica"
docker start servicio-logistica | Out-Null
Start-Sleep 4
$ok = $false
foreach ($i in 1..5) {
    $r = Invoke-Checkout "cliente-001" "PROD-001" 1 "Cuenca"
    Info "intento $i -> HTTP $($r.Status) $($r.Body.numeroPedido) $($r.Body.error)"
    if ($r.Status -eq 202) { $ok = $true; break }
    Start-Sleep 2
}
Verificar $ok "El checkout vuelve a funcionar tras reiniciar Go"
if ($ok) {
    $s = Wait-EstadoSaga $r.Body.numeroPedido
    Verificar ($s.pedido.estado -eq "COMPLETADO") "Saga completada: $($s.pedido.numeroPedido) -> $($s.pedido.estado)"
}
