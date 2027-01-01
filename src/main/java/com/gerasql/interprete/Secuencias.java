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

    private static final List<Column> COLUMNAS = List.of(new Column("NOMBRE", "TEXT"), new Column("SIGUIENTE", "BIGINT"));

    // Solo las que no avanzan de uno en uno. Es otra tabla para no cambiar la de las bases ya creadas
    static final String INCREMENTOS = "SYS_INCREMENTOS";

    private static final List<Column> COLUMNAS_INCREMENTOS =
            List.of(new Column("NOMBRE", "TEXT"), new Column("INCREMENTO", "INT"));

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
    public Map<String, Long> todas() {

        return leer(TABLA);
    }

    // Nombre -> cuánto avanza, si no es uno
    public Map<String, Long> incrementos() {
        return leer(INCREMENTOS);
    }

    private Map<String, Long> leer(String tabla) {

        Map<String, Long> valores = new TreeMap<>();

        filas(tabla).forEach(u -> valores.put(
                (String) u.fila().getValores().get(0), ((Number) u.fila().getValores().get(1)).longValue()));

        return valores;
    }

    private List<StorageEngine.Ubicacion> filas(String tabla) {
        return catalog.existeTabla(tabla) ? storage.recorrer(catalog.buscarTabla(tabla)) : List.of();
    }

    private StorageEngine.Ubicacion buscar(String nombre) {
        return filas(TABLA).stream()
                .filter(u -> nombre.equalsIgnoreCase((String) u.fila().getValores().get(0)))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No existe la secuencia " + nombre));
    }

    // dueno es null si es de los administradores
    public void crear(String nombre, long inicio, int incremento, String dueno) {

        String secuencia = nombre.toUpperCase(Locale.ROOT);

        if (todas().containsKey(secuencia)) {
            throw new IllegalArgumentException("Ya existe la secuencia " + secuencia);
        }

        TableSchema tabla = tabla(inicio);

        storage.insertar(tabla, List.of(secuencia, guardado(tabla, inicio)));
        catalog.cambiarDueno(clave(secuencia), dueno);

        if (incremento != 1) {

            if (!catalog.existeTabla(INCREMENTOS)) {
                catalog.crearTabla(new TableSchema(INCREMENTOS, COLUMNAS_INCREMENTOS, null));
            }

            storage.insertar(catalog.buscarTabla(INCREMENTOS), List.of(secuencia, incremento));
        }
    }

    // Donde cabe valor. En las bases creadas antes de BIGINT la columna es INT: se cambia cuando hace falta
    private TableSchema tabla(long valor) {

        if (!catalog.existeTabla(TABLA)) {
            catalog.crearTabla(new TableSchema(TABLA, COLUMNAS, null));
        }

        TableSchema tabla = catalog.buscarTabla(TABLA);

        if (valor == (int) valor || tabla.getColumnas().get(1).getTipo().equals("BIGINT")) {
            return tabla;
        }

        Map<String, Long> valores = todas();
        TableSchema nueva = new TableSchema(TABLA, COLUMNAS, null);

        storage.eliminarTabla(tabla);
        catalog.crearTabla(nueva);
        valores.forEach((nombre, siguiente) -> storage.insertar(nueva, List.of(nombre, siguiente)));

        return nueva;
    }

    private static Object guardado(TableSchema tabla, long valor) {
        return tabla.getColumnas().get(1).getTipo().equals("INT") ? (Object) (int) valor : (Object) valor;
    }

    public long siguiente(String nombre) {

        long valor = ((Number) buscar(nombre).fila().getValores().get(1)).longValue();

        if (valor == Long.MAX_VALUE) {
            throw new IllegalArgumentException("La secuencia " + nombre + " se agotó");
        }

        long incremento = incrementos().getOrDefault(nombre.toUpperCase(Locale.ROOT), 1L);
        reiniciar(nombre, valor > Long.MAX_VALUE - incremento ? Long.MAX_VALUE : valor + incremento);

        return valor;
    }

    public void reiniciar(String nombre, long valor) {
        TableSchema tabla = tabla(valor);
        StorageEngine.Ubicacion fila = buscar(nombre);
        storage.actualizar(tabla, List.of(fila),
                List.of(List.of(fila.fila().getValores().get(0), guardado(tabla, valor))));
    }

    // Ninguna columna debe usar ya el nombre viejo
    public void renombrar(String viejo, String nuevo) {

        String nombre = viejo.toUpperCase(Locale.ROOT);

        crear(nuevo, todas().get(nombre), incrementos().getOrDefault(nombre, 1L).intValue(), duenoDe(viejo));
        eliminar(viejo);
    }

    public void eliminar(String nombre) {

        StorageEngine.Ubicacion fila = buscar(nombre);
        String texto = "'" + nombre.toUpperCase(Locale.ROOT) + "'";

        for (TableSchema tabla : catalog.getSchemas().values()) {
            for (Column columna : tabla.getColumnas()) {
                if (columna.getDefecto() != null && columna.getDefecto().toUpperCase(Locale.ROOT).contains(texto)) {
                    throw new IllegalArgumentException(
                            "La columna " + columna.getNombre() + " de " + tabla.getTableName() + " usa esta secuencia");
                }
            }
        }

        storage.eliminar(catalog.buscarTabla(TABLA), List.of(fila));
        catalog.cambiarDueno(clave(nombre), null);

        List<StorageEngine.Ubicacion> incremento = filas(INCREMENTOS).stream()
                .filter(u -> nombre.equalsIgnoreCase((String) u.fila().getValores().get(0))).toList();

        if (!incremento.isEmpty()) {
            storage.eliminar(catalog.buscarTabla(INCREMENTOS), incremento);
        }
    }
}
