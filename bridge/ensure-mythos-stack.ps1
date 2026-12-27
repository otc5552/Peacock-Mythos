$ErrorActionPreference = 'SilentlyContinue'
$ProgressPreference = 'SilentlyContinue'
$log = 'C:\Users\smartech\PeacockBridge\ensure-stack.log'
function Log($m){ "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m" | Add-Content $log -Encoding UTF8 }

# Single instance: boot SYSTEM task, logon task, per-minute triggers
# and the watchdog all run this; without a lock two runs both saw
# port 8080 free and started two peacock_bridge.py processes.
$script:ensureMutex = New-Object System.Threading.Mutex($false, 'Global\PeacockEnsureStackMutex')
try { $got = $script:ensureMutex.WaitOne(0) } catch [System.Threading.AbandonedMutexException] { $got = $true }
if (-not $got) { exit 0 }
try {

# 1) Peacock Runtime: Gemma 4 12B via direct llama-server on 127.0.0.1:8888
$llama = Get-Process llama-server -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $llama) {
  $ownSession = (Get-Process -Id $PID).SessionId
  if ($ownSession -eq 0) {
    Log 'no llama-server; session 0, deferring runtime start to logon tasks'
  } else {
    Start-ScheduledTask -TaskName 'PeacockRuntime' -ErrorAction SilentlyContinue
    Log 'started PeacockRuntime task (direct llama-server :8888)'
  }
}

# 2) Peacock Bridge on 8080. Port check only: full Win32_Process
#    enumeration every minute burned a CPU core in WMI (2026-12-26).
$bridgeUp = Get-NetTCPConnection -LocalPort 8080 -State Listen -ErrorAction SilentlyContinue
if (-not $bridgeUp -and (Get-Process -Id $PID).SessionId -eq 0) {
  # Bridge must run as the user, not SYSTEM: the Google OAuth token is
  # DPAPI-encrypted for SmarTech and SYSTEM cannot decrypt it, which
  # silently broke Gmail/Drive/Calendar (setup_required).  Defer to
  # the logon/per-minute user tasks, same as llama-server above.
  Log 'bridge down; session 0, deferring bridge start to logon tasks'
} elseif (-not $bridgeUp) {
  Start-ScheduledTask -TaskName 'PeacockBridge' -ErrorAction SilentlyContinue
  Start-Sleep -Seconds 3
  $bridgeUp = Get-NetTCPConnection -LocalPort 8080 -State Listen -ErrorAction SilentlyContinue
  if (-not $bridgeUp) {
    $py = Get-ChildItem 'C:\Users\smartech\AppData\Roaming\uv\python\cpython-3.11*-windows-x86_64-none\pythonw.exe' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($py) {
      Start-Process -FilePath $py.FullName -ArgumentList '"C:\Users\smartech\PeacockBridge\peacock_bridge.py"' `
        -WorkingDirectory 'C:\Users\smartech\PeacockBridge' -WindowStyle Hidden
      Log 'started bridge directly'
    }
  } else { Log 'started bridge via scheduled task' }
}

# 2b) CPU priority: llama-server high; emulators/docker below normal.
foreach ($p in Get-Process llama-server -ErrorAction SilentlyContinue) {
  if ($p.PriorityClass -ne 'High') { try { $p.PriorityClass = 'High' } catch {} }
}
foreach ($n in 'qemu-system-x86_64','com.docker.sailor','com.docker.backend') {
  foreach ($p in Get-Process $n -ErrorAction SilentlyContinue) {
    if ($p.PriorityClass -ne 'BelowNormal') { try { $p.PriorityClass = 'BelowNormal' } catch {} }
  }
}

# 3) Services
foreach ($s in 'sshd','Tailscale') {
  $svc = Get-Service $s -ErrorAction SilentlyContinue
  if ($svc -and $svc.Status -ne 'Running') { Start-Service $s -ErrorAction SilentlyContinue; Log "started service $s" }
}

} finally {
  try { $script:ensureMutex.ReleaseMutex() } catch {}
}
exit 0
