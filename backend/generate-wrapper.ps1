$ErrorActionPreference = "Stop"
$BackendDir = $PSScriptRoot
$GradleImage = "gradle:9.9.4-jdk25"
$DistributionSha256 = "b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b"
$WrapperJarSha256 = "621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8"

if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    throw "Docker is required. Do not generate the wrapper using a globally installed Gradle version."
}

docker run --rm -v "${BackendDir}:/workspace" -w /workspace $GradleImage `
    gradle --no-daemon wrapper --gradle-version 9.9.4 `
    --gradle-distribution-url "https://downloads.gradle.org/distributions/gradle-9.9.4-bin.zip" `
    --distribution-type bin `
    --gradle-distribution-sha256-sum $DistributionSha256
if ($LASTEXITCODE -ne 0) { throw "Gradle Wrapper generation failed." }

$WrapperJar = Join-Path $BackendDir "gradle/wrapper/gradle-wrapper.jar"
$Actual = (Get-FileHash -Algorithm SHA256 $WrapperJar).Hash.ToLowerInvariant()
if ($Actual -ne $WrapperJarSha256) {
    throw "Unexpected Gradle Wrapper JAR checksum: $Actual"
}

Write-Host "Gradle 9.9.4 wrapper generated and checksum verified."
Write-Host "Next: cd backend; .\gradlew.bat --version; .\gradlew.bat clean check bootJar"
