package com.gerasql.interprete;

import com.gerasql.catalog.Catalog;
import com.gerasql.catalog.ForeignKey;
import com.gerasql.catalog.Index;
import com.gerasql.catalog.TableSchema;
import com.gerasql.catalog.User;
import com.gerasql.parser.dto.Column;
import com.gerasql.storage.StorageEngine;
import com.gerasql.storage.Tipos;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

// Escribe la base como instrucciones SQL. No incluye usuarios ni permisos: las contraseñas no se pueden recuperar
public final class Exportacion {

    private static final int TROZO = 32_000;

    private Exportacion() {
    }

    public static void escribir(
            Catalog catalog, StorageEngine storage, Rutinas rutinas, User usuario, Consumer<String> salida
    ) {

        if (!usuario.isAdmin()) {
            throw new SecurityException("Solo un administrador puede exportar la base");
        }

        StringBuilder trozo = new StringBuilder("-- Copia de GeraSQL. Los datos NO están cifrados\n");

        List<TableSchema> tablas = catalog.getSchemas().values().stream()
                .filter(s -> !Rutinas.SISTEMA.contains(s.getTableName()))
                .sorted(Comparator.comparing(TableSchema::getTableName)).toList();

        new Esquemas(catalog, storage).nombres()
                .forEach(esquema -> trozo.append("CREATE SCHEMA ").append(esquema).append(";\n"));

        // Las de las columnas SERIAL se crean con su tabla: solo falta por dónde iban
        Map<String, Long> secuencias = new Secuencias(catalog, storage).todas();
        Map<String, Long> incrementos = new Secuencias(catalog, storage).incrementos();
        StringBuilder reinicios = new StringBuilder();

        for (TableSchema tabla : tablas) {
            for (Column columna : tabla.getColumnas()) {
                if (columna.esSerial(tabla.getTableName())) {
                    String secuencia = Column.secuencia(tabla.getTableName(), columna.getNombre());
                    reinicios.append("ALTER SEQUENCE ").append(secuencia)
                            .append(" RESTART WITH ").append(secuencias.remove(secuencia)).append(";\n");
                }
            }
        }

        secuencias.forEach((nombre, siguiente) -> trozo.append("CREATE SEQUENCE ").append(nombre)
                .append(" START WITH ").append(siguiente)
                .append(incrementos.containsKey(nombre) ? " INCREMENT BY " + incrementos.get(nombre) : "").append(";\n"));

        for (TableSchema tabla : tablas) {

            trozo.append(crearTabla(tabla));

            for (StorageEngine.Ubicacion ubicacion : storage.filas(tabla)) {

                List<String> valores = new ArrayList<>();
                ubicacion.fila().getValores().forEach(valor -> valores.add(literal(valor)));

                trozo.append("INSERT INTO ").append(tabla.getTableName())
                        .append(" VALUES (").append(String.join(", ", valores)).append(");\n");

                if (trozo.length() > TROZO) {
                    salida.accept(trozo.toString());
                    trozo.setLength(0);
                }
            }
        }

        trozo.append(reinicios);

        // Cuando ya están todas las filas: una tabla puede apuntar a otra que va después
        for (TableSchema tabla : tablas) {

            tabla.getChecks().forEach(check -> trozo.append("ALTER TABLE ").append(tabla.getTableName())
                    .append(" ADD CONSTRAINT ").append(check.nombre())
                    .append(" CHECK (").append(check.expresion()).append(");\n"));

            for (ForeignKey foranea : tabla.getForaneas()) {
                trozo.append("ALTER TABLE ").append(tabla.getTableName())
                        .append(" ADD FOREIGN KEY ").append(columnas(tabla, foranea.columnas()))
                        .append(" REFERENCES ").append(foranea.tabla())
                        .append(columnas(catalog.buscarTabla(foranea.tabla()), foranea.referencias()))
                        .append(foranea.cascada() ? " ON DELETE CASCADE;\n" : ";\n");
            }
        }

        // Al final, para que los triggers no actúen sobre las filas que se importan
        Jobs jobs = new Jobs(catalog, storage);

        rutinas.fuentes().forEach((nombre, fuente) -> trozo.append(programa(fuente, catalog.usuarioDueno(nombre))));
        jobs.fuentes().forEach((nombre, fuente) ->
                trozo.append(programa(fuente, catalog.buscarUsuario(jobs.duenoDe(nombre)))));

        salida.accept(trozo.toString());
    }

    // Al importar, todo pasa a ser del administrador que importa. Lo que escribió otro usuario se ejecutaría
    // entonces con permisos que no tenía: va como comentario, para que alguien lo revise antes
    private static String programa(String fuente, User dueno) {

        String sql = fuente.strip() + (fuente.strip().endsWith(";") ? "\n" : ";\n");

        return dueno.isAdmin() ? sql
                : "-- De " + dueno.getNombre() + ". Al importarlo tendría permisos de administrador: revísalo antes de activarlo\n-- "
                + sql.strip().replace("\n", "\n-- ") + "\n";
    }

    private static String crearTabla(TableSchema tabla) {

        List<String> partes = new ArrayList<>();

        for (int k = 0; k < tabla.getColumnas().size(); k++) {
            Column columna = tabla.getColumnas().get(k);
            partes.add(columna.getNombre() + " " + (columna.esSerial(tabla.getTableName())
                    ? columna.getTipo().equals("BIGINT") ? "BIGSERIAL" : "SERIAL"
                    : columna.getDeclaracion() + (columna.getDefecto() == null ? "" : " DEFAULT " + columna.getDefecto()))
                    + (tabla.getNoNulas().contains(k) ? " NOT NULL" : ""));
        }

        StringBuilder sql = new StringBuilder("CREATE TABLE " + tabla.getTableName()
                + " (" + String.join(", ", partes) + ");\n");

        for (Index indice : tabla.getIndices()) {
            sql.append(indice.primario() ? "ALTER TABLE " + tabla.getTableName() + " ADD PRIMARY KEY "
                            : "CREATE " + (indice.unico() ? "UNIQUE " : "") + "INDEX " + indice.nombre()
                            + " ON " + tabla.getTableName() + " ")
                    .append(indice.ruta() == null ? columnas(tabla, indice.columnas())
                            : "(" + indice.ruta().texto(tabla.getColumnas().get(indice.columnas().get(0)).getNombre()) + ")")
                    .append(";\n");
        }

        return sql.toString();
    }

    private static String columnas(TableSchema tabla, List<Integer> columnas) {
        return "(" + String.join(", ", columnas.stream().map(k -> tabla.getColumnas().get(k).getNombre()).toList()) + ")";
    }

    // Los momentos en UTC: así no dependen de la zona de quien importe
    private static String literal(Object valor) {
        return valor == null ? "NULL" : valor instanceof Number ? Tipos.texto(valor, ZoneOffset.UTC)
                : "'" + Tipos.texto(valor, ZoneOffset.UTC).replace("'", "''") + "'";
    }
}
