. "$PSScriptRoot\_comun.ps1"
Titulo "P09 - Java -> Go mediante gRPC"
Restablecer-Billeteras

Paso "Contrato proto/logistica.proto (servicio expuesto por Go, inspeccionado con grpcurl via reflection)"
docker run --rm --network microservicios-net fullstorydev/grpcurl -plaintext servicio-logistica:50051 list 2>&1 | ForEach-Object { Info "  $_" }
docker run --rm --network microservicios-net fullstorydev/grpcurl -plaintext servicio-logistica:50051 describe logistica.v1.LogisticaService 2>&1 | ForEach-Object { Info "  $_" }

Paso "Llamada directa con grpcurl (cliente de pruebas gRPC)"
$req = '{"correlation_id":"PRUEBA-P09","ciudad_destino":"Quito","cantidad":2}'
docker run --rm --network microservicios-net fullstorydev/grpcurl -plaintext -d $req servicio-logistica:50051 logistica.v1.LogisticaService/CotizarEnvio 2>&1 | ForEach-Object { Info "  $_" }

Paso "Operacion real desde Java: el checkout usa la cotizacion gRPC para calcular el total"
$prod = Invoke-RestMethod "$GW/api/productos/codigo/PROD-002"
$r = Invoke-Checkout "cliente-001" "PROD-002" 2 "Quito"
Info ($r.Body | ConvertTo-Json -Compress)
$esperado = [decimal]$prod.precio * 2 + [decimal]$r.Body.costoEnvio
Verificar ($r.Status -eq 202 -and [decimal]$r.Body.costoEnvio -gt 0) "Go devolvio costo de envio $($r.Body.costoEnvio) (cotizacion $($r.Body.cotizacionId))"
Verificar ([decimal]$r.Body.precioTotal -eq $esperado) "Total = 2 x $($prod.precio) + envio $($r.Body.costoEnvio) = $($r.Body.precioTotal)"
Psql "logistica_db" "SELECT id, correlation_id, ciudad, cantidad, cobertura, costo_centavos FROM cotizaciones WHERE correlation_id='$($r.Body.numeroPedido)';"
Show-Logs "servicio-pedidos-1" "gRPC.*$($r.Body.numeroPedido)" "1m" 3
Show-Logs "servicio-pedidos-2" "gRPC.*$($r.Body.numeroPedido)" "1m" 3
Show-Logs "servicio-logistica" "gRPC.*$($r.Body.numeroPedido)" "1m" 3

Paso "Respuesta de negocio negativa: ciudad sin cobertura (Galapagos)"
$stock0 = Get-Stock "PROD-002"
$r2 = Invoke-Checkout "cliente-001" "PROD-002" 1 "Galapagos"
Info "HTTP $($r2.Status): $($r2.Body.error)"
Verificar ($r2.Status -eq 422 -and (Get-Stock "PROD-002") -eq $stock0) "Pedido rechazado con 422; no se reservo stock"
