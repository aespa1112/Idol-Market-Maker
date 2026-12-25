# 一鍵本機 Demo（Windows PowerShell）：MarketServer + 2~3 個 WarRoomApp。
# 用法：.\demo.ps1 [-Port 8888] [-Clients 3] [-Ai varied] [-DryRun]
# 需先編譯（mvn compile 或手動 javac，見 README）並設定 JAVAFX_HOME。
param(
    [int]$Port = 8888,
    [int]$Clients = 3,
    [ValidateSet("baseline", "varied")][string]$Ai = "baseline",
    [switch]$DryRun
)
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
if ($Clients -lt 1 -or $Clients -gt 11) { throw "-Clients 須為 1..11" }
$fxLib = $null
if ($env:JAVAFX_HOME) { $fxLib = Join-Path $env:JAVAFX_HOME "lib" }
elseif (Test-Path "lib/javafx") { $fxLib = "lib/javafx" }
if (-not $fxLib -or -not (Test-Path $fxLib)) {
    throw "找不到 JavaFX 21：請設定 JAVAFX_HOME（見 README）"
}
$cp = if (Test-Path "out") { "out" } elseif (Test-Path "target/classes") { "target/classes" } else {
    throw "尚未編譯：請先 mvn compile 或依 README 手動編譯"
}
$names = @("社長A","社長B","社長C","社長D","社長E","社長F","社長G","社長H","社長I","社長J","社長K")
Write-Host "[demo] server port=$Port clients=$Clients ai=$Ai cp=$cp"
if ($DryRun) {
    Write-Host "[demo] dry-run: MarketServer --port=$Port --ai=$Ai"
    for ($i = 0; $i -lt $Clients; $i++) {
        Write-Host "[demo] dry-run client ${i}: --host=127.0.0.1 --port=$Port --name=$($names[$i]) --join=$i"
    }
    exit 0
}
$procs = @()
try {
    $procs += Start-Process java -PassThru -ArgumentList @(
        "-Xmx1G", "-cp", $cp,
        "com.idolmarketmaker.server.MarketServer", "--port=$Port", "--ai=$Ai")
    Start-Sleep -Seconds 1
    for ($i = 0; $i -lt $Clients; $i++) {
        $procs += Start-Process java -PassThru -ArgumentList @(
            "--module-path", $fxLib, "--add-modules", "javafx.controls",
            "-cp", $cp, "com.idolmarketmaker.client.WarRoomApp",
            "--host=127.0.0.1", "--port=$Port", "--name=$($names[$i])", "--join=$i")
        Start-Sleep -Milliseconds 500
    }
    Write-Host "[demo] 已啟動；按 Enter 結束並清理子程序。"
    [void](Read-Host)
}
finally {
    foreach ($p in $procs) {
        if ($p -and -not $p.HasExited) { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue }
    }
}
