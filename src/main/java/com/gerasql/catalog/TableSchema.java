package com.gerasql.catalog;

import com.gerasql.parser.dto.Column;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

public class TableSchema {

    private final String tableName;
    private List<Column> columnas;

    // null si la creó un administrador
    private final String dueno;

    private final Set<Integer> noNulas = new TreeSet<>();
    private final List<Index> indices = new ArrayList<>();
    private final List<ForeignKey> foraneas = new ArrayList<>();
    private final List<Check> checks = new ArrayList<>();

    // Extremos de la lista enlazada de páginas
    private int firstPageId = -1;
    private int lastPageId = -1;
    private int paginas;

    public TableSchema(String tableName, List<Column> columnas, String dueno) {

        this.tableName = tableName;
        this.dueno = dueno;
        setColumnas(columnas);
    }

    private void setColumnas(List<Column> columnas) {

        Set<String> nombres = new HashSet<>();

        for (Column columna : columnas) {
            if (!nombres.add(columna.getNombre().toUpperCase(Locale.ROOT))) {
                throw new IllegalArgumentException(
                        "Columna repetida en " + tableName + ": " + columna.getNombre()
                );
            }
        }

        this.columnas = List.copyOf(columnas);
    }

    // Al final. En las filas que ya están vale NULL, sin reescribirlas
    public void agregarColumna(Column columna) {
        List<Column> todas = new ArrayList<>(columnas);
        todas.add(columna);
        setColumnas(todas);
    }

    public void cambiarColumna(int k, Column columna) {
        List<Column> todas = new ArrayList<>(columnas);
        todas.set(k, columna);
        setColumnas(todas);
    }

    // Sus índices ya no deben estar: se crean otra vez con las posiciones nuevas
    public void quitarColumna(int k) {

        List<Column> quedan = new ArrayList<>(columnas);
        quedan.remove(k);
        setColumnas(quedan);

        List<Integer> obligatorias = noNulas.stream().filter(c -> c != k).map(c -> sinColumna(c, k)).toList();
        noNulas.clear();
        noNulas.addAll(obligatorias);
    }

    // La posición que tiene c cuando se quita k
    public static int sinColumna(int c, int k) {
        return c > k ? c - 1 : c;
    }

    public String getTableName() {
        return tableName;
    }

    public List<Column> getColumnas() {
        return columnas;
    }

    public String getDueno() {
        return dueno;
    }

    public Set<Integer> getNoNulas() {
        return noNulas;
    }

    public List<Index> getIndices() {
        return indices;
    }

    public List<ForeignKey> getForaneas() {
        return foraneas;
    }

    public List<Check> getChecks() {
        return checks;
    }

    public int getFirstPageId() {
        return firstPageId;
    }

    public int getLastPageId() {
        return lastPageId;
    }

    // Cuántas tiene la lista
    public int getPaginas() {
        return paginas;
    }

    void setPaginas(int firstPageId, int lastPageId, int paginas) {
        this.firstPageId = firstPageId;
        this.lastPageId = lastPageId;
        this.paginas = paginas;
    }

    public int indiceColumna(String nombre) {

        for (int k = 0; k < columnas.size(); k++) {
            if (columnas.get(k).getNombre().equalsIgnoreCase(nombre)) {
                return k;
            }
        }

        throw new IllegalArgumentException(
                "La columna '" + nombre + "' no existe en " + tableName
        );
    }

    @Override
    public String toString() {
        return tableName + " " + columnas;
    }
}
