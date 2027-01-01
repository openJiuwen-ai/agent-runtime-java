#Requires -Version 5.1
<#
.SYNOPSIS
    Stop the JiuwenSwarm stack started by start-java-stack.ps1.
.DESCRIPTION
    Finds the processes that own the listening sockets of the stack ports and
    stops only those. It never kills by image name, so unrelated java.exe or
    python.exe processes are left alone. Pass the same ports that were passed to
    start-java-stack.ps1.
.PARAMETER JavaPort
    Java AgentServer port. Default 8766.
.PARAMETER GatewayPort
    Gateway WebChannel port. Default 19000 (its second listener, +1, is stopped too).
.PARAMETER FrontendPort
    Frontend port. Default 5173.
.PARAMETER MemoryPort
    Personal agent-memory port. Default 8137.
.PARAMETER Yes
    Do not ask for confirmation.
.EXAMPLE
    .\stop-java-stack.ps1
#>
[CmdletBinding()]
param(
    [int]$JavaPort = 8766,
    [int]$GatewayPort = 19000,
    [int]$FrontendPort = 5173,
    [int]$MemoryPort = 8137,
    [switch]$Yes
)

$ErrorActionPreference = 'Stop'

$Ports = @(
    @{ Name = 'frontend';         Port = $FrontendPort },
    @{ Name = 'gateway';          Port = $GatewayPort },
    @{ Name = 'gateway (aux)';    Port = ($GatewayPort + 1) },
    @{ Name = 'Java AgentServer'; Port = $JavaPort },
    @{ Name = 'agent-memory';     Port = $MemoryPort }
)

$Owners = @()
foreach ($p in $Ports) {
    $conns = Get-NetTCPConnection -LocalPort $p.Port -State Listen -ErrorAction SilentlyContinue
    foreach ($c in $conns) {
        $proc = Get-Process -Id $c.OwningProcess -ErrorAction SilentlyContinue
        if ($proc) {
            $Owners += [pscustomobject]@{ Component = $p.Name; Port = $p.Port; PID = $proc.Id; Process = $proc.ProcessName }
        }
    }
}
$Owners = $Owners | Sort-Object PID -Unique
if (-not $Owners) {
    Write-Host "[stack] nothing is listening on the stack ports; nothing to stop." -ForegroundColor Yellow
    exit 0
}

Write-Host "[stack] stack processes:" -ForegroundColor Cyan
$Owners | Format-Table Component, Port, PID, Process -AutoSize | Out-String | Write-Host

if (-not $Yes) {
    $answer = Read-Host "Stop these processes? (y/N)"
    if ($answer -notmatch '^(y|yes)$') { Write-Host "[stack] cancelled."; exit 0 }
}

foreach ($o in $Owners) {
    if ($o.PID -eq $PID) { continue }
    try {
        Stop-Process -Id $o.PID -Force -ErrorAction Stop
        Write-Host "[stack] stopped $($o.Component) (PID $($o.PID))"
    }
    catch {
        Write-Host "[stack] could not stop $($o.Component) (PID $($o.PID)): $($_.Exception.Message)" -ForegroundColor Red
    }
}

# Wait for the ports to be released so the next start does not trip over them.
$deadline = (Get-Date).AddSeconds(15)
do {
    $left = $Ports | Where-Object { Get-NetTCPConnection -LocalPort $_.Port -State Listen -ErrorAction SilentlyContinue }
    if (-not $left) { break }
    Start-Sleep -Milliseconds 500
} while ((Get-Date) -lt $deadline)

if ($left) {
    Write-Host "[stack] WARN: still listening: $(($left | ForEach-Object { $_.Port }) -join ', ')" -ForegroundColor Yellow
    exit 1
}
Write-Host "[stack] all stack ports are free." -ForegroundColor Green
