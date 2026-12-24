param(
    [Parameter(Mandatory = $true)]
    [string]$AdbPath,
    [string]$Serial,
    [ValidateSet("D1", "D2")]
    [Parameter(Mandatory = $true)]
    [string]$DeviceSlot,
    [Parameter(Mandatory = $true)]
    [string]$BuildSha,
    [Parameter(Mandatory = $true)]
    [string]$ModelSha,
    [Parameter(Mandatory = $true)]
    [string]$CorpusSha,
    [Parameter(Mandatory = $true)]
    [string]$ConfigSha,
    [Parameter(Mandatory = $true)]
    [string]$OutputDirectory
)

$ErrorActionPreference = "Stop"
$adbPrefix = @()
if ($Serial) {
    $adbPrefix = @("-s", $Serial)
}

function Invoke-Adb {
    param([string[]]$Arguments)
    & $AdbPath @adbPrefix @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "adb command failed: $($Arguments -join ' ')"
    }
}

$instrument = "com.xianying.beta.test/androidx.test.runner.AndroidJUnitRunner"
$common = @(
    "-e", "deviceSlot", $DeviceSlot,
    "-e", "buildSha", $BuildSha,
    "-e", "modelSha", $ModelSha,
    "-e", "corpusSha", $CorpusSha,
    "-e", "configSha", $ConfigSha
)

Invoke-Adb @("shell", "am", "force-stop", "com.xianying.beta")
Invoke-Adb (@("shell", "am", "instrument", "-w") + `
    @("-e", "coldRun", "true") + $common + @($instrument))

Invoke-Adb @("shell", "am", "force-stop", "com.xianying.beta")
Invoke-Adb (@("shell", "am", "instrument", "-w") + `
    @("-e", "hotRun", "true") + $common + @($instrument))

Invoke-Adb @("shell", "am", "force-stop", "com.xianying.beta")
Invoke-Adb (@("shell", "am", "instrument", "-w") + `
    @("-e", "imageRun", "true") + $common + @($instrument))

New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
Invoke-Adb @(
    "pull",
    "/sdcard/Android/data/com.xianying.beta/files/evidence",
    $OutputDirectory
)
