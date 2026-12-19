param(
    [Parameter(Mandatory = $true)]
    [string]$Profile,

    [Parameter(Mandatory = $true)]
    [string]$StackName,

    [string]$Region = "ap-southeast-2",

    [string]$ApiBaseUrl
)

$ErrorActionPreference = "Stop"

# Safety guards: prevent accidental non-ap-southeast-2 or production execution.
if ($Region -ne "ap-southeast-2") {
    throw "Refusing smoke run outside ap-southeast-2 (got '$Region')."
}
if ($StackName -match "(?i)prod") {
    throw "Refusing smoke run against production stack '$StackName'."
}

if (-not $ApiBaseUrl) {
    $ApiBaseUrl = (aws cloudformation describe-stacks `
        --profile $Profile `
        --region $Region `
        --stack-name $StackName `
        --query "Stacks[0].Outputs[?OutputKey=='ApiBaseUrl'].OutputValue | [0]" `
        --output text).Trim()
}

if (-not $ApiBaseUrl -or $ApiBaseUrl -eq "None") {
    throw "Could not resolve ApiBaseUrl for stack '$StackName' in '$Region'."
}

$runTag = "smoke-$([DateTimeOffset]::UtcNow.ToUnixTimeSeconds())-$([Guid]::NewGuid().ToString('N').Substring(0, 6))"
$setupKey = [Guid]::NewGuid().ToString()
$recoverySecret = [Convert]::ToBase64String((1..32 | ForEach-Object { Get-Random -Minimum 0 -Maximum 256 }))

Write-Host "Running deployed smoke check [$runTag] against $ApiBaseUrl ($Region)..."

function Invoke-Api {
    param([string]$Method, [string]$Path, [hashtable]$Headers = @{}, $Body = $null)
    $uri = "$($ApiBaseUrl.TrimEnd('/'))$Path"
    $params = @{ Method = $Method; Uri = $uri; Headers = $Headers; ContentType = "application/json" }
    if ($null -ne $Body) { $params.Body = ($Body | ConvertTo-Json -Depth 6) }
    return Invoke-RestMethod @params
}

# 1. Setup shed
$setup = Invoke-Api -Method "POST" -Path "/setup/shed" `
    -Headers @{ "Idempotency-Key" = $setupKey } `
    -Body @{
        farmName = "Smoke Farm $runTag"
        shedName = "Smoke Shed"
        ownerName = "Smoke Owner"
        language = "en"
        appVersion = "0.1.0"
        recoverySecret = $recoverySecret
    }
$shedId = $setup.shedId
$shedToken = $setup.deviceToken
$ownerToken = $setup.ownerToken
if (-not $shedId -or -not $shedToken -or -not $ownerToken) { throw "setup/shed missing shedId, deviceToken, or ownerToken" }
Write-Host "1. setup/shed OK (shedId=$shedId)"

# 2. Refresh shed + owner tokens with their refresh credentials (never print them)
function Invoke-Refresh {
    param([string]$RefreshToken)
    if (-not $RefreshToken) { throw "setup/shed missing a refresh token" }
    # As the app does: generate the next secret locally and send only its SHA-256 hash.
    $bytes = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $rng.GetBytes($bytes)
    $rng.Dispose()
    $secret = [Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
    $sha = [System.Security.Cryptography.SHA256]::Create()
    $hash = -join ($sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($secret)) | ForEach-Object { $_.ToString("x2") })
    $sha.Dispose()
    return Invoke-Api -Method "POST" -Path "/devices/refresh" `
        -Body @{ refreshToken = $RefreshToken; nextRefreshTokenHash = $hash }
}
$refreshed = Invoke-Refresh -RefreshToken $setup.deviceRefreshToken
$shedToken = $refreshed.deviceToken
if (-not $shedToken) { throw "devices/refresh missing deviceToken" }
$refreshedOwner = Invoke-Refresh -RefreshToken $setup.ownerRefreshToken
$ownerToken = $refreshedOwner.ownerToken
if (-not $ownerToken) { throw "devices/refresh missing ownerToken" }
Write-Host "2. devices/refresh OK (device + owner independent)"

# 3. Create pairing code with SHED_OWNER token (never print code)
$pair = Invoke-Api -Method "POST" -Path "/sheds/$shedId/pairing-code" `
    -Headers @{ Authorization = "Bearer $ownerToken" } `
    -Body @{ rank = "PRIMARY" }
if (-not $pair.code) { throw "pairing-code missing code" }
Write-Host "3. pairing-code OK"

# 4. Caretaker join (never print returned token)
$join = Invoke-Api -Method "POST" -Path "/caretakers/join" `
    -Body @{ pairingCode = $pair.code; name = "Smoke Caretaker"; language = "en"; appVersion = "0.1.0" }
$caretakerToken = $join.deviceToken
if (-not $caretakerToken) { throw "caretakers/join missing token" }
Write-Host "4. caretakers/join OK (caretakerId=$($join.caretakerId))"

# 5. Events batch upload
$incId = "i-$runTag"
$evId = "e-$runTag"
$batch = Invoke-Api -Method "POST" -Path "/sheds/$shedId/events/batch" `
    -Headers @{ Authorization = "Bearer $shedToken" } `
    -Body @{
        events = @(
            @{
                eventId = $evId
                incidentId = $incId
                type = "POSSIBLE_POWER_INTERRUPTION"
                occurredAt = [DateTimeOffset]::UtcNow.ToString("o")
                elapsedRealtimeMs = 10000
                bootCount = 1
                batteryPct = 85
                plugTypeBefore = "AC"
                detectedLate = $false
            }
        )
    }
if ($batch.results[0].status -ne "accepted") { throw "events/batch expected accepted" }
Write-Host "5. events/batch OK (incidentId=$incId)"

# 6. Caretaker reads incidents list & detail
$list = Invoke-Api -Method "GET" -Path "/sheds/$shedId/incidents" -Headers @{ Authorization = "Bearer $caretakerToken" }
if (-not ($list.incidents | Where-Object { $_.incidentId -eq $incId })) { throw "incident not visible in list" }
$detail = Invoke-Api -Method "GET" -Path "/incidents/$incId" -Headers @{ Authorization = "Bearer $caretakerToken" }
if ($detail.incident.incidentId -ne $incId) { throw "incident detail mismatch" }
Write-Host "6. incidents list & detail OK"

# 7. Heartbeat & Shed status
Invoke-Api -Method "POST" -Path "/sheds/$shedId/heartbeat" `
    -Headers @{ Authorization = "Bearer $shedToken" } `
    -Body @{
        monitoringState = "MONITORING"
        charging = $true
        batteryPct = 85
        pendingEvents = 0
        notificationsEnabled = $true
        batteryOptimizationExempt = $false
        deviceTime = [DateTimeOffset]::UtcNow.ToString("o")
    } | Out-Null
$status = Invoke-Api -Method "GET" -Path "/sheds/$shedId/status" -Headers @{ Authorization = "Bearer $caretakerToken" }
if ($status.heartbeatStatus -ne "FRESH") { throw "expected FRESH heartbeatStatus" }
Write-Host "7. heartbeat & status OK"
Write-Host "Smoke check PASSED [$runTag]."
