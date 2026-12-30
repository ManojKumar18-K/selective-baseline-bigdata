$ErrorActionPreference = "Stop"
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21"
Set-Location (Join-Path $PSScriptRoot "..")

Write-Host "Compiling project with JMH annotation processor..."
mvn -o -B compile -q
mvn -o -B dependency:build-classpath "-Dmdep.outputFile=target/cp.txt" -q

$cp = "target/classes;" + (Get-Content target/cp.txt -Raw).Trim()
Write-Host "Running JMH join + repair benchmarks..."
& "$env:JAVA_HOME\bin\java.exe" `
    --enable-preview `
    --add-modules jdk.incubator.vector `
    --enable-native-access=ALL-UNNAMED `
    --add-opens=java.base/java.nio=ALL-UNNAMED `
    -cp $cp com.sbr.bench.RepairBenchmarkMain
