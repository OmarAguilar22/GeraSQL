#!/bin/bash
# Arranque del contenedor. La primera vez crea la base, su administrador y la llave del servidor
set -euo pipefail
umask 077

JAR=/opt/gerasql/gerasql.jar
DATOS=/var/lib/gerasql/datos/gerasql.db
LLAVE=/var/lib/gerasql/llave/llave

# El certificado es lo último que se crea: si falta, la preparación no terminó
if [ ! -f "$LLAVE.p12" ]; then
    : "${GERASQL_PASSWORD:?Falta la contraseña del administrador, de al menos 12 caracteres}"
    printf '%s\n' "${GERASQL_USUARIO:-admin}" "$GERASQL_PASSWORD" "$GERASQL_PASSWORD" \
        | java -jar "$JAR" --preparar "$DATOS" "$LLAVE" /inicio.d
fi

unset GERASQL_PASSWORD

# El servidor escribe aquí la huella y la clave de red, para los contenedores que compartan este volumen.
# Lo pueden leer todos sus usuarios: las aplicaciones no siempre corren como root
export GERASQL_CONEXION=/conexion/red.env
install -m 644 /dev/null "$GERASQL_CONEXION"
exec java -jar "$JAR" --servidor "$DATOS" "$LLAVE" /run/gerasql/socket 0.0.0.0:5454
