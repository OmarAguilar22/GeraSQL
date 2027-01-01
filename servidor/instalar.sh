#!/bin/bash
# Instala o actualiza GeraSQL como servicio.
#   sudo bash instalar.sh gerasql.jar                      solo para este equipo
#   sudo bash instalar.sh gerasql.jar 192.168.0.10:5454    también por red, con TLS
set -euo pipefail

JAR=${1:?Uso: sudo bash instalar.sh gerasql.jar [IP:PUERTO]}
RED=${2:-}
DATOS=/var/lib/gerasql
JAVA=$(readlink -f "$(command -v java)")

[ "$(id -u)" = 0 ] || { echo "Ejecútalo con sudo"; exit 1; }
[[ -z $RED || $RED =~ ^[][0-9A-Za-z.:-]+:[0-9]+$ ]] || { echo "Se esperaba IP:PUERTO"; exit 1; }

# Usuario sin contraseña ni acceso: el único que puede leer la base
id gerasql >/dev/null 2>&1 || useradd --system --user-group --home-dir "$DATOS" --shell /usr/sbin/nologin gerasql

"$JAVA" -jar "$JAR" --logo

systemctl stop gerasql 2>/dev/null || true
install -d -m 755 /opt/gerasql
install -m 644 "$JAR" /opt/gerasql/gerasql.jar
install -d -m 700 -o gerasql -g gerasql "$DATOS" "$DATOS/datos" "$DATOS/llave"

cat > /usr/local/bin/gerasql <<FIN
#!/bin/sh
# gerasql [-h IP] [-p PUERTO] [-U USUARIO] [-c SQL]
exec "$JAVA" -jar /opt/gerasql/gerasql.jar --conectar "\$@"
FIN
chmod 755 /usr/local/bin/gerasql
# El nombre anterior
ln -sf gerasql /usr/local/bin/gerasql-cliente

# Acceso con el icono en el menú de aplicaciones, si hay escritorio
ICONO=$(dirname "$0")/gerasql.png
if [ -f "$ICONO" ]; then
    install -D -m 644 "$ICONO" /usr/share/icons/hicolor/256x256/apps/gerasql.png
    install -d -m 755 /usr/share/applications
    cat > /usr/share/applications/gerasql.desktop <<FIN
[Desktop Entry]
Type=Application
Name=GeraSQL
Comment=Consola de la base de datos GeraSQL
Exec=/usr/local/bin/gerasql
Icon=gerasql
Terminal=true
Categories=Development;Database;
FIN
    chmod 644 /usr/share/applications/gerasql.desktop
fi

cat > /etc/systemd/system/gerasql.service <<FIN
[Unit]
Description=GeraSQL
After=network-online.target
Wants=network-online.target

[Service]
User=gerasql
Group=gerasql
ExecStart="$JAVA" -jar /opt/gerasql/gerasql.jar --servidor $DATOS/datos/gerasql.db $DATOS/llave/llave /run/gerasql/socket $RED
SuccessExitStatus=143
Restart=on-failure
RestartSec=5
RuntimeDirectory=gerasql
RuntimeDirectoryMode=0750
UMask=0007
NoNewPrivileges=yes
ProtectSystem=strict
ReadWritePaths=$DATOS
ProtectHome=yes
PrivateTmp=yes
PrivateDevices=yes
ProtectKernelTunables=yes
ProtectControlGroups=yes
RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6

[Install]
WantedBy=multi-user.target
FIN

# La primera vez crea la base, su administrador y la llave del servidor
if [ ! -f "$DATOS/llave/llave" ]; then
    (cd "$DATOS" && umask 077 && runuser -u gerasql -- "$JAVA" -jar /opt/gerasql/gerasql.jar \
        --preparar "$DATOS/datos/gerasql.db" "$DATOS/llave/llave")
fi

systemctl daemon-reload
systemctl enable gerasql
systemctl restart gerasql
sleep 2
systemctl --no-pager --lines=5 status gerasql

echo
echo "Para usarlo desde este equipo: sudo usermod -aG gerasql TU_USUARIO, vuelve a entrar y ejecuta gerasql"

if [ -n "$RED" ]; then
    echo "Los otros equipos piden una clave de red la primera vez. Para verla: sudo cat $DATOS/llave/llave.red"
    echo "Cópiala por un medio seguro: es lo que protege la conexión frente a ordenadores cuánticos"
fi
