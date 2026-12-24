#Requires -Version 5.1
<#
.SYNOPSIS
    Start the enterprise-edition local debugging environment with the Java AgentServer.
.DESCRIPTION
    Starts the two long-running components of the enterprise request path on one
    Windows machine and verifies that they work together:

      1. Runtime Manager (8091) - routes sessions to pods and starts the Java
         AgentServer as a local process whenever a pod is needed
      2. mock model      (50828) - an OpenAI-compatible endpoint that answers
         "mock-reply: <last user message>"

    The Java AgentServer itself is not started here: the Runtime Manager starts
    it (on a free port, with its own data directory) when the first session is
    routed, and stops it when the session and the pod time out.

    After both components are up the script runs scripts/ee-local-check.py, which pushes one pod
    template to the Runtime Manager and plays the gateway's southbound calls end to end,
    including one aggregated and one streamed chat turn against the mock model.

    This environment does not include the enterprise gateway. Its user-plane
    authentication needs an identity center and the enterprise databases; the
    check script therefore talks to the Runtime Manager the way the gateway does.

    Logs: <this script directory>\.ee-logs\{runtime-manager,mock-model}.log
    Pod workspaces and logs: <this script directory>\.ee-logs\rm-home\
.PARAMETER ManagerPort
    Runtime Manager HTTP port. Default 8091.
.PARAMETER MockModelPort
    Port of the mock model. Default 50828.
.PARAMETER RuntimeRepo
    Directory of the agent-runtime repository. Default: <parent of this repository>\agent-runtime
.PARAMETER RuntimePython
    Python interpreter that has the agent-runtime packages installed. The Runtime
    Manager and the end-to-end check run with it.
    Default: <RuntimeRepo>\applications\agent_runtime\.venv\Scripts\python.exe
.PARAMETER GatewayRepo
    Directory of the agent-gateway repository (the directory that holds .venv).
    The mock model script lives there. Default: <parent of this repository>\agent-gateway
.PARAMETER JavaExe
    java executable used for the Java AgentServer. The Runtime Manager starts it in a
    restricted environment that does not inherit PATH, so the path is passed explicitly.
    Default: the java found on PATH, else %JAVA_HOME%\bin\java.exe.
.PARAMETER SessionTtlSeconds
    Seconds a session may stay idle before the Runtime Manager forgets it. Default 60.
.PARAMETER SkipCheck
    Do not run the end-to-end check after startup.
.PARAMETER Yes
    Do not ask before stopping a Runtime Manager that is already running.
.EXAMPLE
    .\start-ee-local.ps1
.EXAMPLE
    .\start-ee-local.ps1 -RuntimeRepo D:\src\agent-runtime -GatewayRepo D:\src\agent-gateway
#>
[CmdletBinding()]
param(
    [int]$ManagerPort = 8091,
    [int]$MockModelPort = 50828,
    [string]$RuntimeRepo,
    [string]$RuntimePython,
    [string]$GatewayRepo,
    [string]$JavaExe,
    [int]$SessionTtlSeconds = 60,
    [switch]$SkipCheck,
    [switch]$Yes
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # Invoke-WebRequest progress bar garbles the console output

$ScriptsDir   = $PSScriptRoot
$JavaRepo     = Split-Path -Parent $ScriptsDir
$RuntimeRepo  = if ($RuntimeRepo)  { $RuntimeRepo }  else { Join-Path (Split-Path -Parent $JavaRepo) 'agent-runtime' }
$GatewayRepo  = if ($GatewayRepo)  { $GatewayRepo }  else { Join-Path (Split-Path -Parent $JavaRepo) 'agent-gateway' }
$LogDir       = Join-Path $ScriptsDir '.ee-logs'
$RuntimePython = if ($RuntimePython) { $RuntimePython } else { Join-Path $RuntimeRepo 'applications\agent_runtime\.venv\Scripts\python.exe' }
$GatewayPython = Join-Path $GatewayRepo '.venv\Scripts\python.exe'
$ManagerHome  = Join-Path $LogDir 'rm-home'
$ManagerData  = Join-Path $ManagerHome 'agentserver_pods'
# The manager reads AGENT_RUNTIME_SQLITE_PATH (a file path; relative to its working directory,
# so it is given absolute here) and would otherwise write agent_runtime_local.db into the
# agent-runtime repository, because that repository is the working directory of the manager.
$ManagerDb    = Join-Path $ManagerHome 'agent_runtime_local.db'
$ManagerUrl   = "http://127.0.0.1:$ManagerPort"
$MockApiBase  = "http://127.0.0.1:$MockModelPort/v1"

function Fail([string]$Message) {
    Write-Host "[ee-local] ERROR: $Message" -ForegroundColor Red
    exit 1
}

function Get-ProjectVersion {
    $pom = Join-Path $JavaRepo 'pom.xml'
    $match = Select-String -Path $pom -Pattern '<revision>\s*([^<\s]+)\s*</revision>' | Select-Object -First 1
    if (-not $match) { Fail "could not read the revision property from $pom" }
    return $match.Matches[0].Groups[1].Value
}

$Version = Get-ProjectVersion
$JavaJar = Join-Path $JavaRepo "service\agent-service-server\target\agent-service-server-$Version.jar"
$Launcher = Join-Path $ScriptsDir 'ee-java-pod-launcher.py'
$Check    = Join-Path $ScriptsDir 'ee-local-check.py'
$MockScript = Join-Path $GatewayRepo 'st_test\e2e_run_mock_model.py'

Write-Host "[ee-local] enterprise-edition local environment with the Java AgentServer" -ForegroundColor Cyan
Write-Host "[ee-local] repository     : $JavaRepo"
Write-Host "[ee-local] agent-runtime  : $RuntimeRepo"
Write-Host "[ee-local] agent-gateway  : $GatewayRepo"
Write-Host "[ee-local] Runtime Manager: $ManagerUrl"
Write-Host "[ee-local] mock model     : $MockApiBase"
Write-Host "[ee-local] logs           : $LogDir"
Write-Host "[ee-local] python         : $RuntimePython"

# --- Preconditions -------------------------------------------------------------------
# The two sibling repositories are looked up in the parent directory of this repository by
# default. When they are kept elsewhere both paths have to be passed, so a missing repository
# directory is reported as that, not as a missing virtual environment inside it.
if (-not (Test-Path (Join-Path $RuntimeRepo 'applications\agent_runtime') -PathType Container)) {
    Fail "agent-runtime repository not found at $RuntimeRepo. Pass -RuntimeRepo <directory of the agent-runtime repository>"
}
if (-not (Test-Path (Join-Path $GatewayRepo 'st_test') -PathType Container)) {
    Fail "agent-gateway repository not found at $GatewayRepo. Pass -GatewayRepo <directory of the agent-gateway repository>"
}
# Each missing file gets the hint that fixes it; the two virtual environments are the ones
# the upstream repositories document (uv sync in agent-runtime, .venv in agent-gateway).
$requirements = @(
    @{ Path = $RuntimePython; Hint = "the agent-runtime virtual environment is missing. Run 'uv sync --extra local' in <agent-runtime>\applications\agent_runtime, or pass -RuntimePython <python.exe>" },
    @{ Path = $GatewayPython; Hint = "the agent-gateway virtual environment is missing (.venv under the repository), or -GatewayRepo does not point to that repository" },
    @{ Path = $MockScript;    Hint = "-GatewayRepo does not point to the agent-gateway repository (st_test\e2e_run_mock_model.py not found)" },
    @{ Path = $Launcher;      Hint = "this file belongs to the scripts directory and must not be removed" },
    @{ Path = $Check;         Hint = "this file belongs to the scripts directory and must not be removed" }
)
foreach ($r in $requirements) {
    if (-not (Test-Path $r.Path)) { Fail "missing: $($r.Path) -- $($r.Hint)" }
}
if (-not (Test-Path $JavaJar)) {
    Fail "missing: $JavaJar. Build it first: .\start-java-stack.ps1 -Rebuild [-Online], or run mvn -pl service/agent-service-server -am package -DskipTests"
}
if (-not $JavaExe) {
    $JavaCommand = Get-Command java -ErrorAction SilentlyContinue
    if ($JavaCommand) { $JavaExe = $JavaCommand.Source }
}
if (-not $JavaExe -and $env:JAVA_HOME) {
    $candidate = Join-Path $env:JAVA_HOME 'bin\java.exe'
    if (Test-Path $candidate) { $JavaExe = $candidate }
}
if (-not $JavaExe) { Fail 'java not found (JDK 17): pass -JavaExe <path to java.exe>, or put java on PATH / set JAVA_HOME' }
if (-not (Test-Path $JavaExe)) { Fail "java executable not found: $JavaExe" }
Write-Host "[ee-local] java           : $JavaExe"
Write-Host "[ee-local] jar            : $JavaJar"

$Busy = Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
    Where-Object { $_.LocalPort -in @($ManagerPort, $MockModelPort) }
if ($Busy) {
    $ownerPorts = ($Busy | ForEach-Object { "$($_.LocalPort) (PID $($_.OwningProcess))" }) -join ', '
    $isOurs = $true
    foreach ($b in $Busy) {
        $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$($b.OwningProcess)" -ErrorAction SilentlyContinue
        if (-not $proc -or $proc.CommandLine -notmatch 'agent_runtime\.cli|e2e_run_mock_model') { $isOurs = $false }
    }
    if (-not $isOurs) {
        Fail ("ports already in use by another program: {0}. Change -ManagerPort / -MockModelPort." -f $ownerPorts)
    }
    if (-not $Yes) {
        $answer = Read-Host "a Runtime Manager or mock model is already running ($ownerPorts). Restart it? (y/N)"
        if ($answer -notmatch '^(y|yes)$') { Write-Host '[ee-local] cancelled.'; exit 0 }
    }
    Write-Host "[ee-local] stopping the previous Runtime Manager and mock model..." -ForegroundColor Yellow
    & (Join-Path $ScriptsDir 'stop-ee-local.ps1') -ManagerPort $ManagerPort -MockModelPort $MockModelPort -Yes | Out-Null
}

if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir | Out-Null }
if (-not (Test-Path $ManagerData)) { New-Item -ItemType Directory -Path $ManagerData | Out-Null }

# --- Process helpers ------------------------------------------------------------------
# The component runs in a console window of its own and writes its own UTF-8 log through
# cmd redirection. The header is written here first, so a process that dies at once still
# leaves a log that says what was started.
function Start-Component {
    param([string]$Name, [string]$Title, [string]$Directory, [string]$Command, [string]$Notes = '')
    $log = Join-Path $LogDir "$Name.log"
    if (Test-Path $log) { Remove-Item $log -Force }
    # .NET write: Windows PowerShell 5.1 adds a byte order mark with Out-File.
    $header = "[ee-local] $(Get-Date -Format s) starting in $Directory`r`n[ee-local] $Command`r`n"
    if ($Notes) { $header += "[ee-local] environment: $Notes`r`n" }
    [System.IO.File]::WriteAllText($log, $header, (New-Object System.Text.UTF8Encoding($false)))
    $shell = (Get-Process -Id $PID).Path
    # The command is wrapped in single quotes for cmd.exe, so a path with a single quote in it
    # cannot be passed; such paths are refused here with a clear message instead of failing later.
    foreach ($part in @($Directory, $log, $Command)) {
        if ($part.Contains("'")) { Fail "a path contains a single quote, which this script cannot pass on: $part" }
    }
    $inner = "`$Host.UI.RawUI.WindowTitle = '$Title'; " +
             "Set-Location -LiteralPath '$Directory'; " +
             "Write-Host 'log: $log' -ForegroundColor DarkGray; " +
             "cmd.exe /c '$Command >> `"$log`" 2>&1'; " +
             "Write-Host '[process exited]' -ForegroundColor Yellow"
    # The window inherits the environment of this process, which is how the manager receives its
    # settings (set by the caller right before this call). Paths with spaces survive this way;
    # 'set NAME=value&&' inside cmd.exe would cut them at the first ampersand.
    Start-Process -FilePath $shell -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-NoExit', '-Command', $inner) | Out-Null
    Write-Host "[ee-local] started $Title  (log: $log)"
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

# --- 1. Runtime Manager ---------------------------------------------------------------
Write-Host "[ee-local] starting Runtime Manager..." -ForegroundColor Cyan
# REDIS_LUA=off: fakeredis needs a Lua runtime that the application-control policy of some
# machines blocks; the manager then runs its state transitions on WATCH/MULTI/EXEC instead.
# The settings travel in the environment of the window (see Start-Component). SQLITE_PATH is a
# file path; the manager would otherwise write its database into its working directory, which
# is the agent-runtime repository.
$ManagerSettings = [ordered]@{
    AGENT_RUNTIME_MODE = 'local'
    AGENT_RUNTIME_DEPLOY_MODE = 'subprocess'
    AGENT_RUNTIME_REDIS_LUA = 'off'
    AGENT_RUNTIME_SUBPROCESS_LAUNCHER_SCRIPT = $Launcher
    AGENT_RUNTIME_SUBPROCESS_DATA_ROOT = $ManagerData
    AGENT_RUNTIME_SQLITE_PATH = $ManagerDb
}
foreach ($key in $ManagerSettings.Keys) { Set-Item "Env:$key" $ManagerSettings[$key] }
$ManagerCommand = "`"$RuntimePython`" -m agent_runtime.cli --mode local --host 127.0.0.1 --port $ManagerPort"
$settingsText = ($ManagerSettings.Keys | ForEach-Object { "$_=$($ManagerSettings[$_])" }) -join '; '
Start-Component -Name 'runtime-manager' -Title 'Enterprise local - Runtime Manager' -Directory $RuntimeRepo -Command $ManagerCommand -Notes $settingsText
# The mock model must not inherit the manager settings, and neither must this script itself.
foreach ($key in $ManagerSettings.Keys) { Remove-Item "Env:$key" -ErrorAction SilentlyContinue }
Wait-Tcp -Name 'Runtime Manager' -Port $ManagerPort | Out-Null
Wait-Http -Name 'Runtime Manager' -Url "$ManagerUrl/healthz" -Pattern '"ok"\s*:\s*true' | Out-Null
Write-Host "[ee-local] Runtime Manager healthy on $ManagerPort" -ForegroundColor Green

# --- 2. mock model --------------------------------------------------------------------
Write-Host "[ee-local] starting mock model..." -ForegroundColor Cyan
$MockCommand = ".venv\Scripts\python.exe st_test\e2e_run_mock_model.py $MockModelPort"
Start-Component -Name 'mock-model' -Title 'Enterprise local - mock model' -Directory $GatewayRepo -Command $MockCommand
Wait-Tcp -Name 'mock model' -Port $MockModelPort | Out-Null
Write-Host "[ee-local] mock model listening on $MockModelPort" -ForegroundColor Green

# --- 3. end-to-end check ----------------------------------------------------------------
$CheckExit = 0
if ($SkipCheck) {
    Write-Host "[ee-local] skipping the end-to-end check (-SkipCheck)" -ForegroundColor Yellow
}
else {
    Write-Host "[ee-local] pod template and end-to-end check (about two minutes: it waits for the pod to be reclaimed)..." -ForegroundColor Cyan
    # The template env is the only channel to the pod: the manager starts the launcher in a
    # whitelisted environment that does not inherit this process, so --java-exe travels in
    # config_sync and becomes EE_JAVA_EXE in the pod environment.
    & $RuntimePython $Check --manager $ManagerUrl --mock $MockApiBase --java-exe $JavaExe --ttl $SessionTtlSeconds
    $CheckExit = $LASTEXITCODE
}

# ------------------------------------------------------------------ done
Write-Host ""
if ($SkipCheck) {
    Write-Host "[ee-local] the enterprise environment is up (the end-to-end check was skipped)." -ForegroundColor Cyan
}
elseif ($CheckExit -eq 0) {
    Write-Host "[ee-local] the enterprise environment is up and the end-to-end check passed." -ForegroundColor Cyan
}
else {
    Write-Host "[ee-local] the components are up, but the end-to-end check FAILED (exit $CheckExit). See the lines above." -ForegroundColor Yellow
}
Write-Host "[ee-local]   Runtime Manager : $ManagerUrl   (diagnostics: $ManagerUrl/visualization/scopes)"
Write-Host "[ee-local]   mock model      : $MockApiBase"
Write-Host "[ee-local]   Java jar        : $JavaJar  (started by the Runtime Manager on demand)"
Write-Host "[ee-local]   logs            : $LogDir"
Write-Host "[ee-local]   pod workspaces  : $ManagerData"
Write-Host "[ee-local]   stop            : .\stop-ee-local.ps1"
if ($CheckExit -ne 0) { exit 1 }
