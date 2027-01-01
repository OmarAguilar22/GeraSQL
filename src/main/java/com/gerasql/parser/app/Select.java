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
        Expression desplazamiento
) implements Statement {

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
    public record Tabla(String nombre, String alias, Expression on, boolean externa, boolean conserva) {
    }
}
