. "$PSScriptRoot\_comun.ps1"
Titulo "P03 - Recuperacion del consumidor y consistencia eventual"

$pedidos = Get-Content "$env:TEMP\saga_p02_pedidos.txt" -ErrorAction SilentlyContinue
if (-not $pedidos) { Write-Host "Ejecute primero P02" -ForegroundColor Red; exit 1 }

Paso "Antes de reiniciar"
Show-Colas @("pagos.solicitudes")

Paso "Reiniciando servicio-pagos-worker"
docker start servicio-pagos-worker | Out-Null
foreach ($n in $pedidos) {
    $s = Wait-EstadoSaga $n
    Verificar ($s.pedido.estado -eq "COMPLETADO") "$n convergio a $($s.pedido.estado)"
}
Paso "Despues de reiniciar"
$q = Wait-Cola "pagos.solicitudes" { param($c) $c.Listos -eq 0 -and $c.Consumidores -ge 1 }
$q | Format-Table -AutoSize | Out-String | Write-Host
Verificar ($q.Listos -eq 0 -and $q.Consumidores -ge 1) "Cola drenada y consumidor conectado de nuevo"
Show-Saga (Get-Saga $pedidos[0])
Show-Logs "servicio-pagos-worker" ($pedidos -join "|") "1m"
