package com.gerasql.storage;

import com.gerasql.parser.dto.Column;

import java.time.ZoneId;
import java.util.List;
import java.util.stream.Collectors;

// Cómo se muestra el resultado de una consulta
public final class QueryResult {

    private QueryResult() {
    }

    public static String encabezado(List<Column> columnas) {

        StringBuilder salida = new StringBuilder();

        for (Column columna : columnas) {
            salida.append(columna.getNombre()).append('\t');
        }

        return salida.append("\n----------------------------").toString();
    }

    // Empieza por un salto de línea. Los momentos se muestran en esa zona
    public static String fila(Row fila, ZoneId zona) {

        StringBuilder salida = new StringBuilder("\n");

        for (Object valor : fila.getValores()) {
            salida.append(valor == null ? "NULL" : visible(Tipos.texto(valor, zona))).append('\t');
        }

        return salida.toString();
    }

    // [["id","INT"],["nombre","TEXT"]]
    public static String encabezadoJson(List<Column> columnas) {
        return columnas.stream()
                .map(c -> "[" + Json.cadena(c.getNombre()) + "," + Json.cadena(c.getTipo()) + "]")
                .collect(Collectors.joining(",", "[", "]"));
    }

    // Empieza por un salto de línea. DECIMAL va como texto: muchos lenguajes perderían dígitos
    public static String filaJson(Row fila, ZoneId zona) {
        return fila.getValores().stream()
                .map(valor -> switch (valor) {
                    case null -> "null";
                    case Integer v -> v.toString();
                    case Long v -> v.toString();
                    case Double v -> v.toString();
                    case Boolean v -> v.toString();
                    case Json v -> v.texto();
                    default -> Json.cadena(Tipos.texto(valor, zona));
                })
                .collect(Collectors.joining(",", "\n[", "]"));
    }

    // Un texto guardado no debe poder enviar órdenes a la terminal de quien lo consulta
    private static String visible(String texto) {
        return texto.replaceAll("[\\x00-\\x1F\\x7F-\\x9F]", "?");
    }
}
