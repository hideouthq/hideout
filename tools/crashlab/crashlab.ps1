param([Parameter(Position = 0)][string]$Command, [Parameter(ValueFromRemainingArguments = $true)][string[]]$Rest)
$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
$steamRoot = (Get-ItemProperty HKCU:\Software\Valve\Steam).SteamPath -replace '/', '\'
$game = "$steamRoot\steamapps\common\Deadlock"
$citadel = "$game\game\citadel"
$keep = "C:\crashlab"
$roots = @(
  @{ path = $game; depth = 99 }, @{ path = "$steamRoot\dumps"; depth = 9 }, @{ path = "$steamRoot\logs"; depth = 2 },
  @{ path = "$env:LOCALAPPDATA\CrashDumps"; depth = 3 }, @{ path = $env:TEMP; depth = 2 },
  @{ path = "$env:LOCALAPPDATA\Microsoft\Windows\WER"; depth = 5 }, @{ path = "C:\ProgramData\Microsoft\Windows\WER"; depth = 5 },
  @{ path = "$env:LOCALAPPDATA\Temp"; depth = 1 }, @{ path = "$env:USERPROFILE\Documents"; depth = 3 })
$watch = @("$game\game\bin\win64\*.mdmp", "$game\game\bin\win64\*.dmp", "$citadel\*.mdmp", "$game\*.mdmp", "$steamRoot\dumps\*",
  "$env:LOCALAPPDATA\CrashDumps\*", "$env:LOCALAPPDATA\Microsoft\Windows\WER\ReportQueue\*", "$env:LOCALAPPDATA\Microsoft\Windows\WER\ReportArchive\*",
  "C:\ProgramData\Microsoft\Windows\WER\ReportQueue\*", "C:\ProgramData\Microsoft\Windows\WER\ReportArchive\*", "C:\ProgramData\Microsoft\Windows\WER\Temp\*",
  "$steamRoot\logs\gameprocess_log.txt", "$citadel\console.log")

function Walk($root, $depth) {
  if (-not (Test-Path -LiteralPath $root)) { return }
  Get-ChildItem -LiteralPath $root -Recurse -Depth $depth -File -Force -ErrorAction SilentlyContinue |
    % { "$($_.Length)`t$($_.LastWriteTimeUtc.Ticks)`t$($_.FullName)" }
}

function Now { [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() / 1000.0 }

switch ($Command) {
  "info" {
    "steam=$steamRoot"; "game=$game"; "temp=$env:TEMP"
    "gameinfo=$((Get-FileHash -LiteralPath "$citadel\gameinfo.gi" -Algorithm SHA256).Hash.ToLower())"
    "addons=$(if (Test-Path "$citadel\addons") { (@(Get-ChildItem "$citadel\addons" -Force | % { "$($_.Name):$($_.Length)" }) -join ',') } else { 'absent' })"
    "deadlock=$((@(Get-Process deadlock -ErrorAction SilentlyContinue) | % Id) -join ',')"
    "wer_consent=$((Get-ItemProperty 'HKCU:\Software\Microsoft\Windows\Windows Error Reporting' -ErrorAction SilentlyContinue | Out-String).Trim() -replace "`r?`n", '; ')"
    "localdumps=$((Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows\Windows Error Reporting\LocalDumps' -ErrorAction SilentlyContinue | Out-String).Trim() -replace "`r?`n", '; ')"
  }
  "snapshot" {
    $out = $Rest[0]
    $lines = foreach ($r in $roots) { Walk $r.path $r.depth }
    [IO.File]::WriteAllLines($out, [string[]]$lines)
    "files=$($lines.Count)"
  }
  "sample" {
    # Until the stop file exists: deadlock.exe and every process new since the start, the watched paths, and the exit code
    # of each deadlock.exe read from a handle held while it ran.
    $out, $stop = $Rest[0], $Rest[1]
    $w = [IO.StreamWriter]::new($out, $false)
    $w.AutoFlush = $true
    $base = @{}; Get-Process | % { $base[$_.Id] = $_.ProcessName }
    $seenProcs = @{}; $seenFiles = @{}; $held = @{}; $responding = @{}
    $cl = "$citadel\console.log"
    while (-not (Test-Path -LiteralPath $stop)) {
      $t = Now
      foreach ($p in Get-Process) {
        if ($base.ContainsKey($p.Id) -or $seenProcs.ContainsKey($p.Id)) { continue }
        $seenProcs[$p.Id] = $p.ProcessName
        $cmd = (Get-CimInstance Win32_Process -Filter "ProcessId=$($p.Id)" -ErrorAction SilentlyContinue).CommandLine
        $w.WriteLine((@{ t = $t; kind = "proc-start"; pid = $p.Id; comm = $p.ProcessName; cmd = "$cmd" } | ConvertTo-Json -Compress))
        if ($p.ProcessName -eq "deadlock") { $null = $p.Handle; $held[$p.Id] = $p }
      }
      foreach ($id in @($seenProcs.Keys)) {
        if ($seenProcs[$id] -and -not (Get-Process -Id $id -ErrorAction SilentlyContinue)) {
          $code = $null
          if ($held.ContainsKey($id)) { $held[$id].WaitForExit(); $code = $held[$id].ExitCode }
          $w.WriteLine((@{ t = $t; kind = "proc-end"; pid = $id; comm = $seenProcs[$id]; exit_code = $code; exit_hex = $(if ($null -ne $code) { '0x{0:X8}' -f $code } else { $null }) } | ConvertTo-Json -Compress))
          $seenProcs[$id] = $null
        }
      }
      foreach ($id in @($held.Keys)) {
        $p = $held[$id]; $p.Refresh()
        if (-not $p.HasExited) {
          $r = $p.Responding
          if ($responding[$id] -ne $r) { $responding[$id] = $r; $w.WriteLine((@{ t = $t; kind = "responding"; pid = $id; value = $r; title = $p.MainWindowTitle } | ConvertTo-Json -Compress)) }
        }
      }
      foreach ($pattern in $watch) {
        foreach ($f in @(Get-ChildItem -Path $pattern -Force -ErrorAction SilentlyContinue)) {
          $key = $f.FullName; $stamp = $f.LastWriteTimeUtc.Ticks
          if (-not $seenFiles.ContainsKey($key)) { $w.WriteLine((@{ t = $t; kind = "file-seen"; path = $key; size = $f.Length } | ConvertTo-Json -Compress)) }
          elseif ($seenFiles[$key] -ne $stamp -and $key -ne $cl) { $w.WriteLine((@{ t = $t; kind = "file-changed"; path = $key; size = $f.Length } | ConvertTo-Json -Compress)) }
          $seenFiles[$key] = $stamp
        }
      }
      Start-Sleep -Milliseconds 250
    }
    $w.Close()
  }
  "plant" {
    # Every pak*.vpk in the given folder goes into addons; the names are kept so restore removes exactly them.
    $from = $Rest[0]
    New-Item -ItemType Directory $keep -Force | Out-Null
    if (Test-Path "$keep\gameinfo.gi") { throw "an earlier plant was not restored: $keep\gameinfo.gi exists" }
    $files = @(Get-ChildItem -LiteralPath $from -Filter "pak*.vpk")
    foreach ($f in $files) { if (Test-Path "$citadel\addons\$($f.Name)") { throw "addons\$($f.Name) already exists" } }
    $text = [IO.File]::ReadAllText("$citadel\gameinfo.gi")
    $line = "`t`t`tGame`t`t`t`tcitadel`r`n"
    if (-not $text.Contains("citadel/addons") -and -not $text.Contains($line)) { throw "gameinfo.gi has no 'Game citadel' line" }
    Copy-Item -LiteralPath "$citadel\gameinfo.gi" "$keep\gameinfo.gi"
    @("addons_existed=$(Test-Path "$citadel\addons")") + @($files | % { "file=$($_.Name)" }) | Set-Content "$keep\state.txt"
    New-Item -ItemType Directory "$citadel\addons" -Force | Out-Null
    foreach ($f in $files) { Copy-Item -LiteralPath $f.FullName "$citadel\addons\$($f.Name)" }
    if (-not $text.Contains("citadel/addons")) {
      $i = $text.IndexOf($line)
      $block = "`t`t`t// Hideout start`r`n`t`t`tGame`t`t`t`tcitadel/addons`r`n`t`t`tMod`t`t`t`tcitadel`r`n`t`t`tWrite`t`t`t`tcitadel`r`n`t`t`t// Hideout end`r`n"
      $text = $text.Substring(0, $i) + $block + $text.Substring($i)
      [IO.File]::WriteAllText("$citadel\gameinfo.gi", $text)
    }
    "planted"
  }
  "restore" {
    if (Test-Path "$keep\state.txt") {
      $st = Get-Content "$keep\state.txt"
      foreach ($line in $st) { if ($line -like "file=*") { Remove-Item -LiteralPath "$citadel\addons\$($line.Substring(5))" -Force -ErrorAction SilentlyContinue } }
      if ($st -contains "addons_existed=False" -and -not (Get-ChildItem "$citadel\addons" -Force)) { Remove-Item "$citadel\addons" }
      Remove-Item "$keep\state.txt"
    }
    if (Test-Path "$keep\gameinfo.gi") { Copy-Item "$keep\gameinfo.gi" "$citadel\gameinfo.gi" -Force; Remove-Item "$keep\gameinfo.gi" }
    "restored gameinfo=$((Get-FileHash -LiteralPath "$citadel\gameinfo.gi" -Algorithm SHA256).Hash.ToLower())"
  }
  "events" {
    # Application and System events since the given UTC unix time, as XML, plus one summary line each.
    $since = [DateTimeOffset]::FromUnixTimeMilliseconds([long]([double]$Rest[0] * 1000)).LocalDateTime
    $out = $Rest[1]
    $events = @(Get-WinEvent -FilterHashtable @{ LogName = 'Application', 'System'; StartTime = $since } -ErrorAction SilentlyContinue)
    $xml = "<Events>`r`n" + (($events | % { $_.ToXml() }) -join "`r`n") + "`r`n</Events>"
    [IO.File]::WriteAllText($out, $xml)
    foreach ($e in $events) { "$($e.TimeCreated.ToUniversalTime().ToString('o'))`t$($e.LogName)`t$($e.ProviderName)`t$($e.Id)`t$(($e.Message -split "`r?`n")[0..3] -join ' | ')" }
  }
  "copy" {
    $src, $dst = $Rest[0], $Rest[1]
    Copy-Item -LiteralPath $src $dst -Force
  }
  "suspend" {
    Add-Type -Namespace CL -Name N -MemberDefinition '[DllImport("ntdll.dll")] public static extern int NtSuspendProcess(IntPtr h);'
    $p = Get-Process deadlock
    "suspend=$([CL.N]::NtSuspendProcess($p.Handle)) pid=$($p.Id)"
  }
  "kill" {
    $p = Get-Process deadlock
    $p.Kill()
    "killed pid=$($p.Id)"
  }
  "windows" {
    # deadlock.exe's visible top-level windows, seen from the desktop session: hwnd, class, title, and whether Windows calls it hung.
    New-Item -ItemType Directory $keep -Force | Out-Null
    $out = "$keep\windows-$([guid]::NewGuid().ToString('N').Substring(0, 8)).txt"
    @(
      'param([string]$Out)',
      'Add-Type -Namespace CL -Name W -MemberDefinition @"',
      'public delegate bool EnumProc(IntPtr h, IntPtr l);',
      '[DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc f, IntPtr l);',
      '[DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);',
      '[DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);',
      '[DllImport("user32.dll")] public static extern bool IsHungAppWindow(IntPtr h);',
      'public struct RECT { public int L, T, R, B; }',
      '[DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);',
      '[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetWindowText(IntPtr h, System.Text.StringBuilder s, int n);',
      '[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetClassName(IntPtr h, System.Text.StringBuilder s, int n);',
      '"@',
      '$pids = @(Get-Process deadlock -ErrorAction SilentlyContinue | % Id)',
      '$lines = New-Object System.Collections.Generic.List[string]',
      '[CL.W]::EnumWindows({ param($h, $l) $p = 0; [void][CL.W]::GetWindowThreadProcessId($h, [ref]$p); if ($pids -contains $p -and [CL.W]::IsWindowVisible($h)) { $t = New-Object Text.StringBuilder 512; $c = New-Object Text.StringBuilder 256; [void][CL.W]::GetWindowText($h, $t, 512); [void][CL.W]::GetClassName($h, $c, 256); $r = New-Object CL.W+RECT; [void][CL.W]::GetWindowRect($h, [ref]$r); $lines.Add("$h|$c|$t|hung=$([CL.W]::IsHungAppWindow($h))|$($r.R),$($r.B)") }; $true }, [IntPtr]::Zero) | Out-Null',
      'Set-Content -LiteralPath $Out -Value $lines -Encoding UTF8; Add-Content -LiteralPath $Out -Value "end"'
    ) | Set-Content "$keep\enum.ps1" -Encoding UTF8
    $name = "crashlab-" + [guid]::NewGuid().ToString("N").Substring(0, 8)
    $action = New-ScheduledTaskAction -Execute "powershell.exe" -Argument "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File $keep\enum.ps1 -Out $out"
    $principal = New-ScheduledTaskPrincipal -UserId $env:USERNAME -LogonType Interactive -RunLevel Limited
    Register-ScheduledTask -TaskName $name -Action $action -Principal $principal -Force | Out-Null
    Start-ScheduledTask -TaskName $name
    for ($i = 0; $i -lt 100 -and -not (Test-Path $out); $i++) { Start-Sleep -Milliseconds 100 }
    Start-Sleep -Milliseconds 300
    Unregister-ScheduledTask -TaskName $name -Confirm:$false
    if (Test-Path $out) { Get-Content $out | ? { $_ -ne "end" }; Remove-Item $out }
  }
  "flags" { (Select-String "$steamRoot\steamapps\appmanifest_1422450.acf" -Pattern '"StateFlags"\s+"(\d+)"').Matches[0].Groups[1].Value }
  "remove" { Remove-Item -LiteralPath $Rest[0] -Force; "removed $($Rest[0])" }
  "close" {
    # As a user closing the window: WM_CLOSE from the desktop session, through a one-shot task.
    $name = "crashlab-" + [guid]::NewGuid().ToString("N").Substring(0, 8)
    $ps = "Add-Type -AssemblyName System.Diagnostics.Process; (Get-Process deadlock).CloseMainWindow()"
    $action = New-ScheduledTaskAction -Execute "powershell.exe" -Argument "-NoProfile -WindowStyle Hidden -Command `"$ps`""
    $principal = New-ScheduledTaskPrincipal -UserId $env:USERNAME -LogonType Interactive -RunLevel Limited
    Register-ScheduledTask -TaskName $name -Action $action -Principal $principal -Force | Out-Null
    Start-ScheduledTask -TaskName $name; Start-Sleep 3; Unregister-ScheduledTask -TaskName $name -Confirm:$false
    "closed"
  }
  "sc-close" {
    # As the taskbar's Close window: WM_SYSCOMMAND SC_CLOSE to the game's main window, from the desktop session.
    New-Item -ItemType Directory $keep -Force | Out-Null
    @(
      'Add-Type -Namespace CL -Name U -MemberDefinition ''[DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h, uint m, IntPtr w, IntPtr l);''',
      '[void][CL.U]::PostMessage((Get-Process deadlock).MainWindowHandle, 0x0112, [IntPtr]0xF060, [IntPtr]::Zero)'
    ) | Set-Content "$keep\sc-close.ps1" -Encoding UTF8
    $name = "crashlab-" + [guid]::NewGuid().ToString("N").Substring(0, 8)
    $action = New-ScheduledTaskAction -Execute "powershell.exe" -Argument "-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File $keep\sc-close.ps1"
    $principal = New-ScheduledTaskPrincipal -UserId $env:USERNAME -LogonType Interactive -RunLevel Limited
    Register-ScheduledTask -TaskName $name -Action $action -Principal $principal -Force | Out-Null
    Start-ScheduledTask -TaskName $name; Start-Sleep 3; Unregister-ScheduledTask -TaskName $name -Confirm:$false
    "sent SC_CLOSE"
  }
  default { throw "unknown command $Command" }
}
