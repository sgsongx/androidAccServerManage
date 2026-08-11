# ============================================================
#  Android Accessibility Service Manager
#  Manages multiple accessibility services via ADB
#  Supports: list, enable, disable, add, remove, watch
#  可以不用安装[Shizuku](https://shizuku.rikka.app/), 需要ADB命令 数据线和PC
# ============================================================

param(
    [Parameter(Position = 0)]
    [ValidateSet("list", "enable", "disable", "add", "remove", "watch")]
    [string]$Action = "enable",

    [Parameter(Position = 1)]
    [string[]]$Services,

    [switch]$All,
    [switch]$Wait,

    # Parameters for 'add' action
    [string]$Name,
    [string]$Package,
    [string]$Service
)

$ErrorActionPreference = "SilentlyContinue"
$ConfigPath = Join-Path $PSScriptRoot "a11y-services.json"
$SecurityCenter = "com.miui.securitycenter"
$MaxRetry = 3

# ============================================================
#  Config Management
# ============================================================

function Get-ServiceConfig {
    if (-not (Test-Path $ConfigPath)) {
        Write-Color "Config file not found, creating default..." "Yellow"
        $default = @{
            services = @(
                @{
                    name    = "RustDesk"
                    package = "com.carriez.flutter_hbb"
                    service = "com.carriez.flutter_hbb.InputService"
                    builtin = $true
                }
            )
        }
        $default | ConvertTo-Json -Depth 5 | Set-Content -Path $ConfigPath -Encoding UTF8
    }
    $json = Get-Content -Path $ConfigPath -Raw | ConvertFrom-Json
    return $json
}

function Save-ServiceConfig($config) {
    $config | ConvertTo-Json -Depth 5 | Set-Content -Path $ConfigPath -Encoding UTF8
}

function Get-ServiceEntry($config, [string]$serviceName) {
    return $config.services | Where-Object { $_.name -eq $serviceName }
}

# ============================================================
#  ADB Helpers
# ============================================================

function Write-Color($Text, $Color = "White") {
    Write-Host $Text -ForegroundColor $Color
}

function Test-AdbDevice {
    $devices = adb devices 2>$null | Select-String "device$"
    return [bool]$devices
}

function Wait-ForDevice {
    if (Test-AdbDevice) { return $true }
    if (-not $Wait) { return $false }

    Write-Color "Waiting for device... (ensure USB debugging is on)" "Yellow"
    $timeout = 60
    $elapsed = 0
    while (-not (Test-AdbDevice) -and $elapsed -lt $timeout) {
        Start-Sleep -Seconds 2
        $elapsed += 2
        Write-Host "." -NoNewline
    }
    Write-Host ""
    return (Test-AdbDevice)
}

function Get-EnabledA11yServices {
    $raw = adb shell settings get secure enabled_accessibility_services 2>$null
    if ($raw -eq "null" -or [string]::IsNullOrWhiteSpace($raw)) { return @() }
    return ($raw.Trim() -split ":") | Where-Object { $_ -ne "" }
}

function Test-ServiceEnabled([string]$componentName) {
    $enabled = Get-EnabledA11yServices
    return ($enabled -contains $componentName)
}

# ============================================================
#  Actions: List
# ============================================================

function Show-ServiceList {
    $config = Get-ServiceConfig
    $enabled = Get-EnabledA11yServices

    Write-Color ""
    Write-Color "===== Registered Accessibility Services =====" "Cyan"
    Write-Color ""

    if ($config.services.Count -eq 0) {
        Write-Color "  No services registered." "DarkGray"
        Write-Color "  Use: add -Name X -Package com.x -Service com.x.Svc" "DarkGray"
        Write-Color ""
        return
    }

    $i = 0
    foreach ($svc in $config.services) {
        $i++
        $component = "$($svc.package)/$($svc.service)"
        $isActive = $enabled -contains $component
        $tag = if ($svc.builtin) { "[builtin]" } else { "[custom] " }

        $statusIcon = if ($isActive) { "[ON] " } else { "[OFF]" }
        $statusColor = if ($isActive) { "Green" } else { "DarkGray" }

        Write-Color "  $statusIcon " -NoNewline
        Write-Color $statusColor -NoNewline
        Write-Host "$tag " -NoNewline
        Write-Color "$($svc.name)" "White"
        Write-Color "        $($svc.package)" "DarkGray"
        Write-Color "        $($svc.service)" "DarkGray"
        Write-Host ""
    }

    Write-Color "  ---" "DarkGray"
    Write-Color "  Currently enabled: $($enabled.Count) service(s)" "DarkGray"
    Write-Color ""
}

# ============================================================
#  Actions: Enable
# ============================================================

function Enable-A11yServices([string[]]$serviceNames, [switch]$enableAll) {
    $config = Get-ServiceConfig

    if ($enableAll) {
        $targets = $config.services
    } else {
        $targets = @()
        foreach ($name in $serviceNames) {
            $entry = Get-ServiceEntry $config $name
            if ($entry) {
                $targets += $entry
            } else {
                Write-Color "  Service not found: $name" "Red"
            }
        }
    }

    if ($targets.Count -eq 0) {
        Write-Color "No valid services to enable." "Red"
        return $false
    }

    # Check device
    if (-not (Wait-ForDevice)) {
        Write-Color "No ADB device detected!" "Red"
        Write-Color "  Tip: Use -Wait to wait for device connection" "DarkGray"
        return $false
    }

    $model = (adb shell getprop ro.product.model 2>$null).Trim()
    Write-Color "Connected: $model" "Green"
    Write-Color ""

    # Check all packages installed
    $valid = @()
    foreach ($svc in $targets) {
        $pkg = adb shell pm list packages 2>$null | Select-String $svc.package
        if ($pkg) {
            $valid += $svc
        } else {
            Write-Color "  SKIP: $($svc.name) - package not installed" "Yellow"
        }
    }

    if ($valid.Count -eq 0) {
        Write-Color "No valid services to enable." "Red"
        return $false
    }

    # Enable with retry
    Write-Color "Enabling $($valid.Count) service(s)..." "White"
    Write-Color ""

    for ($i = 1; $i -le $MaxRetry; $i++) {
        if ($i -gt 1) {
            Write-Color "Attempt $i ..." "Yellow"
        }
        $success = Set-AccessibilityServices $valid
        if ($success) { return $true }
        if ($i -lt $MaxRetry) {
            Write-Color "Retrying..." "DarkGray"
            Start-Sleep -Seconds 2
        }
    }

    Write-Color "FAILED after $MaxRetry attempts" "Red"
    return $false
}

function Set-AccessibilityServices($services) {
    Write-Color "[1/4] Stopping SecurityCenter..." "Yellow"
    adb shell am force-stop $SecurityCenter 2>$null
    Start-Sleep -Milliseconds 500

    # Build component list: merge existing enabled + new targets
    $existing = Get-EnabledA11yServices
    $newComponents = $services | ForEach-Object { "$($_.package)/$($_.service)" }

    # Merge (deduplicate)
    $all = [System.Collections.Generic.HashSet[string]]::new()
    foreach ($c in $existing) { [void]$all.Add($c) }
    foreach ($c in $newComponents) { [void]$all.Add($c) }
    $merged = ($all -join ":")

    Write-Color "[2/4] Enabling services..." "Yellow"
    adb shell settings put secure enabled_accessibility_services $merged 2>$null
    adb shell settings put secure accessibility_enabled 1 2>$null
    Start-Sleep -Seconds 1

    Write-Color "[3/4] Verifying settings..." "Yellow"
    $enabledNow = adb shell settings get secure enabled_accessibility_services 2>$null

    $allOk = $true
    foreach ($svc in $services) {
        $component = "$($svc.package)/$($svc.service)"
        if ($enabledNow -match [regex]::Escape($svc.package)) {
            Write-Color "  -> $($svc.name): OK" "Green"
        } else {
            Write-Color "  -> $($svc.name): FAILED" "Red"
            $allOk = $false
        }
    }

    Write-Color "[4/4] Checking service binding..." "Yellow"

    # Poll for binding
    for ($t = 0; $t -lt 8; $t++) {
        Start-Sleep -Seconds 1
        $dump = adb shell dumpsys accessibility 2>$null
        $boundCount = 0
        foreach ($svc in $services) {
            $match = $dump | Select-String "Bound services.*$($svc.package)"
            if ($match) { $boundCount++ }
        }
        if ($boundCount -eq $services.Count) { break }
    }

    foreach ($svc in $services) {
        $enabledSvc = $dump | Select-String "Enabled services.*$($svc.package)"
        $bound = $dump | Select-String "Bound services.*$($svc.package)"
        if ($enabledSvc) {
            Write-Color "  -> $($svc.name): Enabled OK" "Green"
            if (-not $bound) {
                Write-Color "     (binding pending)" "Yellow"
            }
        }
    }

    return $allOk
}

# ============================================================
#  Actions: Disable
# ============================================================

function Disable-A11yServices([string[]]$serviceNames) {
    $config = Get-ServiceConfig

    $targets = @()
    foreach ($name in $serviceNames) {
        $entry = Get-ServiceEntry $config $name
        if ($entry) {
            $targets += $entry
        } else {
            Write-Color "  Service not found: $name" "Red"
        }
    }

    if ($targets.Count -eq 0) {
        Write-Color "No valid services to disable." "Red"
        return
    }

    if (-not (Wait-ForDevice)) {
        Write-Color "No ADB device detected!" "Red"
        return
    }

    $existing = Get-EnabledA11yServices
    $toRemove = $targets | ForEach-Object { "$($_.package)/$($_.service)" }

    $remaining = $existing | Where-Object { $_ -notin $toRemove }
    $newValue = if ($remaining.Count -eq 0) { "" } else { ($remaining -join ":") }

    Write-Color "Disabling $($targets.Count) service(s)..." "Yellow"
    adb shell settings put secure enabled_accessibility_services $newValue 2>$null

    if ($remaining.Count -eq 0) {
        adb shell settings put secure accessibility_enabled 0 2>$null
    }

    foreach ($svc in $targets) {
        $component = "$($svc.package)/$($svc.service)"
        if ($component -notin (Get-EnabledA11yServices)) {
            Write-Color "  -> $($svc.name): Disabled" "Green"
        } else {
            Write-Color "  -> $($svc.name): Still enabled?" "Yellow"
        }
    }
}

# ============================================================
#  Actions: Add / Remove
# ============================================================

function Add-ServiceEntry {
    if ([string]::IsNullOrWhiteSpace($Name) -or
        [string]::IsNullOrWhiteSpace($Package) -or
        [string]::IsNullOrWhiteSpace($Service)) {
        Write-Color "Usage: add -Name <name> -Package <pkg> -Service <class>" "Red"
        Write-Color "Example: add -Name Tasker -Package net.dinglisch.android.taskerm -Service net.dinglisch.android.taskerm.AccessibilityService" "DarkGray"
        return
    }

    $config = Get-ServiceConfig

    # Check duplicate
    $existing = $config.services | Where-Object { $_.name -eq $Name }
    if ($existing) {
        Write-Color "Service '$Name' already exists." "Red"
        return
    }

    $newEntry = @{
        name    = $Name
        package = $Package
        service = $Service
        builtin = $false
    }

    $config.services += $newEntry
    Save-ServiceConfig $config
    Write-Color "Added: $Name ($Package)" "Green"
}

function Remove-ServiceEntry([string]$serviceName) {
    $config = Get-ServiceConfig
    $entry = Get-ServiceEntry $config $serviceName

    if (-not $entry) {
        Write-Color "Service not found: $serviceName" "Red"
        return
    }

    if ($entry.builtin) {
        Write-Color "Cannot remove builtin service: $serviceName" "Red"
        return
    }

    $config.services = @($config.services | Where-Object { $_.name -ne $serviceName })
    Save-ServiceConfig $config
    Write-Color "Removed: $serviceName" "Green"
}

# ============================================================
#  Actions: Watch
# ============================================================

function Watch-A11yServices {
    if (-not (Wait-ForDevice)) {
        Write-Color "No ADB device detected!" "Red"
        return
    }

    $config = Get-ServiceConfig
    if ($config.services.Count -eq 0) {
        Write-Color "No services registered to watch." "Red"
        return
    }

    Write-Color ""
    Write-Color "===== Watch Mode =====" "Cyan"
    Write-Color "  Monitoring $($config.services.Count) service(s)" "DarkGray"
    Write-Color "  Interval: 10 seconds" "DarkGray"
    Write-Color "  Press Ctrl+C to stop" "DarkGray"
    Write-Color ""

    while ($true) {
        Start-Sleep -Seconds 10

        $enabled = Get-EnabledA11yServices
        $disabled = @()

        foreach ($svc in $config.services) {
            $component = "$($svc.package)/$($svc.service)"
            if ($component -notin $enabled) {
                $disabled += $svc
            }
        }

        if ($disabled.Count -gt 0) {
            $ts = Get-Date -Format "HH:mm:ss"
            $names = ($disabled | ForEach-Object { $_.name }) -join ", "
            Write-Color "[$ts] Disabled detected: $names - Re-enabling..." "Yellow"
            Set-AccessibilityServices $disabled | Out-Null
        }
    }
}

# ============================================================
#  Main
# ============================================================

Write-Color ""
Write-Color "===== Android Accessibility Service Manager =====" "Cyan"

switch ($Action) {
    "list" {
        if (-not (Wait-ForDevice)) {
            Write-Color "No ADB device detected! Showing config only." "Yellow"
            Write-Color ""
            $config = Get-ServiceConfig
            foreach ($svc in $config.services) {
                $tag = if ($svc.builtin) { "[builtin]" } else { "[custom] " }
                Write-Host "  $tag $($svc.name)"
                Write-Color "        $($svc.package)/$($svc.service)" "DarkGray"
            }
            Write-Host ""
        } else {
            Show-ServiceList
        }
    }

    "enable" {
        if ($All) {
            $success = Enable-A11yServices -enableAll
        } elseif ($Services) {
            $success = Enable-A11yServices $Services
        } else {
            # Default: enable RustDesk for backward compatibility
            Write-Color "  No service specified, defaulting to RustDesk" "DarkGray"
            $success = Enable-A11yServices @("RustDesk")
        }

        if ($success) {
            Write-Color ""
            Write-Color "========================================" "Green"
            Write-Color "  SUCCESS!" "Green"
            Write-Color "========================================" "Green"
        } else {
            Write-Color ""
            Write-Color "========================================" "Red"
            Write-Color "  FAILED - Please check your phone" "Red"
            Write-Color "========================================" "Red"
            exit 1
        }
    }

    "disable" {
        if ($Services) {
            Disable-A11yServices $Services
        } else {
            Write-Color "Usage: disable <service-name> [<service-name>...]" "Red"
        }
    }

    "add" {
        Add-ServiceEntry
    }

    "remove" {
        if ($Services) {
            Remove-ServiceEntry $Services[0]
        } else {
            Write-Color "Usage: remove <service-name>" "Red"
        }
    }

    "watch" {
        Watch-A11yServices
    }
}
