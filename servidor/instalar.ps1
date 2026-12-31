# Instala o actualiza GeraSQL en Windows para tu usuario, sin permisos de administrador. Necesita un JDK 21.
#   powershell -ExecutionPolicy Bypass -File servidor\instalar.ps1 [ruta\gerasql.jar]
param([string]$Jar = "$PSScriptRoot\..\target\gerasql-1.0-SNAPSHOT.jar")
$ErrorActionPreference = 'Stop'

$programa = "$env:LOCALAPPDATA\Programs\GeraSQL"
$raiz = "$env:ProgramData\GeraSQL"
$datos = "$raiz\datos"

if (-not (Test-Path $Jar)) { throw "No existe $Jar. Créalo con: mvn package" }

$jpackage = (Get-Command jpackage -ErrorAction SilentlyContinue).Source
if (-not $jpackage) { throw 'No se encontró jpackage: instala un JDK 21 y añade su carpeta bin al PATH' }
if ([int]((& $jpackage --version) -split '\.')[0] -lt 21) { throw "Hace falta un JDK 21 o posterior: $jpackage" }

if (Get-Process GeraSQL -ErrorAction SilentlyContinue | Where-Object Path -eq "$programa\GeraSQL.exe") {
    throw 'GeraSQL está abierto: ciérralo y vuelve a intentarlo'
}

# En ProgramData cualquier usuario puede crear carpetas y leer las de los demás
$yo = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value

if (Test-Path $raiz) {
    $dueno = (Get-Acl $raiz).GetOwner([Security.Principal.SecurityIdentifier]).Value
    if ($dueno -notin $yo, 'S-1-5-32-544', 'S-1-5-18') { throw "La carpeta $raiz es de otro usuario de este equipo" }
} else {
    New-Item -ItemType Directory $raiz | Out-Null

    # Solo tú, los administradores y el sistema, como hace un servidor con su carpeta de datos
    icacls $raiz /inheritance:r /grant:r "*${yo}:(OI)(CI)F" `
        '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-18:(OI)(CI)F' | Out-Null
    if ($LASTEXITCODE -ne 0) { Remove-Item $raiz; throw "No se pudo proteger $raiz" }
}

# Se crea aparte: si algo falla, sigue la versión anterior
$temporal = Join-Path $env:TEMP "gerasql-$([guid]::NewGuid())"
New-Item -ItemType Directory "$temporal\jar" | Out-Null

try {
    Copy-Item $Jar "$temporal\jar\gerasql.jar"

    # jlink-options: sin --strip-native-commands, porque el servidor usa keytool para crear su certificado
    & $jpackage --type app-image --name GeraSQL --icon "$PSScriptRoot\gerasql.ico" --win-console `
        --input "$temporal\jar" --main-jar gerasql.jar --dest "$temporal\salida" `
        --add-modules 'java.base,jdk.crypto.ec,jdk.localedata,jdk.charsets' `
        --jlink-options '--strip-debug --no-man-pages --no-header-files'
    if ($LASTEXITCODE -ne 0) { throw 'jpackage no pudo crear el programa' }

    # Los datos están en otra carpeta: aquí solo hay programa
    if (Test-Path $programa) { Remove-Item -Recurse -Force $programa }
    New-Item -ItemType Directory -Force (Split-Path $programa), $datos | Out-Null
    Move-Item "$temporal\salida\GeraSQL" $programa
} finally {
    Remove-Item -Recurse -Force $temporal
}

$acceso = (New-Object -ComObject WScript.Shell).CreateShortcut(
    "$env:APPDATA\Microsoft\Windows\Start Menu\Programs\GeraSQL.lnk")
$acceso.TargetPath = "$programa\GeraSQL.exe"

# Windows Terminal muestra el logo en color; la consola clásica, no
$terminal = (Get-Command wt.exe -ErrorAction SilentlyContinue).Source
if ($terminal) {
    $acceso.TargetPath = $terminal
    $acceso.Arguments = "-d `"$datos`" `"$programa\GeraSQL.exe`""
}

$acceso.WorkingDirectory = $datos
$acceso.IconLocation = "$programa\GeraSQL.exe,0"
$acceso.Save()

& "$programa\GeraSQL.exe" --logo
Write-Host "Instalado. Ábrelo desde el menú Inicio: GeraSQL"
Write-Host "Tu base de datos estará en $datos\gerasql.db"
