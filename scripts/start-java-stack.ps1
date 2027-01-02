#Requires -Version 5.1
<#
.SYNOPSIS
    Start the JiuwenSwarm personal-edition stack with the Java AgentServer.
.DESCRIPTION
    Opens four console windows in dependency order and waits for each readiness
    signal before starting the next one:
      1. agent-memory      (8137) - personal memory HTTP service, when configured
      2. Java AgentServer  (8766) - reads <data dir>\config\config.yaml
      3. gateway          (19000) - southbound WebSocket to the Java server
      4. frontend         (5173)  - static dist + reverse proxy to the gateway
    The Java server starts even when config.yaml does not exist yet. Save the
    model in the settings panel once; the server re-reads the file on every
    request, so no restart is needed after saving.
    Logs: <this script directory>\.stack-logs\{memory,java,gateway,frontend}.log
.PARAMETER MemoryRepo
    Directory of the agent-memory repository (the directory that holds
    jiuwen_memory_entry). Default: <parent of this repository>\agent-memory
.PARAMETER MemoryPython
    Python interpreter used for agent-memory. Default: <MemoryRepo>\.venv\Scripts\python.exe
.PARAMETER MemoryEndpoint
    Personal agent-memory endpoint used by the Portal launcher. Default http://127.0.0.1:8137.
.PARAMETER MemoryInstallId
    Python personal memory installation id to launch from the read-only install token.
.PARAMETER MemoryInstallHome
    Python personal memory home containing installs\<id>\token.
.PARAMETER JavaPort
    Java AgentServer HTTP port. Default 8766.
.PARAMETER GatewayPort
    Gateway WebChannel port. Default 19000.
.PARAMETER FrontendPort
    Frontend static server port. Default 5173.
.PARAMETER GatewayRepo
    Directory of the agent-gateway repository (the directory that holds .venv).
    Default: <parent of this repository>\agent-gateway
.PARAMETER WebRepo
    Directory of the jiuwenswarm repository (the directory that holds .venv).
    Default: <parent of this repository>\jiuwenswarm
.PARAMETER DataDir
    Data directory of the stack. Default: the AGENT_GATEWAY_DATA_DIR or
    JIUWENSWARM_DATA_DIR environment variable, else <home>\.jiuwenswarm
.PARAMETER NoBrowser
    Do not open the browser when the stack is up.
.PARAMETER Rebuild
    Run the Maven package first. Stop the stack before rebuilding.
.PARAMETER Online
    Let Maven download what is missing. Without it the build runs offline, which
    fails on a machine that has never built the project.
.EXAMPLE
    .\start-java-stack.ps1
.EXAMPLE
    .\start-java-stack.ps1 -GatewayRepo D:\src\agent-gateway -WebRepo D:\src\jiuwenswarm -Rebuild -Online
#>
[CmdletBinding()]
param(
    [int]$JavaPort = 8766,
    [int]$GatewayPort = 19000,
    [int]$FrontendPort = 5173,
    [string]$MemoryRepo,
    [string]$MemoryPython,
    [string]$MemoryEndpoint = 'http://127.0.0.1:8137',
    [string]$MemoryInstallId = '',
    [string]$MemoryInstallHome = '',
    [string]$GatewayRepo,
    [string]$WebRepo,
    [string]$DataDir,
    [switch]$NoBrowser,
    [switch]$Rebuild,
    [switch]$Online
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # Invoke-WebRequest progress bar garbles the console output

$ScriptsDir  = $PSScriptRoot
$JavaRepo    = Split-Path -Parent $ScriptsDir
$ServerDir   = Join-Path $JavaRepo 'service\agent-service-server'
$GatewayRepo = if ($GatewayRepo) { $GatewayRepo } else { Join-Path (Split-Path -Parent $JavaRepo) 'agent-gateway' }
$WebRepo     = if ($WebRepo)     { $WebRepo }     else { Join-Path (Split-Path -Parent $JavaRepo) 'jiuwenswarm' }
$MemoryRepo   = if ($MemoryRepo)   { $MemoryRepo }   else { Join-Path (Split-Path -Parent $JavaRepo) 'agent-memory' }
$MemoryPython = if ($MemoryPython) { $MemoryPython } else { Join-Path $MemoryRepo '.venv\Scripts\python.exe' }
$WebDist     = Join-Path $WebRepo 'jiuwenswarm\channels\web\frontend\dist'
$LogDir      = Join-Path $ScriptsDir '.stack-logs'
$DataDir     = if ($DataDir) { $DataDir }
               elseif ($env:AGENT_GATEWAY_DATA_DIR) { $env:AGENT_GATEWAY_DATA_DIR }
               elseif ($env:JIUWENSWARM_DATA_DIR) { $env:JIUWENSWARM_DATA_DIR }
               else { Join-Path $HOME '.jiuwenswarm' }
$ConfigFile  = Join-Path $DataDir 'config\config.yaml'
$MemoryInstallHome = if ($MemoryInstallHome) { $MemoryInstallHome }
                     elseif ($env:JIUWEN_MEMORY_HOME) { $env:JIUWEN_MEMORY_HOME }
                     elseif ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'jiuwen-memory' }
                     else { Join-Path $HOME '.jiuwen-memory' }
$MemoryInstallDir = if (-not [string]::IsNullOrWhiteSpace($MemoryInstallId)) {
    Join-Path $MemoryInstallHome "installs\$MemoryInstallId"
} else { $null }
$MemoryInstallRecord = if ($MemoryInstallDir) { Join-Path $MemoryInstallDir 'install.json' } else { $null }
$MemoryTokenFile = if ($MemoryInstallDir) { Join-Path $MemoryInstallDir 'token' } else { $null }
$MemoryToken = if ($MemoryTokenFile -and (Test-Path $MemoryTokenFile)) {
    (Get-Content -LiteralPath $MemoryTokenFile -Raw).Trim()
} else { '' }
$MemoryScopeOrg = ''
$MemoryScopeUser = ''
$MemoryScopeSpace = ''
$MemoryScopeAgent = 'main_agent'
if ($MemoryInstallRecord -and (Test-Path $MemoryInstallRecord)) {
    $record = Get-Content -LiteralPath $MemoryInstallRecord -Raw | ConvertFrom-Json
    $MemoryScopeOrg = [string]$record.actor.org
    $MemoryScopeUser = [string]$record.actor.user
    $MemoryScopeSpace = [string]$record.project
    if ($record.actor.agent) { $MemoryScopeAgent = [string]$record.actor.agent }
}

function Fail([string]$Message) {
    Write-Host "[stack] ERROR: $Message" -ForegroundColor Red
    exit 1
}

# The jar name carries the project version, which lives in the root pom as the
# revision property. Reading it keeps the script working after a version bump.
function Get-ProjectVersion {
    $pom = Join-Path $JavaRepo 'pom.xml'
    $match = Select-String -Path $pom -Pattern '<revision>\s*([^<\s]+)\s*</revision>' | Select-Object -First 1
    if (-not $match) { Fail "could not read the revision property from $pom" }
    return $match.Matches[0].Groups[1].Value
}

$Version  = Get-ProjectVersion
$JavaJar  = Join-Path $ServerDir "target\agent-service-server-$Version.jar"
$JavaArgs = "-Dfile.encoding=UTF-8 -jar target\agent-service-server-$Version.jar --server.port=$JavaPort " +
            "--openjiuwen.agent-server.personal-memory.enabled=$([string]::IsNullOrWhiteSpace($MemoryInstallId) -eq $false) " +
            "--openjiuwen.agent-server.personal-memory.endpoint=$MemoryEndpoint " +
            "--openjiuwen.agent-server.personal-memory.install-home=$MemoryInstallHome " +
            "--openjiuwen.service.middleware.memory.enabled=$([string]::IsNullOrWhiteSpace($MemoryToken) -eq $false) " +
            "--openjiuwen.service.middleware.memory.provider=jiuwen2 " +
            "--openjiuwen.service.middleware.memory.endpoint=$MemoryEndpoint " +
            "--openjiuwen.service.middleware.memory.scope-org=$MemoryScopeOrg " +
            "--openjiuwen.service.middleware.memory.scope-user=$MemoryScopeUser " +
            "--openjiuwen.service.middleware.memory.infer-on-sync=true"
if (-not [string]::IsNullOrWhiteSpace($MemoryInstallId)) {
    $JavaArgs += " --openjiuwen.agent-server.personal-memory.install-id=$MemoryInstallId"
}
$MemoryTokenEnvironment = 'OPENJIUWEN_SERVICE_MIDDLEWARE_MEMORY_ENCRYPTED_API_KEY'

Write-Host "[stack] JiuwenSwarm stack with the Java AgentServer" -ForegroundColor Cyan
Write-Host "[stack] repository : $JavaRepo"
Write-Host "[stack] gateway    : $GatewayRepo"
Write-Host "[stack] web        : $WebRepo"
Write-Host "[stack] memory repo: $MemoryRepo"
Write-Host "[stack] data dir   : $DataDir"
Write-Host "[stack] config     : $ConfigFile"
Write-Host "[stack] memory     : $MemoryEndpoint (Portal $(if ($MemoryInstallId) { 'enabled' } else { 'disabled' }))"

$MemoryEnabled = -not [string]::IsNullOrWhiteSpace($MemoryInstallId)
$MemoryPythonPresent = Test-Path $MemoryPython
if ($MemoryEnabled -and -not $MemoryPythonPresent) {
    Fail "missing: $MemoryPython (set -MemoryRepo / -MemoryPython to the agent-memory checkout and its .venv)"
}
foreach ($p in @((Join-Path $GatewayRepo '.venv\Scripts\python.exe'),
                 (Join-Path $WebRepo '.venv\Scripts\python.exe'), $WebDist)) {
    if (-not (Test-Path $p)) { Fail "missing: $p (set -GatewayRepo / -WebRepo to the directories that hold .venv)" }
}
if (-not (Get-Command java -ErrorAction SilentlyContinue)) { Fail 'java not found on PATH (JDK 17)' }
if (-not (Test-Path $JavaJar)) {
    Fail "missing: $JavaJar. Build it first: .\start-java-stack.ps1 -Rebuild [-Online]"
}

$MemoryUri = [Uri]$MemoryEndpoint
$MemoryPort = if ($MemoryUri.Port -gt 0) { $MemoryUri.Port } else { 8137 }
$PortsToCheck = @($JavaPort, $GatewayPort, ($GatewayPort + 1), $FrontendPort)
if ($MemoryEnabled) { $PortsToCheck += $MemoryPort }
$Busy = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
    Where-Object { $_.LocalPort -in $PortsToCheck }
if ($Busy) {
    Fail ("ports already in use: {0}. Run stop-java-stack.ps1 first." -f (($Busy | ForEach-Object { "$($_.LocalPort) (PID $($_.OwningProcess))" }) -join ', '))
}
if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir | Out-Null }

if ($Rebuild) {
    $mavenArgs = @('-B', '-q', '-pl', 'service/agent-service-server', '-am', 'package', '-DskipTests')
    if (-not $Online) { $mavenArgs = @('-o') + $mavenArgs }
    Write-Host "[stack] building the Java server (Maven$(if ($Online) { '' } else { ', offline' }))..." -ForegroundColor Yellow
    Push-Location $JavaRepo
    try {
        & mvn @mavenArgs
        if ($LASTEXITCODE -ne 0) { Fail "mvn package failed (exit $LASTEXITCODE)" }
    }
    finally { Pop-Location }
}

# --- Open one console window that runs a command; its output goes to a UTF-8 log file.
# The process itself writes the file (cmd redirection), so the log stays UTF-8 and
# remains readable with any editor, tail or grep. The window shows the tail of the log.
# The header line is written here, before the window opens: when the command never
# gets as far as writing to the file, the log still exists and says what was started.
function Start-Component {
    param(
        [string]$Name,
        [string]$Title,
        [string]$Directory,
        [string]$Command,
        [string]$EnvironmentVariableName = '',
        [string]$EnvironmentVariableValue = ''
    )
    $log = Join-Path $LogDir "$Name.log"
    if (Test-Path $log) { Remove-Item $log -Force }
    # Written through .NET so that the file has no byte order mark: Windows PowerShell 5.1 adds one
    # with Out-File, and the command output appended afterwards is plain UTF-8.
    $header = "[stack] $(Get-Date -Format s) starting in $Directory`r`n[stack] $Command`r`n"
    [System.IO.File]::WriteAllText($log, $header, (New-Object System.Text.UTF8Encoding($false)))
    $shell = (Get-Process -Id $PID).Path
    $hasEnvironmentSecret = -not [string]::IsNullOrWhiteSpace($EnvironmentVariableName) -and
        -not [string]::IsNullOrWhiteSpace($EnvironmentVariableValue)
    if ($hasEnvironmentSecret) {
        [Environment]::SetEnvironmentVariable($EnvironmentVariableName, $EnvironmentVariableValue, 'Process')
    }
    $inner = "`$Host.UI.RawUI.WindowTitle = '$Title'; " +
             "Set-Location -LiteralPath '$Directory'; " +
             "Write-Host 'log: $log' -ForegroundColor DarkGray; " +
             "cmd.exe /c '$Command >> `"$log`" 2>&1'; " +
             "Write-Host '[process exited]' -ForegroundColor Yellow"
    try {
        Start-Process -FilePath $shell -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-NoExit', '-Command', $inner) | Out-Null
    }
    finally {
        if ($hasEnvironmentSecret) {
            [Environment]::SetEnvironmentVariable($EnvironmentVariableName, $null, 'Process')
        }
    }
    Write-Host "[stack] started $Title  (log: $log)"
}

function Wait-Tcp {
    param([string]$Name, [int]$Port, [int]$TimeoutSec = 120)
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $c = New-Object System.Net.Sockets.TcpClient
        try {
            $iar = $c.BeginConnect('127.0.0.1', $Port, $null, $null)
            if ($iar.AsyncWaitHandle.WaitOne(500) -and $c.Connected) { $c.EndConnect($iar); return $true }
        } catch { } finally { $c.Close() }
        Start-Sleep -Milliseconds 500
    }
    Fail "$Name did not open port $Port within $TimeoutSec s (see $LogDir and the $Name console window)"
}

function Wait-Http {
    param([string]$Name, [string]$Url, [string]$Pattern, [int]$TimeoutSec = 60)
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        try {
            $body = (Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 5).Content
            if ($body -match $Pattern) { return $true }
        } catch { }
        Start-Sleep -Milliseconds 700
    }
    Fail "$Name health check failed within $TimeoutSec s: $Url (see $LogDir and the $Name console window)"
}

function Wait-Log {
    param([string]$Name, [string]$Log, [string]$Pattern, [int]$TimeoutSec = 60)
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        if ((Test-Path $Log) -and (Select-String -Path $Log -Pattern $Pattern -Quiet)) { return $true }
        Start-Sleep -Milliseconds 700
    }
    Fail "$Name did not report '$Pattern' within $TimeoutSec s (see $Log)"
}

# ------------------------------------------------------------- 1. agent-memory
if ($MemoryEnabled) {
    $MemoryHome = if ($MemoryInstallHome) { $MemoryInstallHome } else { Join-Path $HOME '.jiuwen-memory' }
    Write-Host "[stack] starting agent-memory..." -ForegroundColor Cyan
    Start-Component -Name 'memory' -Title 'JiuwenSwarm - agent-memory' -Directory $MemoryRepo `
        -Command "`"$MemoryPython`" -m jiuwen_memory_entry.local.service `"$MemoryHome`""
    Wait-Tcp -Name 'agent-memory' -Port $MemoryPort | Out-Null
    Wait-Http -Name 'agent-memory' -Url "http://127.0.0.1:$MemoryPort/healthz" -Pattern '"status"\s*:\s*"ok"' | Out-Null
    Write-Host "[stack] agent-memory healthy on $MemoryPort" -ForegroundColor Green
}
else {
    Write-Host "[stack] agent-memory is disabled (set -MemoryInstallId to enable it)" -ForegroundColor Yellow
}

# ---------------------------------------------------------------- 2. Java
Write-Host "[stack] starting Java AgentServer..." -ForegroundColor Cyan
Start-Component -Name 'java' -Title 'JiuwenSwarm - Java AgentServer' -Directory $ServerDir -Command "java $JavaArgs" `
    -EnvironmentVariableName $MemoryTokenEnvironment -EnvironmentVariableValue $MemoryToken
Wait-Tcp -Name 'Java AgentServer' -Port $JavaPort | Out-Null
Wait-Http -Name 'Java AgentServer' -Url "http://127.0.0.1:$JavaPort/api/v1/health" -Pattern '"ok"\s*:\s*true' | Out-Null
Write-Host "[stack] Java AgentServer healthy on $JavaPort" -ForegroundColor Green
if (-not (Test-Path $ConfigFile)) {
    Write-Host "[stack] NOTE: $ConfigFile does not exist yet. Save the model in the settings panel; no restart is needed." -ForegroundColor Yellow
}

# -------------------------------------------------------------- 2. gateway
Write-Host "[stack] starting gateway..." -ForegroundColor Cyan
$GatewayLog = Join-Path $LogDir 'gateway.log'
Start-Component -Name 'gateway' -Title 'JiuwenSwarm - gateway' -Directory $GatewayRepo `
    -Command ".venv\Scripts\python.exe -m agent_gateway.app_gateway --agent-server-url ws://127.0.0.1:$JavaPort/ws --host 127.0.0.1 --port $GatewayPort"
Wait-Tcp -Name 'gateway' -Port $GatewayPort | Out-Null
Wait-Log -Name 'gateway' -Log $GatewayLog -Pattern 'Gateway server started' | Out-Null
if (Select-String -Path $GatewayLog -Pattern 'refusing duplicate instance' -Quiet) {
    Fail "another gateway already holds the workspace lock. Stop it first (see $GatewayLog)"
}
if (-not (Select-String -Path $GatewayLog -Pattern 'connected to AgentServer' -Quiet)) {
    Write-Host "[stack] WARN: gateway is up but has not confirmed the link to the Java server (see $GatewayLog)" -ForegroundColor Yellow
}
else {
    Write-Host "[stack] gateway up on $GatewayPort, southbound link to ws://127.0.0.1:$JavaPort/ws confirmed" -ForegroundColor Green
}

# -------------------------------------------------------------- 3. frontend
Write-Host "[stack] starting frontend..." -ForegroundColor Cyan
Start-Component -Name 'frontend' -Title 'JiuwenSwarm - frontend' -Directory $WebRepo `
    -Command ".venv\Scripts\python.exe -m jiuwenswarm.channels.web.app_web --host 127.0.0.1 --port $FrontendPort --proxy-target http://127.0.0.1:$GatewayPort"
Wait-Tcp -Name 'frontend' -Port $FrontendPort | Out-Null
Wait-Http -Name 'frontend' -Url "http://127.0.0.1:$FrontendPort/" -Pattern '<html' | Out-Null
Write-Host "[stack] frontend serving on $FrontendPort" -ForegroundColor Green

# ------------------------------------------------------------------ done
$Url = "http://127.0.0.1:$FrontendPort/"
Write-Host ""
Write-Host "[stack] all configured components are up." -ForegroundColor Cyan
Write-Host "[stack]   open        : $Url"
Write-Host "[stack]   Java config : $ConfigFile  (re-read on every request)"
Write-Host "[stack]   logs        : $LogDir"
Write-Host "[stack]   stop        : .\stop-java-stack.ps1"
if (-not $NoBrowser) { Start-Process $Url }
