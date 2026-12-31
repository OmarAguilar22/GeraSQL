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
        | java -jar "$JAR" --preparar "$DATOS" "$LLAVE"
fi

unset GERASQL_PASSWORD
exec java -jar "$JAR" --servidor "$DATOS" "$LLAVE" /run/gerasql/socket 0.0.0.0:5454
