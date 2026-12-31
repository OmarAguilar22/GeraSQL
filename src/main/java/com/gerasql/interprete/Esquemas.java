package com.gerasql.interprete;

import com.gerasql.catalog.Catalog;
import com.gerasql.catalog.TableSchema;
import com.gerasql.parser.dto.Column;
import com.gerasql.storage.StorageEngine;

import java.util.List;
import java.util.Locale;

// Agrupan tablas: la tabla T del esquema VENTAS se llama VENTAS.T en el catálogo.
// Las que no tienen esquema son las de PUBLIC, y se guardan sin él.
// shortcut: solo contienen tablas; funciones y procedimientos se agrupan en paquetes
public class Esquemas {

    public static final String TABLA = "SYS_ESQUEMAS";

    private static final List<Column> COLUMNAS = List.of(new Column("NOMBRE", "TEXT"));

    private final Catalog catalog;
    private final StorageEngine storage;

    public Esquemas(Catalog catalog, StorageEngine storage) {
        this.catalog = catalog;
        this.storage = storage;
    }

    // El de una tabla; null si es PUBLIC
    public static String de(String tableName) {
        int punto = tableName.indexOf('.');
        return punto == -1 ? null : tableName.substring(0, punto).toUpperCase(Locale.ROOT);
    }

    public String duenoDe(String esquema) {
        return catalog.duenoDe(clave(esquema));
    }

    // Con el espacio no coincide con el nombre de ningún otro objeto
    private static String clave(String esquema) {
        return "ESQUEMA " + esquema;
    }

    public List<String> nombres() {
        return filas().stream().map(u -> (String) u.fila().getValores().get(0)).sorted().toList();
    }

    private List<StorageEngine.Ubicacion> filas() {
        return catalog.existeTabla(TABLA) ? storage.recorrer(catalog.buscarTabla(TABLA)) : List.of();
    }

    public void exigir(String esquema) {
        if (!nombres().contains(esquema)) {
            throw new IllegalArgumentException("No existe el esquema " + esquema);
        }
    }

    // dueno es null si es de los administradores
    public void crear(String nombre, String dueno) {

        String esquema = nombre.toUpperCase(Locale.ROOT);

        if (esquema.equals("PUBLIC") || nombres().contains(esquema)) {
            throw new IllegalArgumentException("Ya existe el esquema " + esquema);
        }

        if (!catalog.existeTabla(TABLA)) {
            catalog.crearTabla(new TableSchema(TABLA, COLUMNAS, null));
        }

        storage.insertar(catalog.buscarTabla(TABLA), List.of(esquema));
        catalog.cambiarDueno(clave(esquema), dueno);
    }

    public void eliminar(String nombre) {

        String esquema = nombre.toUpperCase(Locale.ROOT);

        exigir(esquema);

        for (String tabla : catalog.getSchemas().keySet()) {
            if (esquema.equals(de(tabla))) {
                throw new IllegalArgumentException("El esquema " + esquema + " tiene tablas: elimínalas antes");
            }
        }

        storage.eliminar(catalog.buscarTabla(TABLA),
                filas().stream().filter(u -> esquema.equals(u.fila().getValores().get(0))).toList());
        catalog.cambiarDueno(clave(esquema), null);
    }
}
