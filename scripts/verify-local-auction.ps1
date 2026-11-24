[CmdletBinding()]
param()

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $PSScriptRoot
$composeFile = Join-Path $root 'compose.scenario.yaml'
$project = 'rpg-auction-scenario'
$volumeName = "${project}_postgres-data"
$database = 'rpg_auction_scenario'
$dbPort = 15432
$appPort = 18081
$baseUrl = "http://127.0.0.1:$appPort"

function Assert-Equal($Actual, $Expected, [string]$Label) {
    if ($Actual -cne $Expected) {
        throw "$Label expected '$Expected', got '$Actual'."
    }
}

function Assert-PortFree([int]$Port) {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $Port)
    $listener.ExclusiveAddressUse = $true
    try { $listener.Start() }
    catch [Net.Sockets.SocketException] { throw "Loopback port $Port is occupied." }
    finally { $listener.Stop() }
}

function Invoke-Docker([string[]]$Command) {
    $result = & docker --context $dockerContext @Command
    if ($LASTEXITCODE -ne 0) { throw "Docker command failed: $($Command[0])." }
    $result
}

function Get-ScenarioContainer {
    $ids = @(Invoke-Docker @('ps', '-aq', '--filter', "label=com.docker.compose.project=$project",
            '--filter', 'label=com.docker.compose.service=postgres'))
    if ($ids.Count -eq 0) { return $null }
    Assert-Equal $ids.Count 1 'Scenario database container count'
    $container = (Invoke-Docker @('inspect', $ids[0]) | Out-String | ConvertFrom-Json)[0]
    $labels = $container.Config.Labels
    $configuredFile = [IO.Path]::GetFullPath($labels.'com.docker.compose.project.config_files')
    if ($configuredFile -ine $composeFile) { throw 'Scenario container was created from a different Compose file.' }
    $binding = @($container.HostConfig.PortBindings.'5432/tcp')
    Assert-Equal $binding.Count 1 'Scenario database port binding count'
    Assert-Equal $binding[0].HostIp '127.0.0.1' 'Scenario database bind address'
    Assert-Equal $binding[0].HostPort ([string]$dbPort) 'Scenario database host port'
    $mount = @($container.Mounts | Where-Object { $_.Destination -eq '/var/lib/postgresql/data' })
    Assert-Equal $mount.Count 1 'Scenario database data mount count'
    Assert-Equal $mount[0].Type 'volume' 'Scenario database data mount type'
    Assert-Equal $mount[0].Name $volumeName 'Scenario database volume'
    if ($container.Config.Env -cnotcontains "POSTGRES_DB=$database") { throw 'Scenario container database name differs.' }
    $container
}

function Invoke-ScenarioSql([string]$Sql) {
    # The container ID was checked after Compose started. Never accept a client-supplied connection string.
    Invoke-Docker @('exec', $container.Id, 'psql', '-X', '-v', 'ON_ERROR_STOP=1',
        '-U', $database, '-d', $database, '-qAt', '-c', $Sql)
}

function Invoke-Api([string]$Method, [string]$Path, [int]$Status, $Session, $Body = $null, $Csrf = $null) {
    $options = @{
        Uri = $baseUrl + $Path
        Method = $Method
        UseBasicParsing = $true
        TimeoutSec = 10
        MaximumRedirection = 0
    }
    if ($null -ne $Session) { $options.WebSession = $Session }
    if ($null -ne $Body) {
        $options.ContentType = 'application/json; charset=utf-8'
        $options.Body = ConvertTo-Json -InputObject $Body -Compress
    }
    if ($null -ne $Csrf) { $options.Headers = @{ $Csrf.headerName = $Csrf.token } }
    try { $response = Invoke-WebRequest @options }
    catch {
        $httpResponse = $_.Exception.Response
        if ($null -ne $httpResponse) { throw "$Method $Path returned HTTP $([int]$httpResponse.StatusCode)." }
        throw "$Method $Path could not reach the local app."
    }
    Assert-Equal ([int]$response.StatusCode) $Status "$Method $Path HTTP status"
    [pscustomobject]@{ Body = ConvertFrom-Json -InputObject $response.Content; Location = [string]$response.Headers['Location'] }
}

function Get-NumericId($Value, [string]$Label) {
    if ($Value -isnot [string] -or $Value -cnotmatch '^[1-9][0-9]{0,18}$') {
        throw "$Label must be a positive decimal identifier."
    }
    $Value
}

function New-ScenarioMember([string]$LoginId) {
    # Each participant keeps a separate cookie jar. Login rotates the cookie and requires a fresh CSRF token.
    $session = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
    $token = (Invoke-Api 'GET' '/auth/csrf' 200 $session).Body
    $credentials = @{ loginId = $LoginId; password = [Guid]::NewGuid().ToString('N') }
    $signup = $credentials.Clone()
    $signup.displayName = $LoginId
    $member = (Invoke-Api 'POST' '/members' 201 $session $signup $token).Body
    $id = Get-NumericId $member.memberId 'Member ID'
    $createdMembers.Add($id)
    $login = (Invoke-Api 'POST' '/auth/login' 200 $session $credentials $token).Body
    Assert-Equal $login.memberId $id 'Logged-in member ID'
    [pscustomobject]@{ Id = $id; Session = $session; Csrf = (Invoke-Api 'GET' '/auth/csrf' 200 $session).Body }
}

function Assert-Wallet($Member, [long]$Available, [long]$Reserved) {
    $wallet = (Invoke-Api 'GET' '/me/wallet' 200 $Member.Session).Body
    Assert-Equal $wallet.availableGold $Available 'Available Gold'
    Assert-Equal $wallet.reservedGold $Reserved 'Reserved Gold'
    Assert-Equal $wallet.totalGold ($Available + $Reserved) 'Total Gold'
    $wallet
}

function Get-StarterItem($Member) {
    $items = @((Invoke-Api 'GET' '/me/items' 200 $Member.Session).Body.items)
    Assert-Equal $items.Count 1 'Initial inventory size'
    Assert-Equal $items[0].itemCode 'STARTER_DAWNPATH_SWORD' 'Signup item code'
    Assert-Equal $items[0].status 'AVAILABLE' 'Signup item status'
    $items[0]
}

function Get-ScenarioItem($Member) {
    (Invoke-Api 'GET' '/me/items' 200 $Member.Session).Body.items | Where-Object { $_.itemId -ceq $itemId }
}

function Assert-Bid($Actual, $Accepted) {
    foreach ($field in @('auctionId', 'bidId', 'amount', 'acceptedAt')) {
        Assert-Equal $Actual.$field $Accepted.$field "Approved bid $field"
    }
}

# Reject settings that could change the app's database or the Docker connection before any startup or write.
$overrides = @(Get-ChildItem Env: | Where-Object {
    $_.Name -match '^(R2DBC_|FLYWAY_|SPRING_(R2DBC_|FLYWAY_|CONFIG_|APPLICATION_JSON$)|DOCKER_HOST$|JAVA_TOOL_OPTIONS$|JDK_JAVA_OPTIONS$|_JAVA_OPTIONS$)'
} | Select-Object -ExpandProperty Name)
if ($overrides.Count -gt 0) { throw "Connection or JVM environment overrides are not supported: $($overrides -join ', ')."}

$dockerContext = (& docker context show)
if ($LASTEXITCODE -ne 0 -or -not $dockerContext) { throw 'Could not resolve the current Docker context.' }
$dockerContext = $dockerContext.Trim()
$endpoint = & docker context inspect $dockerContext --format '{{.Endpoints.docker.Host}}'
if ($LASTEXITCODE -ne 0 -or $endpoint -notmatch '^npipe:////\./pipe/(docker_engine|dockerDesktopLinuxEngine)$') {
    throw 'The scenario requires a local Windows Docker engine context.'
}
Assert-PortFree $appPort
$existing = Get-ScenarioContainer
if ($null -eq $existing -or -not $existing.State.Running) { Assert-PortFree $dbPort }
$volumes = @(Invoke-Docker @('volume', 'ls', '--format', '{{.Name}}'))
if ($volumes -ccontains $volumeName) {
    $volume = (Invoke-Docker @('volume', 'inspect', $volumeName) | Out-String | ConvertFrom-Json)[0]
    Assert-Equal $volume.Labels.'com.docker.compose.project' $project 'Scenario volume project'
    Assert-Equal $volume.Labels.'com.docker.compose.volume' 'postgres-data' 'Scenario volume role'
}
$compose = @('compose', '--project-name', $project, '--file', $composeFile)

$runId = [Guid]::NewGuid().ToString('N').Substring(0, 20)
$createdMembers = [Collections.Generic.List[string]]::new()
$itemId = $auctionId = $null
$app = $null
$logs = Join-Path ([IO.Path]::GetTempPath()) "$project-$runId"
Push-Location -LiteralPath $root
try {
    & .\gradlew.bat --no-daemon bootJar | Out-Host
    if ($LASTEXITCODE -ne 0) { throw 'Gradle bootJar failed.' }
    $jar = Get-Item -LiteralPath 'build/libs/rpg-auction-0.0.1-SNAPSHOT.jar'
    Assert-PortFree $appPort
    Invoke-Docker ($compose + @('up', '-d', '--wait', '--wait-timeout', '45', 'postgres')) | Out-Host
    $container = Get-ScenarioContainer
    if ($null -eq $container -or -not $container.State.Running) { throw 'Scenario database is not running.' }
    Assert-Equal (Invoke-ScenarioSql 'SELECT current_database()') $database 'Connected database'

    [void][IO.Directory]::CreateDirectory($logs)
    $stdout = Join-Path $logs 'app.log'
    $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { (Get-Command java.exe).Source }
    $app = Start-Process -FilePath $java -ArgumentList @(
        '-jar', ('"{0}"' -f $jar.FullName),
        '--spring.config.location=classpath:/application.properties',
        "--server.address=127.0.0.1", "--server.port=$appPort",
        "--spring.r2dbc.url=r2dbc:postgresql://127.0.0.1:${dbPort}/$database",
        "--spring.r2dbc.username=$database", "--spring.r2dbc.password=$database",
        "--spring.flyway.url=jdbc:postgresql://127.0.0.1:${dbPort}/$database",
        "--spring.flyway.user=$database", "--spring.flyway.password=$database",
        '--spring.flyway.enabled=true', '--auction.settlement.scheduling.enabled=true'
    ) -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError (Join-Path $logs 'app-error.log') -PassThru
    $startup = [Diagnostics.Stopwatch]::StartNew()
    do {
        if ($app.HasExited) { throw 'Scenario app exited before startup completed.' }
        $ready = Select-String -LiteralPath $stdout -Pattern 'Started RpgAuctionApplication in ' -Quiet
        if (-not $ready) { Start-Sleep -Milliseconds 250 }
    } until ($ready -or $startup.Elapsed.TotalSeconds -ge 45)
    if (-not $ready) { throw 'Scenario app did not start within 45 seconds.' }
    Assert-Equal (Invoke-ScenarioSql "SELECT count(*) FROM flyway_schema_history WHERE success AND version = '1'") '1' 'Flyway V1 applied'
    Assert-Equal (Invoke-ScenarioSql "SELECT count(*) FROM flyway_schema_history WHERE success AND version = '7'") '1' 'Flyway V7 applied'

    $seller = New-ScenarioMember "sc_s_$runId"
    $bidder = New-ScenarioMember "sc_b_$runId"
    $initialSellerWallet = Assert-Wallet $seller 1000 0
    $initialBidderWallet = Assert-Wallet $bidder 1000 0
    $sellerStarter = Get-StarterItem $seller
    $bidderStarter = Get-StarterItem $bidder
    $itemId = Get-NumericId $sellerStarter.itemId 'Seller signup item ID'
    $bidderItemId = Get-NumericId $bidderStarter.itemId 'Bidder signup item ID'
    if ($itemId -ceq $bidderItemId) { throw 'The seller and bidder have the same signup item.' }

    $registration = Invoke-Api 'POST' '/auctions' 201 $seller.Session @{
        itemId = $itemId; startingBidGold = 500; durationHours = 12; requestId = [Guid]::NewGuid().ToString()
    } $seller.Csrf
    $auctionId = Get-NumericId $registration.Body.auctionId 'Auction ID'
    $auctionPath = "/auctions/$auctionId"
    Assert-Equal $registration.Location $auctionPath 'Auction Location'
    Assert-Equal (Invoke-Api 'GET' $auctionPath 200 $null).Body.phase 'WAITING' 'Registered auction phase'
    $held = Get-ScenarioItem $seller
    Assert-Equal $held.status 'AUCTION_HELD' 'Seller item after registration'
    Assert-Equal $held.holdingAuctionId $auctionId 'Holding auction ID'

    # Only move this run's timestamps. The bid and settlement state changes come from the application.
    $scope = "a.id = $auctionId AND a.seller_id = $($seller.Id) AND a.item_id = $itemId AND a.status = 'OPEN'"
    Assert-Equal (Invoke-ScenarioSql @"
UPDATE auctions a SET listed_at = statement_timestamp() - interval '6 minutes',
    starts_at = statement_timestamp() - interval '1 minute',
    ends_at = statement_timestamp() - interval '1 minute' + interval '12 hours'
WHERE $scope AND a.current_bid_id IS NULL AND a.starts_at > statement_timestamp()
RETURNING a.id
"@) $auctionId 'Opened auction ID'
    Assert-Equal (Invoke-Api 'GET' $auctionPath 200 $null).Body.phase 'BIDDING' 'Opened auction phase'
    $accepted = Invoke-Api 'POST' "$auctionPath/bids" 201 $bidder.Session @{
        amount = 500; requestId = [Guid]::NewGuid().ToString()
    } $bidder.Csrf
    $bidId = Get-NumericId $accepted.Body.bidId 'Bid ID'
    $bidPath = "$auctionPath/bids/$bidId"
    Assert-Equal $accepted.Location $bidPath 'Bid Location'
    Assert-Equal $accepted.Body.auctionId $auctionId 'Accepted bid auction'
    Assert-Equal $accepted.Body.amount 500 'Accepted bid amount'
    Assert-Bid (Invoke-Api 'GET' $bidPath 200 $bidder.Session).Body $accepted.Body
    $history = (Invoke-Api 'GET' '/me/bids' 200 $bidder.Session).Body
    Assert-Equal @($history.items).Count 1 'Bid history count'
    Assert-Bid $history.items[0] $accepted.Body
    $reservedWallet = Assert-Wallet $bidder 500 500

    Assert-Equal (Invoke-ScenarioSql @"
UPDATE auctions a SET ends_at = b.accepted_at + interval '1 microsecond'
FROM bids b
WHERE $scope AND a.current_bid_id = b.id AND b.auction_id = a.id
    AND b.id = $bidId AND b.bidder_id = $($bidder.Id)
    AND a.starts_at <= b.accepted_at AND b.accepted_at + interval '1 microsecond' <= statement_timestamp()
RETURNING a.id
"@) $auctionId 'Expired auction ID'
    $settlement = [Diagnostics.Stopwatch]::StartNew()
    do {
        $result = (Invoke-Api 'GET' $auctionPath 200 $null).Body
        if ($result.status -ne 'OPEN') { break }
        Start-Sleep -Milliseconds 500
    } while ($settlement.Elapsed.TotalSeconds -lt 30)
    Assert-Equal $result.status 'CLOSED' "Settlement status (last phase $($result.phase))"
    Assert-Equal $result.phase 'SOLD' 'Settlement phase'
    Assert-Equal $result.highestBidGold 500 'Settled price'
    if (-not $result.finalizedAt) { throw 'The settled auction has no finalization time.' }
    $sellerWallet = Assert-Wallet $seller 1500 0
    $bidderWallet = Assert-Wallet $bidder 500 0
    $totalGold = $sellerWallet.totalGold + $bidderWallet.totalGold
    Assert-Equal $totalGold ($initialSellerWallet.totalGold + $initialBidderWallet.totalGold) 'Combined Gold'
    if ($null -ne (Get-ScenarioItem $seller)) { throw 'The seller still owns the settled item.' }
    $wonItem = Get-ScenarioItem $bidder
    Assert-Equal $wonItem.status 'AVAILABLE' 'Winner item after settlement'
    Assert-Equal $wonItem.itemCode $sellerStarter.itemCode 'Winner item code'
    Assert-Equal $wonItem.holdingAuctionId $null 'Winner item holding auction ID'
    Assert-Equal (Invoke-ScenarioSql "SELECT owner_member_id FROM item_instances WHERE id = $itemId") $bidder.Id 'Settled item owner ID'

    $sold = @((Invoke-Api 'GET' '/me/auctions?phase=SOLD' 200 $seller.Session).Body.items)
    Assert-Equal $sold.Count 1 'Seller sold auction count'
    foreach ($field in @('auctionId', 'itemId', 'status', 'phase', 'highestBidGold', 'finalizedAt')) {
        Assert-Equal $sold[0].$field $result.$field "Seller auction $field"
    }
    Assert-Bid (Invoke-Api 'GET' $bidPath 200 $bidder.Session).Body $accepted.Body
    $settledHistory = (Invoke-Api 'GET' '/me/bids' 200 $bidder.Session).Body
    Assert-Equal @($settledHistory.items).Count 1 'Settled bid history count'
    Assert-Bid $settledHistory.items[0] $accepted.Body

    [pscustomobject]@{
        runId = $runId
        sellerId = $seller.Id
        bidderId = $bidder.Id
        itemId = $itemId
        itemCode = $sellerStarter.itemCode
        bidderItemId = $bidderItemId
        auctionId = $auctionId
        bidId = $bidId
        acceptedAt = $accepted.Body.acceptedAt
        finalizedAt = $result.finalizedAt
        status = $result.status
        phase = $result.phase
        highestBidGold = $result.highestBidGold
        reservedWallet = $reservedWallet
        sellerWallet = $sellerWallet
        bidderWallet = $bidderWallet
        totalGold = $totalGold
    }
}
catch {
    throw "Scenario $runId failed (members=$($createdMembers -join ','), item=$itemId, auction=$auctionId). $($_.Exception.Message) App logs: $logs"
}
finally {
    if ($null -ne $app -and -not $app.HasExited) {
        Stop-Process -InputObject $app
        [void]$app.WaitForExit(10000)
    }
    Pop-Location
}
