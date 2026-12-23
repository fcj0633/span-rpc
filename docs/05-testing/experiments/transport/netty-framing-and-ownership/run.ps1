param([string]$SocketTempDir)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot/../../../../..").Path
if (-not $SocketTempDir) {
    $SocketTempDir = Join-Path $root 'target/v3-sockets'
}
$socketDir = (New-Item -ItemType Directory -Force $SocketTempDir).FullName
Push-Location $root
try {
    # Windows JDK Selector wakeup socket can fail with the host default TEMP path.
    # Scope the alternate directory to this experiment JVM, leaving host configuration intact.
    mvn -B -ntp -f "$PSScriptRoot/pom.xml" clean test org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree "-Djdk.net.unixdomain.tmpdir=$socketDir"
    if ($LASTEXITCODE -ne 0) { throw 'V3 experiment failed' }
} finally { Pop-Location }
