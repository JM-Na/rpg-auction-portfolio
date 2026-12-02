[CmdletBinding()]
param(
    [Security.SecureString]$SellerPassword,
    [Security.SecureString]$BidderPassword
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'local-auction-support.ps1')

$root = Split-Path -Parent $PSScriptRoot
$composeFile = Join-Path $root 'compose.demo.yaml'
$project = 'rpg-auction-demo'
$database = 'rpg_auction_demo'
$volumeName = "${project}_postgres-data"
$dbPort = 25432
$appPort = 18082
$webPort = 15173
$appUrl = "http://127.0.0.1:$appPort"
$webUrl = "http://127.0.0.1:$webPort"
$compose = @('compose', '--project-name', $project, '--file', $composeFile)

function Assert-DemoTarget {
    # Validate Compose and any existing resources before starting PostgreSQL or the app's Flyway migration.
    $config = Invoke-LocalAuctionDocker $dockerContext ($compose + @('config', '--format', 'json')) |
        Out-String | ConvertFrom-Json
    $service = $config.services.postgres
    Assert-Equal $config.name $project 'Demo project'
    Assert-Equal $service.image 'postgres:17' 'Demo PostgreSQL image'
    Assert-Equal $service.environment.POSTGRES_DB $database 'Demo database'
    Assert-Equal $service.environment.POSTGRES_USER $database 'Demo database user'
    $port = @($service.ports)
    Assert-Equal $port.Count 1 'Demo published port count'
    Assert-Equal $port[0].host_ip '127.0.0.1' 'Demo database bind address'
    Assert-Equal $port[0].published $dbPort 'Demo database host port'
    Assert-Equal $port[0].target 5432 'Demo database container port'
    $mount = @($service.volumes)
    Assert-Equal $mount.Count 1 'Demo mount count'
    Assert-Equal $mount[0].type 'volume' 'Demo mount type'
    Assert-Equal $mount[0].target '/var/lib/postgresql/data' 'Demo mount destination'
    $volume = $config.volumes.($mount[0].source)
    Assert-Equal $volume.name $volumeName 'Demo volume name'
    $external = $volume.PSObject.Properties['external']
    if ($null -ne $external -and $external.Value) { throw 'Demo database volume must not be external.' }
    $driver = $volume.PSObject.Properties['driver']
    $options = $volume.PSObject.Properties['driver_opts']
    $driverName = if ($null -eq $driver) { 'local' } else { $driver.Value }
    $driverOptions = if ($null -ne $options) { $options.Value }
    Assert-LocalAuctionVolumeStorage $driverName $driverOptions

    Assert-PortFree $appPort
    Assert-PortFree $webPort
    $existing = Get-LocalAuctionContainer $dockerContext $project $composeFile $database $dbPort $volumeName
    if ($null -eq $existing -or -not $existing.State.Running) { Assert-PortFree $dbPort }
    Assert-LocalAuctionVolume $dockerContext $project $volumeName
}

function Invoke-DemoSql([string]$Sql) {
    $current = Get-LocalAuctionContainer $dockerContext $project $composeFile $database $dbPort $volumeName
    if ($null -eq $current -or -not $current.State.Running -or $current.Id -cne $container.Id) {
        throw 'The verified demo database container is no longer running.'
    }
    Invoke-LocalAuctionDocker $dockerContext @('exec', $current.Id, 'psql', '-X', '-v', 'ON_ERROR_STOP=1',
        '-U', $database, '-d', $database, '-qAt', '-c', $Sql)
}

function Invoke-DemoApi([string]$Method, [string]$Path, [int]$Status, $Session = $null, $Body = $null, $Csrf = $null) {
    Invoke-LocalAuctionApi $appUrl $Method $Path $Status $Session $Body $Csrf
}

function Get-DemoId($Value) {
    $number = 0L
    if ([string]$Value -cnotmatch '^[1-9][0-9]{0,18}$' -or -not [long]::TryParse([string]$Value, [ref]$number)) {
        throw 'Expected a positive BIGINT identifier from the demo database or API.'
    }
    [string]$Value
}

function Assert-DemoPassword([Security.SecureString]$Password, [string]$Role) {
    $secret = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($Password)
    try {
        $value = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($secret)
        # Count Unicode code points as signup does. A surrogate pair is one character, and either half alone is invalid.
        if (-not [regex]::IsMatch($value, '\A(?:[\uD800-\uDBFF][\uDC00-\uDFFF]|[^\uD800-\uDFFF]){15,128}\z')) {
            throw "$Role demo password must contain 15 to 128 Unicode characters."
        }
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($secret)
    }
}

function New-DemoMember([string]$LoginId, [Security.SecureString]$Password, [string]$DisplayName) {
    $session = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
    $csrf = (Invoke-DemoApi 'GET' '/auth/csrf' 200 $session).Body
    $secret = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($Password)
    try {
        $credentials = @{ loginId = $LoginId; password = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($secret) }
        $member = (Invoke-DemoApi 'POST' '/members' 201 $session ($credentials + @{ displayName = $DisplayName }) $csrf).Body
        $login = (Invoke-DemoApi 'POST' '/auth/login' 200 $session $credentials $csrf).Body
        Assert-Equal $login.memberId $member.memberId 'Authenticated demo member'
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($secret)
    }
    [pscustomobject]@{
        Id = Get-DemoId $member.memberId
        LoginId = $LoginId
        Session = $session
        Csrf = (Invoke-DemoApi 'GET' '/auth/csrf' 200 $session).Body
    }
}

function Get-DemoWallet($Member, [long]$Available, [long]$Reserved) {
    $wallet = (Invoke-DemoApi 'GET' '/me/wallet' 200 $Member.Session).Body
    Assert-Equal $wallet.memberId $Member.Id 'Wallet member'
    Assert-Equal $wallet.availableGold $Available 'Available Gold'
    Assert-Equal $wallet.reservedGold $Reserved 'Reserved Gold'
    Assert-Equal $wallet.totalGold ($Available + $Reserved) 'Total Gold'
    $wallet
}

function Wait-DemoProcess($Process, [string]$Log, [string]$Pattern, [string]$Name) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        if ($Process.HasExited) { throw "$Name exited before it was ready." }
        if (Select-String -LiteralPath $Log -Pattern $Pattern -Quiet -ErrorAction SilentlyContinue) { return }
        Start-Sleep -Milliseconds 250
    } while ($timer.Elapsed.TotalSeconds -lt 45)
    throw "$Name did not start within 45 seconds."
}

function Add-DemoSamples($Seller) {
    # Keep the five fixtures atomic and record the item ID assigned to each case.
    $sql = @'
BEGIN;
CREATE TEMP TABLE demo_samples (
    label text, level smallint, attack integer, critical integer, starting_gold integer, item_id bigint
) ON COMMIT DROP;
INSERT INTO demo_samples (label, level, attack, critical, starting_gold) VALUES
    ('A', 0, NULL, NULL, 300),
    ('B', 4, 10, 250, 500),
    ('C', 5, 20, NULL, 350),
    ('D', 5, 20, 200, 400),
    ('E', 6, 20, 300, 450);
DO $seed$
DECLARE
    definition_id bigint;
    instance_id bigint;
    sample record;
BEGIN
    INSERT INTO item_definitions (code, name)
    VALUES ('DEMO___RUN__', U&'\C2DC\C5F0-__RUN__') RETURNING id INTO definition_id;
    FOR sample IN SELECT * FROM demo_samples ORDER BY label LOOP
        INSERT INTO item_instances (item_definition_id, owner_member_id, enhancement_level)
        VALUES (definition_id, __SELLER__, sample.level) RETURNING id INTO instance_id;
        INSERT INTO item_instance_options (item_id, option_code, value)
        SELECT instance_id, option_code, value
        FROM (VALUES ('ATTACK_POWER', sample.attack), ('CRITICAL_RATE', sample.critical)) AS spec(option_code, value)
        WHERE value IS NOT NULL;
        UPDATE demo_samples SET item_id = instance_id WHERE label = sample.label;
    END LOOP;
END
$seed$;
SELECT json_build_object('samples', json_agg(demo_samples ORDER BY label)) FROM demo_samples;
COMMIT;
'@
    (Invoke-DemoSql ($sql.Replace('__RUN__', $runId).Replace('__SELLER__', $Seller.Id)) | ConvertFrom-Json).samples
}

function Open-DemoAuctions($Seller, $Listings) {
    # All five must still be waiting and have no bids. A count mismatch rolls the timestamp changes back.
    $rows = ($Listings | ForEach-Object { "($($_.auctionId),$($_.itemId))" }) -join ','
    $sql = @'
DO $open$
DECLARE affected integer;
BEGIN
    UPDATE auctions a SET listed_at = statement_timestamp() - interval '6 minutes',
        starts_at = statement_timestamp() - interval '1 minute',
        ends_at = statement_timestamp() - interval '1 minute' + interval '12 hours'
    FROM (VALUES __ROWS__) AS sample(auction_id, item_id)
    WHERE a.id = sample.auction_id AND a.item_id = sample.item_id AND a.seller_id = __SELLER__
        AND a.status = 'OPEN' AND a.current_bid_id IS NULL AND a.starts_at > statement_timestamp();
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 5 THEN RAISE EXCEPTION 'Expected five waiting demo auctions'; END IF;
END
$open$;
'@
    Invoke-DemoSql ($sql.Replace('__ROWS__', $rows).Replace('__SELLER__', $Seller.Id)) | Out-Null
}

function Close-DemoAuction($Seller, $Bidder, $Listing) {
    $auctionId = $Listing.auctionId
    $itemId = $Listing.itemId
    # Shorten only the current run's B auction after the actual 500-Gold bid has committed.
    $bidId = Invoke-DemoSql @"
UPDATE auctions a SET ends_at = b.accepted_at + interval '1 microsecond'
FROM bids b
WHERE a.id = $auctionId AND a.item_id = $itemId AND a.seller_id = $($Seller.Id)
    AND a.status = 'OPEN' AND a.current_bid_id = b.id AND b.auction_id = a.id
    AND b.bidder_id = $($Bidder.Id) AND b.amount = 500
    AND a.starts_at <= b.accepted_at AND b.accepted_at + interval '1 microsecond' <= statement_timestamp()
    AND a.ends_at > statement_timestamp()
RETURNING b.id
"@
    if (-not $bidId) {
        Write-Host 'Place the 500 Gold bid on sample B using this run''s bidder, then enter settle again.'
        return
    }
    $path = "/auctions/$auctionId"
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
        $detail = (Invoke-DemoApi 'GET' $path 200).Body
        if ($detail.phase -ceq 'SOLD') { break }
        Start-Sleep -Milliseconds 500
    } while ($timer.Elapsed.TotalSeconds -lt 30)
    Assert-Equal $detail.phase 'SOLD' 'Demo settlement phase'
    Assert-Equal $detail.highestBidGold 500 'Demo winning bid'
    $sellerWallet = Get-DemoWallet $Seller 1500 0
    $bidderWallet = Get-DemoWallet $Bidder 500 0
    $winnerItems = @((Invoke-DemoApi 'GET' '/me/items' 200 $Bidder.Session).Body.items |
        Where-Object itemId -CEQ $itemId)
    $sellerItems = @((Invoke-DemoApi 'GET' '/me/items' 200 $Seller.Session).Body.items |
        Where-Object itemId -CEQ $itemId)
    Assert-Equal $winnerItems.Count 1 'Winner inventory transfer'
    Assert-Equal $winnerItems[0].status 'AVAILABLE' 'Transferred item status'
    Assert-Equal $sellerItems.Count 0 'Seller inventory transfer'
    Assert-Equal (Invoke-DemoSql "SELECT owner_member_id FROM item_instances WHERE id = $itemId") $Bidder.Id 'Database owner'
    $receipt = (Invoke-DemoApi 'GET' "$path/bids/$bidId" 200 $Bidder.Session).Body
    Assert-Equal $receipt.amount 500 'Approved bid detail'
    [pscustomobject]@{ auctionId = $auctionId; itemId = $itemId; bidId = $bidId; phase = $detail.phase
        sellerWallet = $sellerWallet; bidderWallet = $bidderWallet; winnerId = $Bidder.Id }
}

# Fixed endpoints keep database writes inside the verified demo project.
$overrides = @(Get-ChildItem Env: | Where-Object {
    $_.Name -match '^(R2DBC_|FLYWAY_|SPRING_|COMPOSE_|DOCKER_HOST$|JAVA_TOOL_OPTIONS$|JDK_JAVA_OPTIONS$|_JAVA_OPTIONS$)'
} | Select-Object -ExpandProperty Name)
if ($overrides.Count -gt 0) { throw "Connection or JVM environment overrides are not supported: $($overrides -join ', ')." }
$dockerContext = Get-LocalAuctionDockerContext
Assert-Equal (Invoke-LocalAuctionDocker $dockerContext @('info', '--format', '{{.OSType}}')) 'linux' 'Demo Docker engine OS'

$lock = [Threading.Mutex]::new($false, 'Local\rpg-auction-demo')
$ownsLock = $false
$app = $web = $null
$runId = [Guid]::NewGuid().ToString('N').Substring(0, 16)
$logs = Join-Path ([IO.Path]::GetTempPath()) "$project-$runId"
$stage = 'preflight'
Push-Location -LiteralPath $root
try {
    try { $ownsLock = $lock.WaitOne(0) }
    catch [Threading.AbandonedMutexException] { $ownsLock = $true }
    if (-not $ownsLock) { throw 'Another demo launcher is running.' }
    Assert-DemoTarget

    $frontend = Join-Path $root 'frontend'
    $vite = Join-Path $frontend 'node_modules/vite/bin/vite.js'
    if (-not (Test-Path -LiteralPath $vite -PathType Leaf)) { throw 'Install dependencies with npm.cmd --prefix frontend ci.' }
    $node = (Get-Command node.exe -ErrorAction Stop).Source
    $expectedNode = (Get-Content -LiteralPath (Join-Path $frontend '.node-version') -Raw).Trim()
    Assert-Equal (& $node --version) "v$expectedNode" 'Demo Node version'
    if ($null -eq $SellerPassword) { $SellerPassword = Read-Host 'Seller demo password (15 to 128 characters)' -AsSecureString }
    if ($null -eq $BidderPassword) { $BidderPassword = Read-Host 'Bidder demo password (15 to 128 characters)' -AsSecureString }
    Assert-DemoPassword $SellerPassword 'Seller'
    Assert-DemoPassword $BidderPassword 'Bidder'

    $stage = 'build and database'
    & .\gradlew.bat --no-daemon bootJar | Out-Host
    if ($LASTEXITCODE -ne 0) { throw 'Gradle bootJar failed.' }
    $jar = Get-Item -LiteralPath 'build/libs/rpg-auction-0.0.1-SNAPSHOT.jar'
    Assert-DemoTarget
    Invoke-LocalAuctionDocker $dockerContext ($compose + @('up', '-d', '--wait', '--wait-timeout', '45', 'postgres')) | Out-Host
    $container = Get-LocalAuctionContainer $dockerContext $project $composeFile $database $dbPort $volumeName
    if ($null -eq $container -or -not $container.State.Running) { throw 'The demo database is not running.' }
    Assert-LocalAuctionVolume $dockerContext $project $volumeName
    Assert-Equal (Invoke-DemoSql 'SELECT current_database()') $database 'Connected demo database'
    [void][IO.Directory]::CreateDirectory($logs)

    $stage = 'Spring and Vite startup'
    $java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { (Get-Command java.exe).Source }
    $appLog = Join-Path $logs 'app.log'
    $app = Start-Process -FilePath $java -ArgumentList @(
        '-jar', ('"{0}"' -f $jar.FullName),
        '--spring.config.location=classpath:/application.properties',
        '--server.address=127.0.0.1', "--server.port=$appPort",
        "--spring.r2dbc.url=r2dbc:postgresql://127.0.0.1:${dbPort}/$database",
        "--spring.r2dbc.username=$database", "--spring.r2dbc.password=$database",
        "--spring.flyway.url=jdbc:postgresql://127.0.0.1:${dbPort}/$database",
        "--spring.flyway.user=$database", "--spring.flyway.password=$database",
        '--spring.flyway.enabled=true', '--auction.settlement.scheduling.enabled=true'
    ) -WindowStyle Hidden -RedirectStandardOutput $appLog -RedirectStandardError (Join-Path $logs 'app-error.log') -PassThru
    Wait-DemoProcess $app $appLog 'Started RpgAuctionApplication in ' 'Spring'
    Assert-Equal (Invoke-DemoSql "SELECT count(*) FROM flyway_schema_history WHERE success AND version = '8'") '1' 'Flyway V8'

    $viteLog = Join-Path $logs 'vite.log'
    $priorTarget = $env:RPG_AUCTION_API_TARGET
    try {
        $env:RPG_AUCTION_API_TARGET = $appUrl
        $web = Start-Process -FilePath $node -WorkingDirectory $frontend -ArgumentList @(
            ('"{0}"' -f $vite), '--host', '127.0.0.1', '--port', $webPort, '--strictPort'
        ) -WindowStyle Hidden -RedirectStandardOutput $viteLog -RedirectStandardError (Join-Path $logs 'vite-error.log') -PassThru
    } finally {
        $env:RPG_AUCTION_API_TARGET = $priorTarget
    }
    Wait-DemoProcess $web $viteLog '127\.0\.0\.1:15173' 'Vite'
    [void](Invoke-WebRequest "$webUrl/market" -Headers @{ Accept = 'text/html' } -UseBasicParsing -TimeoutSec 10)
    [void](Invoke-LocalAuctionApi $webUrl 'GET' '/auctions?limit=1' 200 $null)

    $stage = 'demo seed'
    $seller = New-DemoMember "demo_s_$runId" $SellerPassword 'Demo seller'
    $bidder = New-DemoMember "demo_b_$runId" $BidderPassword 'Demo bidder'
    [void](Get-DemoWallet $seller 1000 0)
    [void](Get-DemoWallet $bidder 1000 0)
    # The same cookie jar must reach the same authenticated Spring session through Vite.
    $proxied = (Invoke-LocalAuctionApi $webUrl 'GET' '/auth/csrf' 200 $seller.Session).Body
    Assert-Equal $proxied.memberId $seller.Id 'Vite proxy demo session'

    $samples = @(Add-DemoSamples $seller)
    Assert-Equal $samples.Count 5 'Demo seeded item count'
    $listings = @(foreach ($sample in $samples) {
        $itemId = Get-DemoId $sample.item_id
        $result = Invoke-DemoApi 'POST' '/auctions' 201 $seller.Session @{
            itemId = $itemId; startingBidGold = $sample.starting_gold; durationHours = 12
            requestId = [Guid]::NewGuid().ToString()
        } $seller.Csrf
        $auctionId = Get-DemoId $result.Body.auctionId
        $path = "/auctions/$auctionId"
        Assert-Equal $result.Location $path 'Demo listing location'
        $detail = (Invoke-DemoApi 'GET' $path 200).Body
        Assert-Equal $detail.phase 'WAITING' 'New demo auction phase'
        Assert-Equal $detail.itemSpec.enhancementLevel $sample.level 'Registered enhancement'
        $actualOptions = @($detail.itemSpec.options | ForEach-Object { "$($_.code)=$($_.value)" })
        $expectedOptions = @(if ($null -ne $sample.attack) { "ATTACK_POWER=$($sample.attack)" }
            if ($null -ne $sample.critical) { "CRITICAL_RATE=$($sample.critical)" })
        Assert-Equal ($actualOptions -join ',') ($expectedOptions -join ',') 'Registered options'
        [pscustomobject]@{ label = $sample.label; itemId = $itemId; auctionId = $auctionId
            url = "$webUrl/market/$auctionId"; startingBidGold = $sample.starting_gold }
    })
    Open-DemoAuctions $seller $listings
    foreach ($listing in $listings) {
        Assert-Equal (Invoke-DemoApi 'GET' "/auctions/$($listing.auctionId)" 200).Body.phase 'BIDDING' 'Open demo auction'
    }

    $stage = 'live demo'
    # Print identifiers and navigation details; passwords and session credentials stay in memory.
    $search = ([string][char]0xC2DC + [char]0xC5F0 + "-$runId")
    $ready = [pscustomobject]@{ runId = $runId; marketUrl = "$webUrl/market"; search = $search
        sellerLogin = $seller.LoginId; bidderLogin = $bidder.LoginId; sellerId = $seller.Id; bidderId = $bidder.Id
        listings = $listings }
    Write-Host 'Use isolated browser sessions for the seller and bidder. Bid 500 Gold on B, then enter settle. Enter q to quit.'
    Write-Output ('DEMO_READY ' + ($ready | ConvertTo-Json -Depth 5 -Compress))
    $trade = $listings | Where-Object label -CEQ 'B'
    $settled = $false
    while ($true) {
        $command = [Console]::ReadLine()
        if ($null -eq $command -or $command.Trim() -ceq 'q') { break }
        if ($command.Trim() -cne 'settle') { Write-Host 'Enter settle or q.'; continue }
        if ($settled) { Write-Host 'Sample B is already settled.'; continue }
        $result = Close-DemoAuction $seller $bidder $trade
        if ($null -ne $result) {
            $settled = $true
            Write-Output ('DEMO_SETTLED ' + ($result | ConvertTo-Json -Depth 5 -Compress))
        }
    }
} catch {
    throw "Demo $runId failed during $stage. $($_.Exception.Message) Logs: $logs"
} finally {
    foreach ($process in @($web, $app)) {
        if ($null -ne $process -and -not $process.HasExited) {
            Stop-Process -InputObject $process -ErrorAction SilentlyContinue
            [void]$process.WaitForExit(10000)
        }
    }
    if ($ownsLock) { $lock.ReleaseMutex() }
    $lock.Dispose()
    Pop-Location
}
