# Funciones comunes para las pruebas P01-P10 de la Saga (dot-source: . "$PSScriptRoot\_comun.ps1")
$ErrorActionPreference = "Stop"
$Global:GW = "http://localhost:8080"
$Global:RMQ = "http://localhost:15672/api"

# Credenciales de RabbitMQ: variables de entorno, luego .env, luego valores por defecto de docker-compose.yml
function Get-EnvValue($name, $default) {
    $v = [Environment]::GetEnvironmentVariable($name)
    if ($v) { return $v }
    $envFile = Join-Path $PSScriptRoot "..\..\.env"
    if (Test-Path $envFile) {
        $line = Get-Content $envFile | Where-Object { $_ -match "^\s*$name\s*=" } | Select-Object -First 1
        if ($line) { return ($line -split "=", 2)[1].Trim() }
    }
    return $default
}
$rmqUser = Get-EnvValue "RABBITMQ_USER" "ecommerce"
$rmqPass = Get-EnvValue "RABBITMQ_PASSWORD" "ecommerce_pass"
$Global:RMQHeaders = @{ Authorization = "Basic " + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes("${rmqUser}:${rmqPass}")) }

function Titulo($t) {
    Write-Host ""
    Write-Host "==========================================================" -ForegroundColor Cyan
    Write-Host " $t" -ForegroundColor Cyan
    Write-Host "==========================================================" -ForegroundColor Cyan
}
function Paso($t) { Write-Host "`n>> $t" -ForegroundColor Yellow }
function Ok($t) { Write-Host "   [OK] $t" -ForegroundColor Green }
function Falla($t) { Write-Host "   [FALLO] $t" -ForegroundColor Red; $Global:PruebaFallida = $true }
function Info($t) { Write-Host "   $t" }
function Verificar($cond, $t) { if ($cond) { Ok $t } else { Falla $t } }

function Invoke-Checkout($cliente, $producto, $cantidad, $ciudad) {
    $body = @{ cliente = $cliente; productoCodigo = $producto; cantidad = $cantidad; ciudadDestino = $ciudad } | ConvertTo-Json
    try {
        $r = Invoke-WebRequest -Uri "$GW/api/pedidos/checkout" -Method Post -Body $body -ContentType "application/json" -UseBasicParsing
        return [pscustomobject]@{ Status = [int]$r.StatusCode; Body = ($r.Content | ConvertFrom-Json) }
    } catch {
        $resp = $_.Exception.Response
        if ($null -eq $resp) { throw }
        $status = [int]$resp.StatusCode
        $content = $_.ErrorDetails.Message
        $parsed = $null
        try { $parsed = $content | ConvertFrom-Json } catch { $parsed = $content }
        return [pscustomobject]@{ Status = $status; Body = $parsed }
    }
}

function Get-Saga($numero) { Invoke-RestMethod "$GW/api/pedidos/$numero/saga" }

# Espera hasta que el pedido llegue a uno de los estados finales indicados.
function Wait-EstadoSaga($numero, [string[]]$estados = @("COMPLETADO", "CANCELADO_COMPENSADO"), $timeoutSeg = 40) {
    $limite = (Get-Date).AddSeconds($timeoutSeg)
    do {
        $s = Get-Saga $numero
        if ($estados -contains $s.pedido.estado) { return $s }
        Start-Sleep -Milliseconds 700
    } while ((Get-Date) -lt $limite)
    return $s
}

function Show-Saga($s) {
    $p = $s.pedido
    Info "Pedido $($p.numeroPedido) | estado=$($p.estado) | total=$($p.precioTotal) (envio $($p.costoEnvio)) | pago=$($p.pagoId) | guia=$($p.numeroGuia)"
    if ($p.motivo) { Info "Motivo: $($p.motivo)" }
    Info "Historial de la Saga:"
    foreach ($h in $s.historial) {
        $ant = if ($h.estadoAnterior) { $h.estadoAnterior } else { "(inicio)" }
        Info ("     {0,-16} -> {1,-21} [{2}] {3}" -f $ant, $h.estadoNuevo, $h.disparador, $h.detalle)
    }
    Info "Outbox:"
    foreach ($o in $s.outbox) { Info ("     {0,-20} {1,-9} intentos={2} eventId={3}" -f $o.eventType, $o.estado, $o.intentos, $o.id) }
    Info "Mensajes procesados por el orquestador:"
    foreach ($m in $s.mensajesProcesados) { Info ("     {0,-16} eventId={1}" -f $m.eventType, $m.eventId) }
}

function Get-Cola($nombre) {
    $q = Invoke-RestMethod -Uri "$RMQ/queues/%2F/$nombre" -Headers $RMQHeaders
    [pscustomobject]@{ Cola = $nombre; Listos = $q.messages_ready; SinAck = $q.messages_unacknowledged; Consumidores = $q.consumers }
}

# Las estadisticas de la API de management se refrescan cada ~5 s: se espera a que se cumpla la condicion.
function Wait-Cola($nombre, [scriptblock]$condicion, $timeoutSeg = 20) {
    $limite = (Get-Date).AddSeconds($timeoutSeg)
    do {
        $q = Get-Cola $nombre
        if (& $condicion $q) { return $q }
        Start-Sleep 1
    } while ((Get-Date) -lt $limite)
    return $q
}

function Show-Colas([string[]]$nombres) {
    $nombres | ForEach-Object { Get-Cola $_ } | Format-Table -AutoSize | Out-String | Write-Host
}

function Publish-Rabbit($routingKey, [string]$payload, $messageId, $exchange = "ecommerce.events") {
    $body = @{
        properties       = @{ delivery_mode = 2; content_type = "application/json"; message_id = $messageId }
        routing_key      = $routingKey
        payload          = $payload
        payload_encoding = "string"
    } | ConvertTo-Json -Depth 5
    $ex = if ($exchange -eq "") { "amq.default" } else { $exchange }
    Invoke-RestMethod -Method Post -Uri "$RMQ/exchanges/%2F/$ex/publish" -Headers $RMQHeaders -Body $body -ContentType "application/json"
}

# Lee mensajes de una cola sin consumirlos (los vuelve a encolar).
function Peek-Cola($nombre, $n = 10) {
    $body = @{ count = $n; ackmode = "ack_requeue_true"; encoding = "auto" } | ConvertTo-Json
    $r = Invoke-RestMethod -Method Post -Uri "$RMQ/queues/%2F/$nombre/get" -Headers $RMQHeaders -Body $body -ContentType "application/json"
    $r | ForEach-Object { $_ }
}

# Movimientos de billetera de un pedido (se asigna a variable para enumerar el arreglo JSON)
function Get-Movimientos($cliente, $numero) {
    $r = Invoke-RestMethod "$GW/api/pagos/billeteras/$cliente/movimientos"
    @($r | ForEach-Object { $_ } | Where-Object { $_.numeroPedido -eq $numero })
}

function Get-Stock($codigo) { (Invoke-RestMethod "$GW/api/productos/codigo/$codigo").stock }
function Get-Saldo($cliente) { (Invoke-RestMethod "$GW/api/pagos/billeteras/$cliente").saldoCentavos }

function Show-Logs($contenedor, $patron, $desde = "2m", $max = 25) {
    Info "Logs de ${contenedor} (filtro: $patron):"
    docker logs --since $desde $contenedor 2>&1 | Select-String -Pattern $patron | Select-Object -Last $max | ForEach-Object { Write-Host "     $($_.Line)" -ForegroundColor DarkGray }
}

function Psql($db, $sql) {
    docker exec postgres-primary psql -U postgres -d $db -c $sql 2>&1 | ForEach-Object { Write-Host "     $_" -ForegroundColor DarkGray }
}

function Wait-Contenedor($nombre, $timeoutSeg = 60) {
    $limite = (Get-Date).AddSeconds($timeoutSeg)
    do {
        $h = docker inspect -f "{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}" $nombre 2>$null
        if ($h -eq "healthy" -or $h -eq "running") { return $h }
        Start-Sleep 1
    } while ((Get-Date) -lt $limite)
    return $h
}

# Datos de prueba: deja las billeteras con su saldo inicial para que las pruebas sean repetibles.
function Restablecer-Billeteras {
    foreach ($b in @(@("cliente-001", "Cliente Frecuente 001", 500000), @("cliente-002", "Cliente Frecuente 002", 300000),
                     @("cliente-sin-saldo", "Cliente Saldo Bajo", 2000))) {
        $body = @{ cliente = $b[0]; titular = $b[1]; saldoCentavos = $b[2] } | ConvertTo-Json
        Invoke-RestMethod -Method Post "$GW/api/pagos/billeteras" -Body $body -ContentType "application/json" | Out-Null
    }
    Info "(datos de prueba: billeteras restablecidas a su saldo inicial)"
}

$Global:PruebaFallida = $false
