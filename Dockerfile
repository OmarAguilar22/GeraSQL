FROM maven:3.9-eclipse-temurin-21 AS compilar
WORKDIR /app
COPY pom.xml .
COPY src/main src/main
RUN mvn -q package

FROM eclipse-temurin:21-jre
RUN useradd --system --user-group --home-dir /var/lib/gerasql --shell /usr/sbin/nologin gerasql \
    && install -d -m 700 -o gerasql -g gerasql /var/lib/gerasql /var/lib/gerasql/datos /var/lib/gerasql/llave /run/gerasql \
    && install -d -m 755 -o gerasql -g gerasql /conexion /inicio.d
COPY --from=compilar /app/target/gerasql-1.0-SNAPSHOT.jar /opt/gerasql/gerasql.jar
COPY servidor/docker.sh /opt/gerasql/docker.sh
RUN printf '#!/bin/sh\nexec java -jar /opt/gerasql/gerasql.jar --conectar "$@"\n' > /usr/local/bin/gerasql \
    && chmod 755 /usr/local/bin/gerasql
USER gerasql
VOLUME /var/lib/gerasql
EXPOSE 5454
ENTRYPOINT ["bash", "/opt/gerasql/docker.sh"]
