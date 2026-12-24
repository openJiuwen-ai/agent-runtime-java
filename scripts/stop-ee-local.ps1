#Requires -Version 5.1
<#
.SYNOPSIS
    Stop the enterprise-edition local environment started by start-ee-local.ps1.
.DESCRIPTION
    Stops the environment in the order that leaves nothing behind, and ends nothing
    before the confirmation:

      1. lists the processes that own the Runtime Manager and mock model ports, and the
         leftover pod processes and console windows, and asks for confirmation (``-Yes``
         skips the question);
      2. asks the Runtime Manager to remove every Java pod it started (``cleanup``), so
         the Java AgentServer processes end the way the manager ends them;
      3. stops the processes that own the two ports (it never kills by image name);
      4. stops any launcher or Java process that is still alive, and closes the console
         windows that start-ee-local.ps1 opened.

    The confirmation covers step 4 as well: when the Runtime Manager is already gone but
    its pods are not, the pods are listed and asked about too, because the sessions that
    run on them are gone with the pod. When nothing of the environment is running, the
    script says so and exits without asking.

    Pass the same ports that were passed to start-ee-local.ps1.
.PARAMETER ManagerPort
    Runtime Manager HTTP port. Default 8091.
.PARAMETER MockModelPort
    Port of the mock model. Default 50828.
.PARAMETER Yes
    Do not ask for confirmation.
.EXAMPLE
    .\stop-ee-local.ps1
.EXAMPLE
    .\stop-ee-local.ps1 -Yes
#>
[CmdletBinding()]
param(
    [int]$ManagerPort = 8091,
    [int]$MockModelPort = 50828,
    [switch]$Yes
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$ScriptsDir = $PSScriptRoot
$LogDir     = Join-Path $ScriptsDir '.ee-logs'
$ManagerUrl = "http://127.0.0.1:$ManagerPort"
$LauncherName = 'ee-java-pod-launcher.py'
$WindowTitle = 'Enterprise local - '

function Get-PortOwner([int]$Port) {
    $conns = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    foreach ($c in ($conns | Sort-Object OwningProcess -Unique)) {
        $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$($c.OwningProcess)" -ErrorAction SilentlyContinue
        if ($proc) { return $proc }
    }
    return $null
}

function Test-IsEnvironmentProcess($Proc) {
    if (-not $Proc -or -not $Proc.CommandLine) { return $false }
    return ($Proc.CommandLine -match 'agent_runtime\.cli|e2e_run_mock_model|ee-java-pod-launcher\.py')
}

function Test-IsPodLauncher($Proc) {
    if (-not $Proc -or $Proc.Name -ne 'python.exe' -or -not $Proc.CommandLine) { return $false }
    return ($Proc.CommandLine -match [regex]::Escape($LauncherName)) -and
           ($Proc.CommandLine -match [regex]::Escape($ScriptsDir))
}

function Get-PodLeftovers {
    <#
    .SYNOPSIS
        Lists the pod processes and the console windows of this environment that are still alive.
    .DESCRIPTION
        The pods listen on random ports, so they cannot be found by port. The manager starts the
        launcher as ``python <launcher> --port N``, so a launcher is ours when it is a python process
        whose command line names the launcher of this script directory; the Java server is the child
        of that launcher (its own command line only names the jar and the port). The console hosts
        and shells that started the two components also mention the launcher on their command line,
        which is why the image name is part of the test.

        The two components run in console windows that stay open after their process has ended
        (the personal stack behaves the same way, so that a crashed process leaves its message on
        screen). Those windows are ours when their title is the one start-ee-local.ps1 sets.
    #>
    $all = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object { $_.ProcessId -ne $PID })
    $launchers = @($all | Where-Object { Test-IsPodLauncher $_ })
    $launcherIds = @($launchers | ForEach-Object { $_.ProcessId })
    # A virtual environment on Windows runs the launcher as a pair of python processes, and both
    # name the launcher on their command line; such a process is a launcher and the child of one
    # at the same time, so the list is reduced to distinct processes.
    $children = @($all | Where-Object { $launcherIds -contains $_.ParentProcessId -and $launcherIds -notcontains $_.ProcessId })
    $windows = @($all | Where-Object {
        $_.Name -eq 'powershell.exe' -and $_.CommandLine -and $_.CommandLine -match [regex]::Escape($WindowTitle)
    })
    return @($launchers) + @($children) + @($windows)
}

# --- 1. what is running, and the confirmation -----------------------------------------
$manager = Get-PortOwner -Port $ManagerPort
$managerIsOurs = $manager -and (Test-IsEnvironmentProcess $manager)

$Ports = @(
    @{ Name = 'Runtime Manager'; Port = $ManagerPort },
    @{ Name = 'mock model';      Port = $MockModelPort }
)
$Owners = @()
foreach ($p in $Ports) {
    $proc = Get-PortOwner -Port $p.Port
    if ($proc) {
        $Owners += [pscustomobject]@{ Component = $p.Name; Port = $p.Port; PID = $proc.ProcessId }
    }
}
$Owners = $Owners | Sort-Object PID -Unique

# The pod processes, found before the confirmation so that they are asked about as well.
$leftovers = @(Get-PodLeftovers)

# Nothing is ended before the answer: removing the pods is not reversible (the sessions that
# run on them are gone with the pod), so it must not happen when the user declines. The pods
# are listed even when no port is owned any more, because they outlive a Runtime Manager that
# was closed on its own.
if ($Owners) {
    Write-Host "[ee-local] environment processes:" -ForegroundColor Cyan
    $Owners | Format-Table Component, Port, PID -AutoSize | Out-String | Write-Host
}
else {
    Write-Host "[ee-local] nothing is listening on the environment ports." -ForegroundColor Yellow
}
if ($leftovers) {
    Write-Host "[ee-local] Java pod processes and console windows still running ($($leftovers.Count)):" -ForegroundColor Cyan
    $leftovers | Sort-Object Name, ProcessId | Format-Table Name, ProcessId, ParentProcessId -AutoSize | Out-String | Write-Host
}

if (-not $Owners -and -not $leftovers) {
    Write-Host "[ee-local] nothing of the enterprise environment is running. Nothing was stopped." -ForegroundColor Yellow
    exit 0
}
if (-not $Yes) {
    $answer = Read-Host "Stop these processes and remove their Java pods? (y/N)"
    if ($answer -notmatch '^(y|yes)$') {
        Write-Host "[ee-local] cancelled. Nothing was stopped." -ForegroundColor Yellow
        exit 0
    }
}

# --- 2. pods, through the manager -----------------------------------------------------
if ($managerIsOurs) {
    Write-Host "[ee-local] asking the Runtime Manager to remove its Java pods..." -ForegroundColor Cyan
    try {
        $body = '{"type":"cleanup","metadata":{"request_id":"ee-local-cleanup-1"},"rawdata":{"namespace":"default"}}'
        $reply = Invoke-RestMethod -Uri "$ManagerUrl/api/session/cleanup" -Method Post -ContentType 'application/json' `
            -Body $body -TimeoutSec 120
        $cleaned = if ($reply.rawdata) { $reply.rawdata.cleaned } else { $null }
        Write-Host "[ee-local] cleanup removed $cleaned pod(s)."
        # The manager ends a pod with taskkill and returns at once; the launcher and its Java
        # process take a moment to go. Give them that moment, so that step 4 only acts on what
        # the manager really left behind.
        if ($cleaned -gt 0) {
            $deadline = (Get-Date).AddSeconds(10)
            do {
                Start-Sleep -Milliseconds 300
                $alive = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object { Test-IsPodLauncher $_ }
            } while ($alive -and (Get-Date) -lt $deadline)
            if ($alive) { Write-Host "[ee-local] pod processes are still alive after cleanup; they are stopped below." -ForegroundColor Yellow }
        }
    }
    catch {
        Write-Host "[ee-local] WARN: the Runtime Manager did not answer the cleanup request: $($_.Exception.Message)" -ForegroundColor Yellow
        Write-Host "[ee-local]       the leftover processes are stopped below instead." -ForegroundColor Yellow
    }
}

# --- 3. the two components ------------------------------------------------------------
if ($Owners) {
    foreach ($o in $Owners) {
        if ($o.PID -eq $PID) { continue }
        try {
            Stop-Process -Id $o.PID -Force -ErrorAction Stop
            Write-Host "[ee-local] stopped $($o.Component) (PID $($o.PID))"
        }
        catch {
            Write-Host "[ee-local] could not stop $($o.Component) (PID $($o.PID)): $($_.Exception.Message)" -ForegroundColor Red
        }
    }
}

# --- 4. leftover launchers and Java servers -------------------------------------------
# Listed again: the confirmation was given for the state at that time, and steps 2 and 3 took
# a while, during which the manager may have ended a pod or started a new one.
$leftovers = @(Get-PodLeftovers)
if ($leftovers) {
    Write-Host "[ee-local] stopping leftover pod processes and console windows ($($leftovers.Count))..." -ForegroundColor Cyan
    # Children first: a launcher that loses its child may exit on its own and hide it from this list.
    foreach ($proc in ($leftovers | Sort-Object { if (Test-IsPodLauncher $_) { 1 } else { 0 } })) {
        # A process may have gone with its parent between the listing and this call; that is the
        # intended result (a venv launcher on Windows is a pair of python processes), not an error.
        if (-not (Get-Process -Id $proc.ProcessId -ErrorAction SilentlyContinue)) { continue }
        try {
            Stop-Process -Id $proc.ProcessId -Force -ErrorAction Stop -Confirm:$false
            Write-Host "[ee-local] stopped leftover $($proc.Name) (PID $($proc.ProcessId))"
        }
        catch {
            Write-Host "[ee-local] could not stop leftover $($proc.Name) (PID $($proc.ProcessId)): $($_.Exception.Message)" -ForegroundColor Red
        }
    }
}

# --- wait for the ports ---------------------------------------------------------------
$deadline = (Get-Date).AddSeconds(15)
do {
    $left = $Ports | Where-Object { Get-NetTCPConnection -LocalPort $_.Port -State Listen -ErrorAction SilentlyContinue }
    if (-not $left) { break }
    Start-Sleep -Milliseconds 500
} while ((Get-Date) -lt $deadline)

if ($left) {
    Write-Host "[ee-local] WARN: still listening: $(($left | ForEach-Object { $_.Port }) -join ', ')" -ForegroundColor Yellow
    exit 1
}
Write-Host "[ee-local] the enterprise environment is stopped." -ForegroundColor Green