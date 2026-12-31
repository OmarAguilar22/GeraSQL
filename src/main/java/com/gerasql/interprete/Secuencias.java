package com.gerasql.interprete;

import com.gerasql.catalog.Catalog;
import com.gerasql.catalog.TableSchema;
import com.gerasql.parser.dto.Column;
import com.gerasql.storage.StorageEngine;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

// Contadores. Se guardan como cualquier fila: si la transacción se deshace, el número se vuelve a dar.
// No se repite, porque solo hay una transacción escribiendo a la vez
public class Secuencias {

    public static final String TABLA = "SYS_SECUENCIAS";

    private static final List<Column> COLUMNAS = List.of(new Column("NOMBRE", "TEXT"), new Column("SIGUIENTE", "INT"));

    private final Catalog catalog;
    private final StorageEngine storage;

    public Secuencias(Catalog catalog, StorageEngine storage) {
        this.catalog = catalog;
        this.storage = storage;
    }

    public String duenoDe(String nombre) {
        return catalog.duenoDe(clave(nombre));
    }

    // Con el espacio no coincide con el nombre de ningún otro objeto
    private static String clave(String nombre) {
        return "SECUENCIA " + nombre.toUpperCase(Locale.ROOT);
    }

    // Nombre -> próximo valor
    public Map<String, Integer> todas() {

        Map<String, Integer> secuencias = new TreeMap<>();

        filas().forEach(u -> secuencias.put(
                (String) u.fila().getValores().get(0), (Integer) u.fila().getValores().get(1)));

        return secuencias;
    }

    private List<StorageEngine.Ubicacion> filas() {
        return catalog.existeTabla(TABLA) ? storage.recorrer(catalog.buscarTabla(TABLA)) : List.of();
    }

    private StorageEngine.Ubicacion buscar(String nombre) {
        return filas().stream()
                .filter(u -> nombre.equalsIgnoreCase((String) u.fila().getValores().get(0)))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No existe la secuencia " + nombre));
    }

    // dueno es null si es de los administradores
    public void crear(String nombre, int inicio, String dueno) {

        String secuencia = nombre.toUpperCase(Locale.ROOT);

        if (todas().containsKey(secuencia)) {
            throw new IllegalArgumentException("Ya existe la secuencia " + secuencia);
        }

        if (!catalog.existeTabla(TABLA)) {
            catalog.crearTabla(new TableSchema(TABLA, COLUMNAS, null));
        }

        storage.insertar(catalog.buscarTabla(TABLA), List.of(secuencia, inicio));
        catalog.cambiarDueno(clave(secuencia), dueno);
    }

    public int siguiente(String nombre) {

        int valor = (Integer) buscar(nombre).fila().getValores().get(1);

        if (valor == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("La secuencia " + nombre + " se agotó");
        }

        reiniciar(nombre, valor + 1);

        return valor;
    }

    public void reiniciar(String nombre, int valor) {
        StorageEngine.Ubicacion fila = buscar(nombre);
        storage.actualizar(catalog.buscarTabla(TABLA), List.of(fila),
                List.of(List.of(fila.fila().getValores().get(0), valor)));
    }

    public void eliminar(String nombre) {

        String texto = "'" + nombre.toUpperCase(Locale.ROOT) + "'";

        for (TableSchema tabla : catalog.getSchemas().values()) {
            for (Column columna : tabla.getColumnas()) {
                if (columna.getDefecto() != null && columna.getDefecto().toUpperCase(Locale.ROOT).contains(texto)) {
                    throw new IllegalArgumentException(
                            "La columna " + columna.getNombre() + " de " + tabla.getTableName() + " usa esta secuencia");
                }
            }
        }

        storage.eliminar(catalog.buscarTabla(TABLA), List.of(buscar(nombre)));
        catalog.cambiarDueno(clave(nombre), null);
    }
}
