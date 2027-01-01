package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;
import com.gerasql.parser.dto.Order;

import java.util.List;

// where, having, limite y desplazamiento son null si no se indicaron.
// Un UNION solo tiene uniones, con todos sus SELECT, y el orden y los límites del conjunto.
// columnas vacía equivale a "*"; tablas vacía es un SELECT sin FROM
public record Select(
        boolean distinto,
        List<Columna> columnas,
        List<Tabla> tablas,
        Expression where,
        List<Expression> grupo,
        Expression having,
        List<Union> uniones,
        List<Order> orden,
        Expression limite,
        Expression desplazamiento,
        Espera espera
) implements Statement {

    // FOR UPDATE: qué hacer con una fila que tiene bloqueada otra transacción
    public enum Espera { ESPERAR, SALTAR, FALLAR }

    public Select(
            boolean distinto, List<Columna> columnas, List<Tabla> tablas, Expression where, List<Expression> grupo,
            Expression having, List<Union> uniones, List<Order> orden, Expression limite, Expression desplazamiento
    ) {
        this(distinto, columnas, tablas, where, grupo, having, uniones, orden, limite, desplazamiento, null);
    }

    public Select con(Espera espera) {
        return new Select(distinto, columnas, tablas, where, grupo, having, uniones, orden, limite, desplazamiento, espera);
    }

    // todas: UNION ALL, que no quita las repetidas. En el primero no significa nada
    public record Union(boolean todas, Select select) {
    }

    public Select con(List<Order> orden, Expression limite, Expression desplazamiento) {
        return new Select(distinto, columnas, tablas, where, grupo, having, uniones, orden, limite, desplazamiento);
    }

    // alias es null si no se indicó
    public record Columna(Expression expresion, String alias) {
    }

    // on es null en la primera tabla. externa: LEFT o FULL JOIN. conserva: RIGHT o FULL JOIN, salen también
    // las filas de esta tabla sin coincidencias
    // derivada es null si es una tabla de verdad
    public record Tabla(
            String nombre, String alias, Expression on, boolean externa, boolean conserva, Derivada derivada
    ) {
    }

    // Una consulta en el FROM, o una tabla de WITH. Es una clase y no un record: cada una es distinta de las demás,
    // y una recursiva se contiene a sí misma
    public static final class Derivada {

        public final String nombre;
        public final List<String> columnas;

        // Ve las tablas que van antes en el FROM
        public final boolean lateral;

        // Una tabla de WITH se calcula una vez aunque se use varias
        public final boolean compartida;

        public Select select;
        public boolean recursiva;

        public Derivada(String nombre, List<String> columnas, boolean lateral, boolean compartida) {
            this.nombre = nombre;
            this.columnas = columnas;
            this.lateral = lateral;
            this.compartida = compartida;
        }

        @Override
        public String toString() {
            return nombre;
        }
    }
}
