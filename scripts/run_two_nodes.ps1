$ErrorActionPreference = "Stop"
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21"
Set-Location (Join-Path $PSScriptRoot "..")

mvn -o -B compile -q
if (-not (Test-Path "target/cp.txt")) {
    mvn -o -B dependency:build-classpath "-Dmdep.outputFile=target/cp.txt" -q
}
$cp = "target/classes;" + (Get-Content target/cp.txt -Raw).Trim()
$jvmFlags = @(
    "--enable-preview",
    "--add-modules", "jdk.incubator.vector",
    "--enable-native-access=ALL-UNNAMED",
    "--add-opens=java.base/java.nio=ALL-UNNAMED",
    "-cp", $cp
)

Write-Host "Starting Node B (partition 1) on 127.0.0.1:9102 as separate OS process..."
$nodeB = Start-Process -FilePath "$env:JAVA_HOME\bin\java.exe" `
    -ArgumentList ($jvmFlags + @("com.sbr.dist.DistributedNodeMain", "node-B", "1", "9102", "9101", "data/manifests/node-b")) `
    -PassThru -NoNewWindow

Start-Sleep -Milliseconds 800
try {
    Write-Host "Starting Node A (partition 0) on 127.0.0.1:9101 and sending 3 correction deltas..."
    & "$env:JAVA_HOME\bin\java.exe" @jvmFlags `
        com.sbr.dist.DistributedNodeMain node-A 0 9101 9102 data/manifests/node-a --send-demo
} finally {
    if ($nodeB -and -not $nodeB.HasExited) {
        Stop-Process -Id $nodeB.Id -Force
    }
}
