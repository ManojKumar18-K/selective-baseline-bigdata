param([int]$Port = 8085)
$ErrorActionPreference = "Stop"
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21"
Set-Location (Join-Path $PSScriptRoot "..")

if (-not (Test-Path "data/historical.parquet")) {
    Write-Host "Generating 1M historical + 200K stream telemetry dataset..."
    .\python\.venv\Scripts\python.exe python\generate_data.py --seed 42 --historical-rows 1000000 --stream-rows 200000
}

if (-not (Test-Path "models/anomaly_model.onnx")) {
    Write-Host "Training and exporting Isolation Forest model..."
    .\python\.venv\Scripts\python.exe python\train_model.py --seed 42 --n-estimators 100 --max-samples 256 --contamination 0.01
}

if (-not (Test-Path "ui/dist/index.html")) {
    Write-Host "Building React UI..."
    Push-Location ui
    npm run build
    Pop-Location
}

mvn -o -B compile -q
if (-not (Test-Path "target/cp.txt")) {
    mvn -o -B dependency:build-classpath "-Dmdep.outputFile=target/cp.txt" -q
}

$cp = "target/classes;" + (Get-Content target/cp.txt -Raw).Trim()
Write-Host "Starting SBR Operations Console on http://127.0.0.1:$Port ..."
& "$env:JAVA_HOME\bin\java.exe" `
    --enable-preview `
    --add-modules jdk.incubator.vector `
    --enable-native-access=ALL-UNNAMED `
    --add-opens=java.base/java.nio=ALL-UNNAMED `
    -cp $cp com.sbr.app.SbrServerMain $Port
