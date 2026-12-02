function Assert-Equal($Actual, $Expected, [string]$Label) {
    if ($Actual -cne $Expected) { throw "$Label expected '$Expected', got '$Actual'." }
}

function Assert-PortFree([int]$Port) {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $Port)
    $listener.ExclusiveAddressUse = $true
    try { $listener.Start() }
    catch [Net.Sockets.SocketException] { throw "Loopback port $Port is occupied." }
    finally { $listener.Stop() }
}

function Get-LocalAuctionDockerContext {
    $context = & docker context show
    if ($LASTEXITCODE -ne 0 -or -not $context) { throw 'Could not resolve the current Docker context.' }
    $context = $context.Trim()
    $endpoint = & docker context inspect $context --format '{{.Endpoints.docker.Host}}'
    if ($LASTEXITCODE -ne 0 -or $endpoint -notmatch '^npipe:////\./pipe/(docker_engine|dockerDesktopLinuxEngine)$') {
        throw 'A local Windows Docker engine context is required.'
    }
    $context
}

function Invoke-LocalAuctionDocker([string]$Context, [string[]]$Command) {
    $result = & docker --context $Context @Command
    if ($LASTEXITCODE -ne 0) { throw "Docker command failed: $($Command[0])." }
    $result
}

function Get-LocalAuctionContainer([string]$Context, [string]$Project, [string]$ComposeFile,
        [string]$Database, [int]$Port, [string]$VolumeName) {
    $ids = @(Invoke-LocalAuctionDocker $Context @('ps', '-aq', '--filter', "label=com.docker.compose.project=$Project",
        '--filter', 'label=com.docker.compose.service=postgres'))
    if ($ids.Count -eq 0) { return $null }
    Assert-Equal $ids.Count 1 'Local auction database container count'
    $container = (Invoke-LocalAuctionDocker $Context @('inspect', $ids[0]) | Out-String | ConvertFrom-Json)[0]
    $configuredFile = [IO.Path]::GetFullPath($container.Config.Labels.'com.docker.compose.project.config_files')
    if ($configuredFile -ine $ComposeFile) { throw 'Database container was created from a different Compose file.' }
    $binding = @($container.HostConfig.PortBindings.'5432/tcp')
    Assert-Equal $binding.Count 1 'Database port binding count'
    Assert-Equal $binding[0].HostIp '127.0.0.1' 'Database bind address'
    Assert-Equal $binding[0].HostPort ([string]$Port) 'Database host port'
    $mount = @($container.Mounts | Where-Object { $_.Destination -eq '/var/lib/postgresql/data' })
    Assert-Equal $mount.Count 1 'Database data mount count'
    Assert-Equal $mount[0].Type 'volume' 'Database data mount type'
    Assert-Equal $mount[0].Name $VolumeName 'Database volume'
    if ($container.Config.Env -cnotcontains "POSTGRES_DB=$Database") { throw 'Container database name differs.' }
    $container
}

function Assert-LocalAuctionVolumeStorage([string]$Driver, $Options) {
    Assert-Equal $Driver 'local' 'Database volume driver'
    # A named local volume can still bind another directory or mount external storage through driver options.
    if ($null -ne $Options -and @($Options.PSObject.Properties).Count -ne 0) {
        throw 'Database volume must not use driver options.'
    }
}

function Assert-LocalAuctionVolume([string]$Context, [string]$Project, [string]$VolumeName) {
    $volumes = @(Invoke-LocalAuctionDocker $Context @('volume', 'ls', '--format', '{{.Name}}'))
    if ($volumes -ccontains $VolumeName) {
        $volume = (Invoke-LocalAuctionDocker $Context @('volume', 'inspect', $VolumeName) | Out-String | ConvertFrom-Json)[0]
        Assert-Equal $volume.Labels.'com.docker.compose.project' $Project 'Database volume project'
        Assert-Equal $volume.Labels.'com.docker.compose.volume' 'postgres-data' 'Database volume role'
        Assert-LocalAuctionVolumeStorage $volume.Driver $volume.Options
    }
}

function Invoke-LocalAuctionApi([string]$BaseUrl, [string]$Method, [string]$Path, [int]$Status,
        $Session, $Body = $null, $Csrf = $null) {
    $options = @{
        Uri = $BaseUrl + $Path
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
    [pscustomobject]@{
        Body = ConvertFrom-Json -InputObject $response.Content
        Location = [string]$response.Headers['Location']
    }
}
