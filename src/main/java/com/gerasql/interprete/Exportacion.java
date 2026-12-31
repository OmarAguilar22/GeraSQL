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
import java.util.Set;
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
                .filter(s -> !Set.of(Rutinas.TABLA, Jobs.TABLA, Esquemas.TABLA).contains(s.getTableName()))
                .sorted(Comparator.comparing(TableSchema::getTableName)).toList();

        new Esquemas(catalog, storage).nombres()
                .forEach(esquema -> trozo.append("CREATE SCHEMA ").append(esquema).append(";\n"));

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

        // Cuando ya están todas las filas: una tabla puede apuntar a otra que va después
        for (TableSchema tabla : tablas) {
            for (ForeignKey foranea : tabla.getForaneas()) {
                trozo.append("ALTER TABLE ").append(tabla.getTableName())
                        .append(" ADD FOREIGN KEY ").append(columnas(tabla, foranea.columnas()))
                        .append(" REFERENCES ").append(foranea.tabla())
                        .append(columnas(catalog.buscarTabla(foranea.tabla()), foranea.referencias()))
                        .append(foranea.cascada() ? " ON DELETE CASCADE;\n" : ";\n");
            }
        }

        // Al final, para que los triggers no actúen sobre las filas que se importan
        List<String> programas = new ArrayList<>(rutinas.fuentes());
        programas.addAll(new Jobs(catalog, storage).fuentes());

        for (String programa : programas) {
            trozo.append(programa.strip()).append(programa.strip().endsWith(";") ? "\n" : ";\n");
        }

        salida.accept(trozo.toString());
    }

    private static String crearTabla(TableSchema tabla) {

        List<String> partes = new ArrayList<>();

        for (int k = 0; k < tabla.getColumnas().size(); k++) {
            Column columna = tabla.getColumnas().get(k);
            partes.add(columna.getNombre() + " " + columna.getDeclaracion()
                    + (tabla.getNoNulas().contains(k) ? " NOT NULL" : ""));
        }

        StringBuilder sql = new StringBuilder("CREATE TABLE " + tabla.getTableName()
                + " (" + String.join(", ", partes) + ");\n");

        for (Index indice : tabla.getIndices()) {
            sql.append(indice.primario() ? "ALTER TABLE " + tabla.getTableName() + " ADD PRIMARY KEY "
                            : "CREATE " + (indice.unico() ? "UNIQUE " : "") + "INDEX " + indice.nombre()
                            + " ON " + tabla.getTableName() + " ")
                    .append(columnas(tabla, indice.columnas())).append(";\n");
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
