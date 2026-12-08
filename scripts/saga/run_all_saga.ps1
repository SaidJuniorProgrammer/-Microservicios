# Ejecuta P01-P10 en orden y guarda la salida completa como evidencia.
$evid = Join-Path $PSScriptRoot "..\..\evidencias\ejecucion_p01_p10_saga.txt"
Start-Transcript -Path $evid -Force -UseMinimalHeader | Out-Null
$resultados = @()
foreach ($p in @("p01_flujo_exitoso", "p02_consumidor_caido", "p03_recuperacion_consumidor", "p04_entrega_duplicada",
                 "p05_error_transitorio", "p06_mensaje_no_procesable", "p07_saga_compensacion",
                 "p08_caida_broker_outbox", "p09_grpc_java_go", "p10_fallo_go")) {
    & "$PSScriptRoot\$p.ps1"
    $resultados += [pscustomobject]@{ Prueba = $p; Resultado = $(if ($Global:PruebaFallida) { "FALLO" } else { "OK" }) }
}
Write-Host "`n================ RESUMEN ================" -ForegroundColor Cyan
$resultados | Format-Table -AutoSize | Out-String | Write-Host
Stop-Transcript | Out-Null
